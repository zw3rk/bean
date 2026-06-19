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
package com.zw3rk.bean.node.forge;

import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.EpochSchedule;
import com.zw3rk.bean.node.perf.jfr.ForgeEvents;
import com.zw3rk.bean.storage.ChainDb;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongFunction;
import java.util.function.Supplier;

/**
 * Wires bean's block production into the full node (the G7 {@code --producer} path): forge on the
 * <em>followed</em> node's {@link ChainDb} tip, each slot, with the <b>live</b> Praos nonce
 * (maintained across epoch boundaries by {@link BlockProducer}) and this pool's live relative stake
 * σ — the inputs the standalone {@code ForgeServeMain} devnet driver could only approximate (static
 * η, σ = 1). Block bodies are drawn from the shared mempool, so a tx submitted over N2C is forged
 * into bean's next block and the produced block is served to peers over the existing N2N
 * responders.
 *
 * <p>Runs the per-slot loop on a virtual thread until {@code running} turns false. The forge writes
 * to the same {@code ChainDb} the follow loop appends to ({@link ForgeLoop#forgeSlot} is
 * synchronized + {@code ChainDb.addBlock} links on the tip); on a sole-producer devnet the follow
 * adds nothing concurrently, so there is no contention.
 */
public final class ProducerService {

  private ProducerService() {}

  /**
   * Start the producer thread. {@code seedNonces}/{@code seedEpoch} come from the snapshot (the
   * producer evolves them as it forges); {@code sigmaForEpoch} yields this pool's σ for an epoch
   * (the live ledger tracker on a real network; a fixed value on a sole-pool devnet); {@code
   * protocolMajor} is the chain's enacted major (the minor is the bean fingerprint). {@code
   * pendingTxs} supplies each block's body (drawn from the mempool — empty list ⇒ empty block);
   * {@code onForged} (nullable) runs after each forged block, e.g. to drain the mempool of the txs
   * it carried so they are not re-forged. {@code mayForge} (nullable, checked each slot before
   * forging) gates production on the tip being forgeable — it returns false when bean's header
   * validation rejected the current tip (G3 enforce-prep), so the producer never builds on a tip
   * bean considers illegitimately produced; null ⇒ always forge.
   *
   * @return the producer thread (already started)
   */
  public static Thread start(
      ChainDb chainDb,
      PoolKeys keys,
      EpochSchedule epochs,
      SlotClock slotClock,
      long slotsPerKesPeriod,
      int maxKesEvolutions,
      int protocolMajor,
      PraosNonces seedNonces,
      long seedEpoch,
      long stabilityWindow,
      Ratio activeSlotCoeff,
      Supplier<List<com.zw3rk.bean.ledger.conway.RawTx>> pendingTxs,
      Consumer<ForgeLoop.Forged> onForged,
      LongFunction<Ratio> sigmaForEpoch,
      BlockProducer.FollowEpochNonce followEpochNonce,
      BooleanSupplier mayForge,
      com.zw3rk.bean.node.LatencyStats latency,
      BooleanSupplier running) {
    SodiumVrf.KeyPair vrf = new SodiumVrf.KeyPair(keys.vrfVerificationKey(), keys.vrfSecretKey());
    ForgeLoop loop =
        new ForgeLoop(
            chainDb,
            vrf,
            keys.coldVerificationKey(),
            keys.opcert(),
            keys.kes(),
            slotsPerKesPeriod,
            maxKesEvolutions,
            protocolMajor,
            BlockForge.BEAN_PROTOCOL_MINOR);
    ForgeService service = new ForgeService(loop, slotClock, pendingTxs);
    BlockProducer producer =
        new BlockProducer(
            service::tick,
            slotClock::currentSlot,
            epochs,
            stabilityWindow,
            activeSlotCoeff,
            seedNonces,
            seedEpoch,
            sigmaForEpoch,
            followEpochNonce);

    String poolId = HexFormat.of().formatHex(keys.coldVerificationKey());
    Thread t =
        Thread.ofVirtual()
            .name("block-producer")
            .start(
                () -> {
                  System.out.printf(
                      "⚒️  block producer started (pool cold key %s…, protocol %d.%d)%n",
                      poolId.substring(0, Math.min(16, poolId.length())),
                      protocolMajor,
                      BlockForge.BEAN_PROTOCOL_MINOR);
                  while (running.getAsBoolean()) {
                    try {
                      Instant now = Instant.now();
                      Clock clock = Clock.fixed(now, ZoneOffset.UTC);
                      // G3 enforce-prep: only forge when the tip is forgeable (mayForge). In
                      // monitor
                      // mode mayForge logs an advisory but still returns true; in enforce mode it
                      // returns false when bean's header validation rejected the tip — so the
                      // producer never builds on a tip bean considers illegitimately produced. The
                      // slot is still slept through, so the loop stays aligned to slot boundaries.
                      if (mayForge == null || mayForge.getAsBoolean()) {
                        long produceStart = System.nanoTime();
                        Optional<ForgeLoop.Forged> forged = producer.produce(clock);
                        long produceMs = (System.nanoTime() - produceStart) / 1_000_000;
                        // bean.forge.* (live-perf D9): a per-slot leadership outcome and, when we
                        // led, how late after slot start the block's bytes were ready.
                        emitLeadership(slotClock.currentSlot(clock), forged.isPresent());
                        forged.ifPresent(
                            b -> {
                              long totalMs = emitForged(b, slotClock); // slot start → bytes ready
                              // Split the total: `wake` = how late the producer thread woke after
                              // the slot boundary (the scheduling/jitter term we suspect
                              // dominates);
                              // `work` = produce() itself (leadership VRF + KES sign + encode +
                              // append, further broken down by ForgeLoop's per-stage line).
                              long wakeMs =
                                  Math.max(
                                      0,
                                      Duration.between(slotClock.startOf(b.slot()), now)
                                          .toMillis());
                              latency.record("forge", totalMs, b.slot());
                              latency.record("forge.wake", wakeMs, b.slot());
                              latency.record("forge.work", produceMs, b.slot());
                              System.out.printf(
                                  "⚒️  forged block %d at slot %d (wake %dms + work %dms ="
                                      + " %dms after slot start), hash %s%n",
                                  b.blockNo(),
                                  b.slot(),
                                  wakeMs,
                                  produceMs,
                                  totalMs,
                                  HexFormat.of().formatHex(b.hash()));
                              // Drain the mempool of exactly the txs this block carried (or any
                              // other post-forge hook). The snapshot the pendingTxs supplier
                              // captured for THIS forge tick is what onForged removes, so it
                              // stays precise: the loop is single-threaded, ChainDb.addBlock
                              // already rejected a same-slot rival, and by the next slot the
                              // drained txs are gone — no double-include across bean's pools.
                              if (onForged != null) {
                                onForged.accept(b);
                              }
                            });
                      }
                      long slot = slotClock.currentSlot(clock);
                      long sleepMs =
                          Math.max(
                              1, Duration.between(now, slotClock.startOf(slot + 1)).toMillis());
                      Thread.sleep(sleepMs);
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                      return;
                    } catch (RuntimeException e) {
                      // Never let one slot's failure kill the producer loop.
                      System.err.println("block producer: slot skipped on error: " + e);
                    }
                  }
                });
    return t;
  }

  // --- bean.forge.* JFR emission (live-perf D9; free when no recording is active) ---

  private static void emitLeadership(long slot, boolean forged) {
    ForgeEvents.Leadership ev = new ForgeEvents.Leadership();
    if (ev.shouldCommit()) {
      ev.slot = slot;
      ev.forged = forged;
      ev.commit();
    }
  }

  /** Emit the JFR event and return how late after the slot's start the forged bytes were ready. */
  private static long emitForged(ForgeLoop.Forged b, SlotClock slotClock) {
    long firstByteDelayMs = Duration.between(slotClock.startOf(b.slot()), Instant.now()).toMillis();
    ForgeEvents.Forged ev = new ForgeEvents.Forged();
    if (ev.shouldCommit()) {
      ev.slot = b.slot();
      ev.blockNo = b.blockNo();
      ev.firstByteDelayMs = firstByteDelayMs; // timeliness
      ev.commit();
    }
    return firstByteDelayMs;
  }
}
