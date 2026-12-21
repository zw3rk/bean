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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.LeiosHeaderMode;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.ForgeSyncGate;
import com.zw3rk.bean.node.ForgeSyncGate.BestCandidateTip;
import com.zw3rk.bean.node.ForgeSyncGate.LegacySkip;
import com.zw3rk.bean.node.NodeConfig.ForgeVetoMode;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A block bean already knows (a validated candidate higher than its tip, from an earlier slot) but
 * has not adopted when its own slot starts: the leader-only gate waits for it, then forges on the
 * newest tip. Never gives the slot up.
 */
final class ForgePendingWaitTest {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;
  private static final Ratio ONE = Ratio.of(1, 1);
  private static final byte[] NONCE = bytes(4, 32);
  private static final long LED_SLOT = 111;
  private static final long PENDING_SLOT = 108;
  private static final long NO_LIMIT = Long.MAX_VALUE / 2;

  private static BestCandidateTip candidate(long blockNo, long slot) {
    return new BestCandidateTip(
        new SelectView(blockNo, slot, new byte[0], 0, new byte[0]), bytes(9, 32));
  }

  /** Adds the pending block (height 1, slot 108) to the chain after {@code delayMs}. */
  private static Thread adoptLater(ChainDb db, long delayMs, byte[] hash) {
    Thread t =
        new Thread(
            () -> {
              try {
                Thread.sleep(delayMs);
              } catch (InterruptedException e) {
                return;
              }
              var tip = db.tip().orElseThrow();
              db.addBlock(
                  new ChainDb.Block(
                      tip.blockNo() + 1,
                      PENDING_SLOT,
                      hash,
                      tip.hash(),
                      new byte[] {1},
                      new byte[] {2}));
            });
    t.start();
    return t;
  }

  @Test
  void pendingBlockAdoptedWithinTheBoundIsBuiltOn(@TempDir Path dir) throws Exception {
    ForgeLoop loop = loop(dir);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow(); // tip: height 0, slot 100
    ForgePendingWait.Stats stats = new ForgePendingWait.Stats();
    loop.setForgeableGate(
        ForgePendingWait.wrap(
            null,
            loop.chainDb(),
            () -> candidate(1, PENDING_SLOT),
            s -> NO_LIMIT,
            () -> 0L,
            null,
            2_000,
            stats));
    List<byte[]> pushed = new ArrayList<>();
    loop.setBlockPushSink((h, b) -> pushed.add(h));
    byte[] pendingHash = bytes(77, 32);
    Thread t = adoptLater(loop.chainDb(), 150, pendingHash);

    ForgeLoop.Forged f = loop.forgeSlot(LED_SLOT, NONCE, ONE, ONE).orElseThrow();
    t.join();

    assertArrayEquals(pendingHash, f.prevHash(), "built on the block that was pending");
    assertEquals(2, f.blockNo());
    assertEquals(1, pushed.size(), "exactly one block");
    assertEquals(1, stats.adopted());
    assertEquals(0, stats.timeout());
    assertTrue(stats.waitedMs() >= 100, "it really waited: " + stats.waitedMs());
  }

  @Test
  void pendingBlockNotAdoptedInTimeForgesOnTheCurrentTip(@TempDir Path dir) throws Exception {
    ForgeLoop loop = loop(dir);
    var oldTip = loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    ForgePendingWait.Stats stats = new ForgePendingWait.Stats();
    loop.setForgeableGate(
        ForgePendingWait.wrap(
            null,
            loop.chainDb(),
            () -> candidate(1, PENDING_SLOT),
            s -> NO_LIMIT,
            () -> 0L,
            null,
            120,
            stats));

    long t0 = System.nanoTime();
    ForgeLoop.Forged f = loop.forgeSlot(LED_SLOT, NONCE, ONE, ONE).orElseThrow();
    long ms = (System.nanoTime() - t0) / 1_000_000L;

    assertArrayEquals(oldTip.hash(), f.prevHash(), "no skip: forged on the tip we have");
    assertEquals(1, f.blockNo());
    assertEquals(1, stats.timeout());
    assertEquals(0, stats.adopted());
    assertTrue(ms >= 100, "waited out the bound: " + ms);
  }

  /**
   * (+) The wait records what it waited for its led slot ({@link ForgeSlotWait}), so the certifying
   * EB budget, counted from the slot start, can leave the gate's wait out.
   */
  @Test
  void theWaitRecordsItsSlotWait(@TempDir Path dir) throws Exception {
    ForgeLoop loop = loop(dir);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    ForgePendingWait.Stats stats = new ForgePendingWait.Stats();
    loop.setForgeableGate(
        ForgePendingWait.wrap(
            null,
            loop.chainDb(),
            () -> candidate(1, PENDING_SLOT),
            s -> NO_LIMIT,
            () -> 0L,
            null,
            120,
            stats));
    loop.forgeSlot(LED_SLOT, NONCE, ONE, ONE).orElseThrow();
    long recorded = stats.slotWait().nanosFor(LED_SLOT);
    assertTrue(recorded >= 100_000_000L, "the slot's wait is recorded: " + recorded);
    assertTrue(
        Math.abs(recorded / 1_000_000L - stats.waitedMs()) <= 1, "the same wait as the counter");
    assertEquals(0L, stats.slotWait().nanosFor(LED_SLOT + 1), "another slot waited nothing");
  }

  @Test
  void waitIsCutShortBySlotTimeLeft(@TempDir Path dir) throws Exception {
    ForgeLoop loop = loop(dir);
    var oldTip = loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    ForgePendingWait.Stats stats = new ForgePendingWait.Stats();
    // 100 ms left in the slot: less than the build reserve, so no wait at all.
    loop.setForgeableGate(
        ForgePendingWait.wrap(
            null,
            loop.chainDb(),
            () -> candidate(1, PENDING_SLOT),
            s -> 100_000_000L,
            () -> 0L,
            null,
            5_000,
            stats));

    long t0 = System.nanoTime();
    ForgeLoop.Forged f = loop.forgeSlot(LED_SLOT, NONCE, ONE, ONE).orElseThrow();
    long ms = (System.nanoTime() - t0) / 1_000_000L;

    assertArrayEquals(oldTip.hash(), f.prevHash());
    assertEquals(1, stats.timeout());
    assertTrue(ms < 2_000, "did not wait out the 5 s bound: " + ms);
  }

  @Test
  void noPendingCandidateMeansNoWait(@TempDir Path dir) throws Exception {
    ForgeLoop loop = loop(dir);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    ForgePendingWait.Stats stats = new ForgePendingWait.Stats();
    AtomicReference<BestCandidateTip> cand = new AtomicReference<>();
    loop.setForgeableGate(
        ForgePendingWait.wrap(
            null, loop.chainDb(), cand::get, s -> NO_LIMIT, () -> 0L, null, 5_000, stats));

    // none known; level with the tip; higher but not from an earlier slot
    BestCandidateTip[] cases = {
      null, candidate(0, 100), candidate(1, LED_SLOT), candidate(1, LED_SLOT + 5)
    };
    long slot = LED_SLOT;
    for (BestCandidateTip c : cases) {
      cand.set(c);
      long t0 = System.nanoTime();
      ForgeLoop.Forged f = loop.forgeSlot(slot, NONCE, ONE, ONE).orElseThrow();
      assertTrue((System.nanoTime() - t0) / 1_000_000L < 2_000, "no wait for " + c);
      assertEquals(slot, f.slot());
      slot += 3;
    }
    assertEquals(4, stats.none());
    assertEquals(0, stats.timeout());
    assertEquals(0, stats.adopted());
  }

  @Test
  void zeroDisablesTheWaitAndReturnsTheInnerGate(@TempDir Path dir) throws Exception {
    ForgeLoop loop = loop(dir);
    var oldTip = loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    ForgeLoop.ForgeableGate inner = (slot, tip) -> ForgeLoop.Verdict.forgeOn(tip);
    ForgePendingWait.Stats stats = new ForgePendingWait.Stats();
    ForgeLoop.ForgeableGate gate =
        ForgePendingWait.wrap(
            inner,
            loop.chainDb(),
            () -> candidate(1, PENDING_SLOT),
            s -> NO_LIMIT,
            () -> 0L,
            null,
            0,
            stats);
    assertSame(inner, gate);
    loop.setForgeableGate(gate);
    // The block lands 150 ms in; with the wait off the forge does not see it.
    adoptLater(loop.chainDb(), 150, bytes(77, 32));

    ForgeLoop.Forged f = loop.forgeSlot(LED_SLOT, NONCE, ONE, ONE).orElseThrow();

    assertArrayEquals(oldTip.hash(), f.prevHash(), "forged on the old tip, as before");
    assertEquals(0, stats.adopted() + stats.timeout() + stats.none());
  }

  @Test
  void oneAboveForgesWithAndWithoutTheWait_vetoge2() {
    // vetoge2 (peer ≥2 ahead): exactly one block above is a fair slot battle (Leios slot 3819712)
    // — the forgeOnPendingCandidate flag no longer decides it; both wirings forge.
    SelectView ourTip = new SelectView(900, 5_000, new byte[0], 0, new byte[0]);
    BestCandidateTip ahead = candidate(901, 5_003);
    for (boolean waitOn : new boolean[] {false, true}) {
      LegacySkip skip =
          ForgeSyncGate.legacyForgeSkip(
              ForgeVetoMode.OFF,
              5_000,
              5_000,
              5_150,
              true,
              ourTip,
              ahead,
              true,
              ChainOrder.conway(),
              true,
              waitOn);
      assertEquals(
          LegacySkip.NONE, skip, "one above forges with the wait " + (waitOn ? "on" : "off"));
    }
    // The equal-height VRF fork gate is untouched by the flag: a level winning sibling still skips.
    BestCandidateTip level =
        new BestCandidateTip(
            new SelectView(900, 5_000, new byte[0], 0, new byte[] {(byte) 0xff}), bytes(8, 32));
    SelectView weak = new SelectView(900, 5_000, new byte[0], 0, new byte[] {(byte) 0xff});
    LegacySkip off = fork(weak, level, false);
    assertEquals(off, fork(weak, level, true), "the flag does not touch the equal-height gate");
  }

  @Test
  void aGapOfTwoOrMoreStillSkipsTheSlot() {
    SelectView ourTip = new SelectView(900, 5_000, new byte[0], 0, new byte[0]);
    for (long gap : new long[] {2, 3}) {
      assertEquals(
          LegacySkip.TIP_TOO_STALE,
          ForgeSyncGate.legacyForgeSkip(
              ForgeVetoMode.OFF,
              5_000,
              5_000,
              5_150,
              true,
              ourTip,
              candidate(900 + gap, 5_003),
              true,
              ChainOrder.conway(),
              true,
              true),
          "gap " + gap + " cannot be caught up by waiting");
    }
    // one block above from the led slot is a same-slot battle — the fairest kind — so it
    // forges too (vetoge2: only a gap of two or more skips).
    assertEquals(
        LegacySkip.NONE,
        ForgeSyncGate.legacyForgeSkip(
            ForgeVetoMode.OFF,
            5_000,
            5_000,
            5_150,
            true,
            ourTip,
            candidate(901, 5_150),
            true,
            ChainOrder.conway(),
            true,
            true));
  }

  @Test
  void gateSkipsWhenTheCandidateIsTwoAheadOrGrowsDuringTheWait(@TempDir Path dir) throws Exception {
    ForgeLoop loop = loop(dir);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    ForgePendingWait.Stats stats = new ForgePendingWait.Stats();
    ForgeLoop.ForgeableGate two =
        ForgePendingWait.wrap(
            null,
            loop.chainDb(),
            () -> candidate(2, PENDING_SLOT),
            s -> NO_LIMIT,
            () -> 0L,
            null,
            2_000,
            stats);
    long t0 = System.nanoTime();
    assertTrue(!two.decide(LED_SLOT, loop.chainDb().tip()).forge());
    assertTrue((System.nanoTime() - t0) / 1_000_000L < 1_000, "no wait for a hopeless gap");
    assertEquals(1, stats.skipped());

    AtomicReference<BestCandidateTip> cand = new AtomicReference<>(candidate(1, PENDING_SLOT));
    ForgeLoop.ForgeableGate grows =
        ForgePendingWait.wrap(
            null, loop.chainDb(), cand::get, s -> NO_LIMIT, () -> 0L, null, 150, stats);
    new Thread(
            () -> {
              try {
                Thread.sleep(50);
              } catch (InterruptedException e) {
                return;
              }
              cand.set(candidate(3, PENDING_SLOT + 1));
            })
        .start();
    assertTrue(
        !grows.decide(LED_SLOT + 1, loop.chainDb().tip()).forge(), "timeout, target > tip+1");
    assertEquals(2, stats.skipped());
  }

  /**
   * E15 (f): under ENFORCE the inner gate's late-spin can catch a two-block gap up, so the pending
   * wait hands the slot over instead of skipping before the spin runs. Without the flag (OFF and
   * MONITOR have no late-spin) the skip stays.
   */
  @Test
  void aGapOfTwoIsHandedToTheInnerGateWhenItOwnsTheWait(@TempDir Path dir) throws Exception {
    ForgeLoop loop = loop(dir);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    ForgePendingWait.Stats stats = new ForgePendingWait.Stats();
    List<Long> innerSlots = new ArrayList<>();
    ForgeLoop.ForgeableGate inner =
        (slot, tip) -> {
          innerSlots.add(slot);
          return ForgeLoop.Verdict.forgeOn(tip);
        };

    ForgeLoop.ForgeableGate enforce =
        ForgePendingWait.wrap(
            inner,
            loop.chainDb(),
            () ->
                new ForgeSyncGate.ForgeGateSnapshot(
                    candidate(2, PENDING_SLOT), ForgeSyncGate.WeightedBoosts.INACTIVE, null),
            s -> NO_LIMIT,
            () -> 0L,
            null,
            2_000,
            stats,
            true);
    long t0 = System.nanoTime();
    assertTrue(enforce.decide(LED_SLOT, loop.chainDb().tip()).forge());
    assertTrue((System.nanoTime() - t0) / 1_000_000L < 1_000, "the pending wait did not wait");
    assertEquals(List.of(LED_SLOT), innerSlots, "the late-spin gate got the slot");
    assertEquals(0, stats.skipped());

    ForgeLoop.ForgeableGate legacy =
        ForgePendingWait.wrap(
            inner,
            loop.chainDb(),
            () ->
                new ForgeSyncGate.ForgeGateSnapshot(
                    candidate(2, PENDING_SLOT), ForgeSyncGate.WeightedBoosts.INACTIVE, null),
            s -> NO_LIMIT,
            () -> 0L,
            null,
            2_000,
            stats,
            false);
    assertTrue(!legacy.decide(LED_SLOT + 1, loop.chainDb().tip()).forge());
    assertEquals(1, stats.skipped(), "without a late-spin the skip stays");
    assertEquals(List.of(LED_SLOT), innerSlots, "the skip never reached the inner gate");
  }

  /**
   * E15 (g): an interrupted wait returns at once instead of busy-spinning to its deadline, and
   * skips the slot (an interrupted thread cannot append safely).
   */
  @Test
  void anInterruptedWaitReturnsAtOnceNotAtTheDeadline(@TempDir Path dir) throws Exception {
    ForgeLoop loop = loop(dir);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    ForgePendingWait.Stats stats = new ForgePendingWait.Stats();
    ForgeLoop.ForgeableGate gate =
        ForgePendingWait.wrap(
            null,
            loop.chainDb(),
            () -> candidate(1, PENDING_SLOT),
            s -> NO_LIMIT,
            () -> 0L,
            null,
            5_000,
            stats);

    Thread.currentThread().interrupt();
    long t0 = System.nanoTime();
    ForgeLoop.Verdict v;
    try {
      v = gate.decide(LED_SLOT, loop.chainDb().tip());
      assertTrue(Thread.currentThread().isInterrupted(), "the interrupt flag is left set");
    } finally {
      Thread.interrupted(); // clear it for the rest of the suite
    }
    long ms = (System.nanoTime() - t0) / 1_000_000L;

    assertTrue(!v.forge(), "an interrupted thread does not forge: the slot is skipped");
    assertTrue(ms < 500, "returned in " + ms + " ms, not at the 5 s deadline");
    assertEquals(1, stats.closed());
  }

  @Test
  void aRetryOfTheSameSlotDoesNotWaitOrCountAgain(@TempDir Path dir) throws Exception {
    ForgeLoop loop = loop(dir);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    ForgePendingWait.Stats stats = new ForgePendingWait.Stats();
    java.util.concurrent.atomic.AtomicInteger candidateQueries =
        new java.util.concurrent.atomic.AtomicInteger();
    ForgeLoop.ForgeableGate gate =
        ForgePendingWait.wrap(
            null,
            loop.chainDb(),
            () -> {
              candidateQueries.incrementAndGet();
              return candidate(1, PENDING_SLOT);
            },
            s -> NO_LIMIT,
            () -> 0L,
            null,
            150,
            stats);
    assertTrue(gate.decide(LED_SLOT, loop.chainDb().tip()).forge());
    int queriesAfterFirst = candidateQueries.get();
    assertTrue(queriesAfterFirst > 0, "the first consult took the wait path");
    // Deterministic, not timing-based: a retry must never query the wait-path candidate supplier.
    assertTimeoutPreemptively(
        java.time.Duration.ofSeconds(30),
        () -> assertTrue(gate.decide(LED_SLOT, loop.chainDb().tip()).forge()));
    assertEquals(
        queriesAfterFirst,
        candidateQueries.get(),
        "the retry consult does not enter the wait path");
    assertEquals(1, stats.timeout(), "counted once per led slot");
  }

  @Test
  void aBuildLongerThanTheBoundShortensTheBudget(@TempDir Path dir) throws Exception {
    ForgeLoop loop = loop(dir);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    ForgePendingWait.Stats stats = new ForgePendingWait.Stats();
    // 500 ms left, last build 450 ms: 50 ms budget, not the 5 s bound.
    ForgeLoop.ForgeableGate gate =
        ForgePendingWait.wrap(
            null,
            loop.chainDb(),
            () -> candidate(1, PENDING_SLOT),
            s -> 500_000_000L,
            () -> 450_000_000L,
            null,
            5_000,
            stats);
    long t0 = System.nanoTime();
    assertTrue(gate.decide(LED_SLOT, loop.chainDb().tip()).forge());
    assertTrue((System.nanoTime() - t0) / 1_000_000L < 1_000);
    assertEquals(1, stats.timeout());
  }

  @Test
  void aClosedStoreIsReportedAsClosedNotTimedOut(@TempDir Path dir) throws Exception {
    ForgeLoop loop = loop(dir);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    ForgePendingWait.Stats stats = new ForgePendingWait.Stats();
    ForgeLoop.ForgeableGate gate =
        ForgePendingWait.wrap(
            null,
            loop.chainDb(),
            () -> candidate(1, PENDING_SLOT),
            s -> NO_LIMIT,
            () -> 0L,
            null,
            5_000,
            stats);
    var tip = loop.chainDb().tip();
    Thread closer =
        new Thread(
            () -> {
              try {
                Thread.sleep(50);
              } catch (InterruptedException e) {
                return;
              }
              loop.chainDb().close();
            });
    closer.start();
    gate.decide(LED_SLOT, tip);
    // The gate sees the store closed as soon as close() begins; wait for close() to finish so the
    // @TempDir cleanup does not race the store's last writes.
    closer.join(10_000);
    assertEquals(1, stats.closed());
    assertEquals(0, stats.timeout());
  }

  private static LegacySkip fork(SelectView ours, BestCandidateTip best, boolean waitOn) {
    return ForgeSyncGate.legacyForgeSkip(
        ForgeVetoMode.OFF,
        5_000,
        5_000,
        5_150,
        true,
        ours,
        best,
        true,
        ChainOrder.conway(),
        true,
        waitOn);
  }

  private static ForgeLoop loop(Path dir) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    ForgeLoop loop =
        new ForgeLoop(chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, 12, 0);
    loop.setLeiosHeaderMode(LeiosHeaderMode.V2);
    return loop;
  }

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  @Test
  void weightedLongerButLighterCandidateNeverSuppressesForge(@TempDir Path dir) throws Exception {
    // CRITICAL-5: our tip block0 boosted +20 (weight 20); candidate block3 (weight 3) is
    // raw-higher by 3 — legacy pending-wait would skip, weighted must forge immediately.
    ForgeLoop loop = loop(dir);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow(); // tip block 0
    byte[] tipHash = loop.chainDb().tip().orElseThrow().hash();
    ForgePendingWait.Stats stats = new ForgePendingWait.Stats();
    loop.setForgeableGate(
        ForgePendingWait.wrap(
            null,
            loop.chainDb(),
            () -> candidate(3, PENDING_SLOT),
            s -> NO_LIMIT,
            () -> 0L,
            null,
            2_000,
            stats,
            false,
            () -> new ForgeSyncGate.WeightedBoosts(20L, 0L, true, tipHash)));
    ForgeLoop.Forged f = loop.forgeSlot(LED_SLOT, NONCE, ONE, ONE).orElseThrow();
    assertEquals(1, f.blockNo());
    assertEquals(0, stats.skipped(), "lighter candidate must not suppress a heavier boosted forge");
  }

  @Test
  void weightedShorterHeavierCandidateByTwoSkipsForge(@TempDir Path dir) throws Exception {
    // CRITICAL-5 converse: candidate at the SAME height but boosted +20 is >=2 heavier —
    // forging here is a born-orphan, so the weighted pending gate skips (legacy would forge).
    ForgeLoop loop = loop(dir);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow(); // block 0
    loop.forgeSlot(101, NONCE, ONE, ONE).orElseThrow(); // block 1
    loop.forgeSlot(102, NONCE, ONE, ONE).orElseThrow(); // block 2 (tip)
    byte[] tipHash = loop.chainDb().tip().orElseThrow().hash();
    ForgePendingWait.Stats stats = new ForgePendingWait.Stats();
    loop.setForgeableGate(
        ForgePendingWait.wrap(
            null,
            loop.chainDb(),
            () -> candidate(2, PENDING_SLOT),
            s -> NO_LIMIT,
            () -> 0L,
            null,
            2_000,
            stats,
            false,
            () -> new ForgeSyncGate.WeightedBoosts(0L, 20L, true, tipHash)));
    assertTrue(
        loop.forgeSlot(LED_SLOT, NONCE, ONE, ONE).isEmpty(),
        "shorter/equal-height but >=2 heavier boosted candidate: skip, never forge a born-orphan");
    assertEquals(1, stats.skipped());
  }

  @Test
  void atomicSnapshotGovernsPendingDecisionWithSingleRead(@TempDir Path dir) throws Exception {
    // BLOCKER-3: ForgePendingWait consumes ONE ForgeGateSnapshot at entry. The supplier returns
    // a >=2-heavier boosted snapshot first and an INACTIVE one afterwards: a torn (best, boosts)
    // implementation could forge; the atomic read must skip on the first snapshot alone.
    ForgeLoop loop = loop(dir);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow(); // block 0
    loop.forgeSlot(101, NONCE, ONE, ONE).orElseThrow(); // block 1
    loop.forgeSlot(102, NONCE, ONE, ONE).orElseThrow(); // block 2 (tip)
    byte[] tipHash = loop.chainDb().tip().orElseThrow().hash();
    ForgeSyncGate.ForgeGateSnapshot heavy =
        new ForgeSyncGate.ForgeGateSnapshot(
            candidate(2, PENDING_SLOT),
            new ForgeSyncGate.WeightedBoosts(0L, 20L, true, tipHash),
            tipHash);
    ForgeSyncGate.ForgeGateSnapshot light =
        new ForgeSyncGate.ForgeGateSnapshot(
            candidate(2, PENDING_SLOT), ForgeSyncGate.WeightedBoosts.INACTIVE, tipHash);
    AtomicInteger reads = new AtomicInteger();
    ForgePendingWait.Stats stats = new ForgePendingWait.Stats();
    loop.setForgeableGate(
        ForgePendingWait.wrap(
            null,
            loop.chainDb(),
            () -> reads.incrementAndGet() == 1 ? heavy : light,
            s -> NO_LIMIT,
            () -> 0L,
            null,
            2_000,
            stats,
            false));
    assertTrue(
        loop.forgeSlot(LED_SLOT, NONCE, ONE, ONE).isEmpty(),
        "atomic heavy snapshot: >=2 heavier candidate skips, never a torn born-orphan forge");
    assertEquals(1, stats.skipped());
    assertEquals(1, reads.get(), "exactly one snapshot read for the entry decision");
  }
}
