/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.node;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.NonSegregatedBlockBody;
import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.PendingHeaderBuffer;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.forge.BlockProducer;
import com.zw3rk.bean.node.pq.PqLeaderSchedule;
import com.zw3rk.bean.node.pq.PqProducerRegistry;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongFunction;

/**
 * The per-slot forge loop for post-quantum pools. {@code ProducerWiring} has registered every
 * PQ pool into {@link PqProducerRegistry} and skipped the classical VRF/KES {@code ForgeLoop}
 * for it, but until now nothing consumed the registry: a PQ-only producer never forged. This
 * loop is that consumer — each slot it asks the pool's {@link PqLeaderSchedule} for a LaV
 * leadership proof (epoch nonce from the same {@link BlockProducer.FollowEpochNonce} the
 * classical path reads, stake fraction from the pool's settled-σ lookup), forges the header
 * with {@code PqBlockForger}, and appends the block exactly like a classical forge: {@code
 * ChainDb.addBlockTimed} on the current tip, the announce buffer for the inbound followers, and
 * {@code ProducerWiring.selfAdoptForged} into the local adoption sink (which drains the carried
 * transactions from the mempool). The block shape is the 2-element non-segregated Dijkstra arm
 * a PQ peer (Dingo) accepts — {@code [header, NonSegregatedBlockBody]} — with the 10-field PQ
 * header whose identity is the full-header Blake2b-256.
 */
final class PqForgeLoop implements Runnable {

  private static final System.Logger LOG = System.getLogger(PqForgeLoop.class.getName());

  private final List<PqProducerRegistry.PqPool> pools;
  private final ChainDb chainDb;
  private final Mempool mempool;
  private final SlotClock slotClock;
  private final EpochSchedule epochs;
  private final BlockProducer.FollowEpochNonce epochNonce;
  private final Function<PqProducerRegistry.PqPool, LongFunction<Ratio>> sigmaFor;
  private final Ratio activeSlotCoeff;
  private final int protocolMajor;
  private final int protocolMinor;
  private final PendingHeaderBuffer announceBuffer;
  private final BlockSink localAdoptionSink;
  private final DiffusionTracker diffusion;
  private final ForgeAdoptionTracker forgeAdoption;
  private final BooleanSupplier running;
  private final long maxBodyBytes;

  PqForgeLoop(
      List<PqProducerRegistry.PqPool> pools,
      ChainDb chainDb,
      Mempool mempool,
      SlotClock slotClock,
      EpochSchedule epochs,
      BlockProducer.FollowEpochNonce epochNonce,
      Function<PqProducerRegistry.PqPool, LongFunction<Ratio>> sigmaFor,
      Ratio activeSlotCoeff,
      int protocolMajor,
      int protocolMinor,
      PendingHeaderBuffer announceBuffer,
      BlockSink localAdoptionSink,
      DiffusionTracker diffusion,
      ForgeAdoptionTracker forgeAdoption,
      BooleanSupplier running,
      long maxBodyBytes) {
    this.pools = List.copyOf(pools);
    this.chainDb = chainDb;
    this.mempool = mempool;
    this.slotClock = slotClock;
    this.epochs = epochs;
    this.epochNonce = epochNonce;
    this.sigmaFor = sigmaFor;
    this.activeSlotCoeff = activeSlotCoeff;
    this.protocolMajor = protocolMajor;
    this.protocolMinor = protocolMinor;
    this.announceBuffer = announceBuffer;
    this.localAdoptionSink = localAdoptionSink;
    this.diffusion = diffusion;
    this.forgeAdoption = forgeAdoption;
    this.running = running;
    this.maxBodyBytes = maxBodyBytes;
  }

  @Override
  public void run() {
    long lastSlot = Long.MIN_VALUE;
    while (running.getAsBoolean()) {
      long slot = slotClock.currentSlot(Clock.systemUTC());
      if (slot != lastSlot) {
        lastSlot = slot;
        onSlot(slot);
      }
      Instant next = slotClock.startOf(slot + 1);
      long waitMs = Math.max(5, Math.min(250, next.toEpochMilli() - System.currentTimeMillis()));
      try {
        Thread.sleep(waitMs);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  /** Forge at {@code slot} for every registered pool proven leader there; never throws. */
  void onSlot(long slot) {
    long epoch = epochs.epochOf(slot);
    byte[] eta = epochNonce == null ? null : epochNonce.forEpoch(epoch);
    if (eta == null || eta.length == 0) {
      return;
    }
    for (PqProducerRegistry.PqPool pool : pools) {
      try {
        Ratio sigma = sigmaFor.apply(pool).apply(epoch);
        if (sigma == null || sigma.compareTo(Ratio.ZERO) <= 0) {
          continue;
        }
        if (pool.schedule() == null) {
          // IOG profile: no LaV schedule — prove the classical VRF inline for this slot.
          if (!pool.forger().leadsIog(slot, eta, sigma, activeSlotCoeff)) {
            continue;
          }
          forgeAndAppendIog(pool, slot, eta);
          continue;
        }
        List<PqLeaderSchedule.Proven> leaders =
            pool.schedule().compute(slot, slot + 1, eta, sigma, activeSlotCoeff);
        if (leaders.isEmpty()) {
          continue;
        }
        forgeAndAppend(pool, slot, leaders.get(0), eta);
      } catch (RuntimeException | java.io.IOException e) {
        LOG.log(
            System.Logger.Level.WARNING,
            "⚒️  [pq-forge] pool "
                + HexFormat.of().formatHex(pool.keys().poolId()).substring(0, 8)
                + "‎… slot "
                + slot
                + " failed: "
                + e.getMessage());
      }
    }
  }

  /** The assembled block body and its carried transactions for one forge at {@code slot}. */
  record AssembledBody(byte[] nonSegBody, List<byte[]> wholeTxs, List<byte[]> carriedTxIds) {}

  private AssembledBody assembleBody() {
    return assembleBody(mempool == null ? List.of() : mempool.forgeSnapshot(), maxBodyBytes);
  }

  /**
   * Assemble a non-segregated W36 block body from {@code snapshot}, stopping once adding the next
   * serialized transaction would exceed {@code maxBodyBytes} (including outer CBOR framing).
   */
  static AssembledBody assembleBody(List<Mempool.Tx> snapshot, long maxBodyBytes) {
    List<byte[]> wholeTxs = new ArrayList<>();
    List<byte[]> carriedTxIds = new ArrayList<>();
    // Reserve 16 bytes for the outer W36 non-segregated block body CBOR framing.
    long totalBodyBytes = 16;
    for (Mempool.Tx tx : snapshot) {
      byte[] whole =
          NonSegregatedBlockBody.blockTransaction(
              tx.rawBody(), tx.rawWitnessSet(), tx.rawAuxiliaryData(), tx.valid());
      if (totalBodyBytes + whole.length > maxBodyBytes) {
        break;
      }
      wholeTxs.add(whole);
      carriedTxIds.add(Blake2b.hash256(tx.rawBody()));
      totalBodyBytes += whole.length;
    }
    byte[] nonSegBody =
        NonSegregatedBlockBody.assembleW36(wholeTxs, Optional.empty(), Optional.empty());
    return new AssembledBody(nonSegBody, wholeTxs, carriedTxIds);
  }

  private void forgeAndAppend(
      PqProducerRegistry.PqPool pool, long slot, PqLeaderSchedule.Proven proof, byte[] eta)
      throws java.io.IOException {
    AssembledBody assembled = assembleBody();
    Optional<ImmutableDb.StoredBlock> tip = chainDb.tip();
    long blockNo = tip.map(b -> b.blockNo() + 1).orElse(0L);
    byte[] prevHash = tip.map(ImmutableDb.StoredBlock::hash).orElse(new byte[0]);
    byte[] bodyHash = Blake2b.hash256(assembled.nonSegBody());

    com.zw3rk.bean.node.pq.PqBlockForger.Forged forged =
        pool
            .forger()
            .forge(
                slot,
                blockNo,
                prevHash,
                assembled.nonSegBody().length,
                bodyHash,
                protocolMajor,
                protocolMinor,
                eta);
    appendForged(pool, slot, forged, proof.output(), prevHash, blockNo, assembled);
  }

  /** IOG-profile forge: the forger proves the (padded) classical VRF and signs the IOG header. */
  private void forgeAndAppendIog(PqProducerRegistry.PqPool pool, long slot, byte[] eta)
      throws java.io.IOException {
    AssembledBody assembled = assembleBody();
    Optional<ImmutableDb.StoredBlock> tip = chainDb.tip();
    long blockNo = tip.map(b -> b.blockNo() + 1).orElse(0L);
    byte[] prevHash = tip.map(ImmutableDb.StoredBlock::hash).orElse(new byte[0]);
    byte[] bodyHash = Blake2b.hash256(assembled.nonSegBody());

    com.zw3rk.bean.node.pq.PqBlockForger.Forged forged =
        pool
            .forger()
            .forge(
                slot,
                blockNo,
                prevHash,
                assembled.nonSegBody().length,
                bodyHash,
                protocolMajor,
                protocolMinor,
                eta);
    appendForged(pool, slot, forged, forged.vrfOutput(), prevHash, blockNo, assembled);
  }

  private void appendForged(
      PqProducerRegistry.PqPool pool,
      long slot,
      com.zw3rk.bean.node.pq.PqBlockForger.Forged forged,
      byte[] vrfOutput,
      byte[] prevHash,
      long blockNo,
      AssembledBody assembled)
      throws java.io.IOException {
    byte[] nonSegBody = assembled.nonSegBody();
    List<byte[]> wholeTxs = assembled.wholeTxs();
    List<byte[]> carriedTxIds = assembled.carriedTxIds();
    byte[] headerBytes = forged.headerBytes();
    byte[] hash = Blake2b.hash256(headerBytes);
    byte[] chainDbPrev = prevHash.length == 0 ? new byte[32] : prevHash.clone();

    byte[] ns8Header = new CborWriter().writeArrayHeader(2).writeUInt(Era.DIJKSTRA.telescopeIndex()).writeCborInCbor(headerBytes).toByteArray();
    byte[] cardanoBlock =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(Era.DIJKSTRA.blockArm())
            .writeArrayHeader(2)
            .writeEncoded(headerBytes)
            .writeEncoded(nonSegBody)
            .toByteArray();

    boolean linked =
        chainDb.addBlockTimed(
            new ChainDb.Block(blockNo, slot, hash, chainDbPrev, ns8Header, cardanoBlock),
            new long[ChainDb.TIMED_LEN]);
    if (!linked) {
      pool.tracker().rollbackPast(Math.max(0, slot - 1));
      LOG.log(
          System.Logger.Level.WARNING,
          "⚒️  [pq-forge] slot "
              + slot
              + " block "
              + blockNo
              + " did not link on the tip (displaced) — not announced");
      return;
    }
    if (announceBuffer != null) {
      announceBuffer.publish(prevHash, slot, hash, ns8Header, cardanoBlock);
    }
    if (diffusion != null) {
      diffusion.register(hash, slot, blockNo);
    }
    if (forgeAdoption != null) {
      forgeAdoption.onForged(blockNo, slot, hash);
    }
    ForgeLoop.Forged self =
        new ForgeLoop.Forged(
            blockNo, slot, hash, headerBytes, cardanoBlock, cardanoBlock, vrfOutput, prevHash, nonSegBody.length, wholeTxs.size());
    boolean adopted =
        ProducerWiring.selfAdoptForged(
            localAdoptionSink,
            self,
            chainDb,
            () -> {
              if (mempool != null && !carriedTxIds.isEmpty()) {
                mempool.remove(carriedTxIds, slot);
              }
            });
    LOG.log(
        System.Logger.Level.INFO,
        "⚒️  [pq-forge] pool "
            + HexFormat.of().formatHex(pool.keys().poolId()).substring(0, 8)
            + "… forged block "
            + blockNo
            + " at slot "
            + slot
            + " ("
            + wholeTxs.size()
            + " tx(s), "
            + nonSegBody.length
            + " body bytes, kesPeriod="
            + forged.kesPeriod()
            + (forged.reuseIntroduced() ? ", opcert introduced" : ", opcert reuse")
            + ", locally adopted="
            + adopted
            + ")");
  }
}
