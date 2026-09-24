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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.sync.ResidueLedgerStore;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The <b>handoff-parity soak</b> — the acceptance gate for the TURBO snapshot-residue catch-up on
 * the multi-peer ({@code --peers}) producer path (lode/plan/turbo-snapshot-residue.md, risk 2).
 * Synthesised offline so the evidence is reproducible in CI rather than a one-off operational
 * result: it replays a settled span through the FULL
 * production turbo path — {@link ResidueLedgerStore} advance → {@link TurboResidueNonceCheckpoint}
 * write at T−k → the multi-peer-style resume that seeds a fresh {@link PeerHeaderValidator} from
 * the checkpoint — and asserts byte-equality of the ChainDb tip, the LSM UTxO point, and the epoch
 * nonce η against a conventional serial catch-up over the same span. The network parts
 * (SettledResidueSpan probe + FromGenesisSync bulk fetch) are the reserved non-synthesizable
 * residue: here the settled blocks are fed straight into the same {@code
 * ResidueLedgerStore.applyAndStore}, so the store / checkpoint / resume path — everything that
 * decides the handoff η — runs exactly as in production.
 *
 * <p>Ground truth is by construction (no snapshot, no live node): a linked Conway chain whose η at
 * T−k is the straight-line fold of its headers.
 *
 * <p>Run: {@code nix develop -c gradle :node-app:test --tests
 * "com.zw3rk.bean.node.TurboResidueHandoffParitySoakTest"}.
 */
final class TurboResidueHandoffParitySoakTest {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0xA0);
  private static final byte[] ISSUER2 = SyntheticConwayChain.filled(32, 0xA1);
  private static final byte[] SNAPSHOT_HASH = SyntheticConwayChain.filled(32, 0xB0);
  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);
  private static final long STABILITY_WINDOW = 2L;

  /** A settled span that crosses two epoch boundaries (10, 20) and rotates op-cert counters. */
  private static List<byte[]> settledSpan() {
    long[] slots = {5, 7, 8, 12, 15, 17, 22, 25, 28};
    List<byte[]> blocks = new ArrayList<>();
    byte[] prev = SNAPSHOT_HASH;
    for (int i = 0; i < slots.length; i++) {
      byte[] issuer = (i % 2 == 0) ? ISSUER : ISSUER2;
      long ocert = 3 + i / 3; // rotates as the span advances (CONS-5 state in the checkpoint)
      byte[] block = SyntheticConwayChain.block(i, slots[i], prev, 0x30 + i, issuer, ocert);
      blocks.add(block);
      prev = SyntheticConwayChain.hashOf(block);
    }
    return blocks;
  }

  private static PraosNonces snapshotSeed() {
    return new PraosNonces(
        new Nonce(SyntheticConwayChain.filled(32, 0x01)),
        new Nonce(SyntheticConwayChain.filled(32, 0x02)),
        new Nonce(SyntheticConwayChain.filled(32, 0x03)),
        new Nonce(SyntheticConwayChain.filled(32, 0x04)),
        new Nonce(SyntheticConwayChain.filled(32, 0x05)));
  }

  /** A fresh {@link PeerHeaderValidator} seeded exactly as the multi-peer follow seeds it. */
  private static PeerHeaderValidator validator(
      PraosNonces nonces, long epoch, Map<String, Long> ocert) {
    return new PeerHeaderValidator(
        nonces,
        epoch,
        ocert,
        -1L,
        Map.<String, PoolDistribution.PoolStake>of(),
        TEN_SLOT_EPOCHS,
        STABILITY_WINDOW,
        (rawHeader, epochNonce, sigma, checkLeadership, registeredVrfKeyHash) -> true,
        2160);
  }

  /**
   * The reference serial η at T−k: a straight-line fold of the span's headers from the snapshot.
   */
  private static PeerHeaderValidator serialFold(List<byte[]> span) {
    PeerHeaderValidator ref = validator(snapshotSeed(), 0L, new HashMap<>());
    List<BlockHeader> headers = new ArrayList<>();
    for (byte[] block : span) {
      headers.add(BlockHeader.decode(nsWrap(block)));
    }
    ref.fastForwardThrough(headers);
    return ref;
  }

  /** The ns8 header of an era-tagged block — the form the ChainDb stores + the fold decodes. */
  private static byte[] nsWrap(byte[] eraTaggedBlock) {
    com.zw3rk.bean.cbor.CborReader r =
        new com.zw3rk.bean.cbor.CborReader(
            java.lang.foreign.MemorySegment.ofArray(eraTaggedBlock));
    r.readArrayHeader();
    int arm = (int) r.readUInt();
    r.readArrayHeader();
    byte[] bare = r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    int tele =
        com.zw3rk.bean.network.protocols.era.Era.forBlockArm(arm)
            .map(e -> e.telescopeIndex())
            .orElse(arm);
    return new com.zw3rk.bean.cbor.CborWriter()
        .writeArrayHeader(2)
        .writeUInt(tele)
        .writeCborInCbor(bare)
        .toByteArray();
  }

  /**
   * A ResidueLedgerStore over fresh ChainDb + LSM under {@code dir}, with a pass-through verifier.
   */
  private static final class Node implements AutoCloseable {
    final ChainDb chainDb;
    final SnapshotUtxoLsm lsm;
    final RawUtxoStore base;
    final LsmUtxoStore overlay;
    final ResidueLedgerStore store;

    Node(Path dir, int k) throws Exception {
      Point snapshotPoint = Point.at(0, SNAPSHOT_HASH);
      this.chainDb = new ChainDb(new ImmutableDb(dir.resolve("chain.db")), k);
      this.base = RawUtxoStore.build(dir.resolve("base"), Collections.emptyIterator());
      this.overlay = LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
      this.lsm =
          new SnapshotUtxoLsm(null, 0, base, overlay, new LedgerPoint(0, SNAPSHOT_HASH), k, null);
      this.store =
          new ResidueLedgerStore(
              chainDb,
              lsm,
              new MultiEraReplayPassThrough(),
              raw -> {}, // multi-peer: the nonce is the post-run checkpoint, not a store fold
              snapshotPoint);
    }

    @Override
    public void close() throws Exception {
      chainDb.close();
      overlay.close();
      base.close();
    }
  }

  /** A pass-through witness verifier (synthetic blocks carry no real witnesses). */
  private static final class MultiEraReplayPassThrough
      implements ResidueLedgerStore.WitnessBatchVerifier {
    @Override
    public long verify(List<byte[]> blocks) {
      return 0L;
    }
  }

  @Test
  void turboHandoffIsByteIdenticalToASerialCatchUp(@TempDir Path dir) throws Exception {
    List<byte[]> span = settledSpan();
    PeerHeaderValidator serial = serialFold(span);

    // SERIAL node: store block-by-block (the conventional follower), one applyAndStore call each.
    // TURBO node: one batched applyAndStore over the whole span, then the checkpoint write.
    try (Node serialNode = new Node(dir.resolve("serial"), 2160);
        Node turboNode = new Node(dir.resolve("turbo"), 2160)) {
      for (byte[] block : span) {
        serialNode.store.applyAndStore(List.of(block));
      }
      turboNode.store.applyAndStore(span);

      // 1) ChainDb tip parity.
      var st = serialNode.chainDb.tip().orElseThrow();
      var tt = turboNode.chainDb.tip().orElseThrow();
      assertEquals(st.slotNo(), tt.slotNo(), "turbo ChainDb tip slot == serial");
      assertArrayEquals(st.hash(), tt.hash(), "turbo ChainDb tip hash == serial");
      assertEquals(st.blockNo(), tt.blockNo(), "turbo ChainDb tip block-no == serial");

      // 2) LSM UTxO point parity (empty-body blocks ⇒ the fold no-ops, so the ledger point is the
      // observable state; byte-exact UTxO content over REAL bodies is covered by ResidueLedgerStore
      // + the M9.2 UTxO soak).
      assertEquals(
          serialNode.lsm.currentPoint().slot(),
          turboNode.lsm.currentPoint().slot(),
          "turbo LSM UTxO point == serial");
      assertArrayEquals(
          serialNode.lsm.currentPoint().hash(),
          turboNode.lsm.currentPoint().hash(),
          "turbo LSM UTxO point hash == serial");

      // 3) η parity — the multi-peer nonce handoff. Write the checkpoint at the turbo tip, then
      // seed
      // a fresh validator from it exactly as a --peers boot does, and assert its η is the serial η.
      Path ckFile = dir.resolve("praos-nonce");
      PraosNonceCheckpoint ck =
          TurboResidueNonceCheckpoint.writeAtHandoff(
                  turboNode.chainDb,
                  snapshotSeed(),
                  0L,
                  new HashMap<>(),
                  SNAPSHOT_HASH,
                  Long.MIN_VALUE,
                  TEN_SLOT_EPOCHS,
                  STABILITY_WINDOW,
                  ckFile)
              .orElseThrow(() -> new AssertionError("no checkpoint written"));

      assertEquals(tt.slotNo(), ck.slot(), "checkpoint is AT the handoff tip");
      PeerHeaderValidator resumed = validator(ck.nonces(), ck.epoch(), ck.opcertCounters());
      assertArrayEquals(
          serial.epochNonce(),
          resumed.epochNonce(),
          "a --peers resume seeded from the turbo checkpoint has the SERIAL epoch η");
      assertArrayEquals(
          serial.nextEpochNonce(),
          resumed.nextEpochNonce(),
          "and the SERIAL next-epoch η (the leadership-schedule projection)");
      assertEquals(serial.currentEpoch(), resumed.currentEpoch(), "and the serial epoch");
      assertEquals(
          serial.opcertCountersSnapshot(),
          resumed.opcertCountersSnapshot(),
          "and the serial CONS-5 op-cert counters");
    }
  }

  @Test
  void aMidSpanCrashAndRestartStillHandsOffTheSerialEta(@TempDir Path dir) throws Exception {
    List<byte[]> span = settledSpan();
    PeerHeaderValidator serial = serialFold(span);
    Path node = dir.resolve("crashy");
    int k = 2; // small k so the first pass settles some blocks to disk before the "crash"

    // First turbo pass: apply the front of the span, then CRASH (close the ChainDb/LSM — the
    // volatile fragment is lost, only the settled prefix survives on disk).
    long reopenedTipNo;
    try (Node n1 = new Node(node, k)) {
      n1.store.applyAndStore(span.subList(0, 5));
      n1.chainDb.awaitSettled();
    }

    // Restart: reopen the ChainDb from disk (settled prefix reloads; the volatile tail is gone) and
    // resume — feed the blocks past the reopened tip. The post-turbo fold must re-read the whole
    // reconstructed [S, tip] regardless of where the crash fell.
    try (Node n2 = new Node(node, k)) {
      reopenedTipNo = n2.chainDb.tip().map(b -> b.blockNo()).orElse(-1L);
      List<byte[]> remaining = new ArrayList<>();
      for (int i = 0; i < span.size(); i++) {
        if (i > reopenedTipNo) {
          remaining.add(span.get(i));
        }
      }
      assertTrue(
          remaining.size() >= span.size() - 5, "the volatile tail lost to the crash is re-fed");
      n2.store.applyAndStore(remaining);

      var tip = n2.chainDb.tip().orElseThrow();
      assertEquals(span.size() - 1, tip.blockNo(), "the reconstructed chain reaches the full span");

      Path ckFile = node.resolve("praos-nonce");
      PraosNonceCheckpoint ck =
          TurboResidueNonceCheckpoint.writeAtHandoff(
                  n2.chainDb,
                  snapshotSeed(),
                  0L,
                  new HashMap<>(),
                  SNAPSHOT_HASH,
                  Long.MIN_VALUE,
                  TEN_SLOT_EPOCHS,
                  STABILITY_WINDOW,
                  ckFile)
              .orElseThrow(() -> new AssertionError("no checkpoint after crash/restart"));

      PeerHeaderValidator resumed = validator(ck.nonces(), ck.epoch(), ck.opcertCounters());
      assertArrayEquals(
          serial.epochNonce(),
          resumed.epochNonce(),
          "after a mid-span crash + restart, the handoff η still equals the serial fold");
      assertEquals(serial.currentEpoch(), resumed.currentEpoch(), "and the serial epoch");
    }
  }
}
