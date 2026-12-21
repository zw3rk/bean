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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.node.LateForgeSpinner.Result;
import com.zw3rk.bean.node.LateForgeSpinner.TipView;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * #137 (T5): the event-driven {@link LateForgeSpinner}. The FORGE/WAIT/SKIP <em>decision</em> is
 * pure (covered by {@link ForgeVetoTest}); these exercise the event-driven loop wiring — forge a
 * fresh tip now, wake on a freshly-published tip and forge late, or time out and skip — against a
 * real {@link TipEvents} bus. Outcome-deterministic; the timing windows are kept small.
 */
final class LateForgeSpinnerTest {

  private static final long K = 45;
  private static final long S = 1_000; // leader slot
  private static final long WALL = 1_000; // wall-clock slot (held constant for a deterministic lag)

  private static Result spin(
      long windowMillis,
      AtomicLong tipSlot,
      AtomicLong tipBlockNo,
      long bestCand,
      boolean following,
      TipEvents bus) {
    return LateForgeSpinner.awaitForgeableTip(
        S,
        K,
        windowMillis,
        () -> WALL,
        System::currentTimeMillis,
        () -> new LateForgeSpinner.TipView(tipSlot.get(), tipBlockNo.get()),
        () -> bestCand,
        following,
        bus);
  }

  @Test
  @Timeout(10)
  void readsTheTipSnapshotOncePerDecisionIteration() {
    // #133: the spin reads the adopted tip ONCE per iteration (a single TipView supplier call), not
    // twice (once for the slot, once for the block number). A fresh, on-best tip forges on the
    // FIRST
    // iteration, so the supplier is called exactly once. RED before the fix (2 reads/iteration).
    AtomicInteger reads = new AtomicInteger();
    Result r =
        LateForgeSpinner.awaitForgeableTip(
            S,
            K,
            2_000,
            () -> WALL,
            System::currentTimeMillis,
            () -> {
              reads.incrementAndGet();
              return new TipView(S - 5, 500);
            },
            () -> 500,
            true,
            new TipEvents());
    assertTrue(r.shouldForge(), "fresh + on-best ⇒ forge now");
    assertEquals(1, reads.get(), "the tip is read exactly once for the single forge-decision");
  }

  @Test
  @Timeout(10)
  void forgesImmediatelyWhenTheTipIsFresh() {
    Result r = spin(2_000, new AtomicLong(S - 5), new AtomicLong(500), 500, true, new TipEvents());
    assertTrue(r.shouldForge(), "fresh + on-best ⇒ forge now");
    assertTrue(r.waitedMillis() < 500, "did not wait, was " + r.waitedMillis() + "ms");
  }

  @Test
  @Timeout(10)
  void skipsImmediatelyWhenTheSlotIsAlreadyTaken() {
    Result r = spin(2_000, new AtomicLong(S), new AtomicLong(500), 500, true, new TipEvents());
    assertFalse(r.shouldForge(), "tip.slot == S ⇒ slot gone ⇒ skip");
  }

  @Test
  @Timeout(10)
  void soleProducerForgesImmediatelyEvenWhenFarBehind() {
    Result r =
        spin(
            2_000,
            new AtomicLong(S - 100_000),
            new AtomicLong(7),
            Long.MIN_VALUE,
            false,
            new TipEvents());
    assertTrue(r.shouldForge(), "sole producer: veto disabled ⇒ forge");
  }

  @Test
  @Timeout(10)
  void skipsWhenNoFreshTipArrivesWithinTheWindow() {
    AtomicLong tipSlot = new AtomicLong(S - 100); // stale (lag 100 > K)
    long t0 = System.currentTimeMillis();
    Result r = spin(150, tipSlot, new AtomicLong(500), 500, true, new TipEvents());
    long elapsed = System.currentTimeMillis() - t0;
    assertFalse(r.shouldForge(), "stale + no fresh tip in the window ⇒ skip");
    assertTrue(elapsed >= 120, "waited ~the window before skipping, was " + elapsed + "ms");
  }

  @Test
  @Timeout(10)
  void forgesLateWhenAFreshTipArrivesWithinTheWindow() throws Exception {
    AtomicLong tipSlot = new AtomicLong(S - 100); // starts stale
    AtomicLong tipBlockNo = new AtomicLong(500);
    TipEvents bus = new TipEvents();
    // A follow that recovers ~30 ms in: advance the chainDb tip, then publish to wake the spinner.
    Thread.ofVirtual()
        .start(
            () -> {
              sleep(30);
              tipSlot.set(S - 3); // now fresh (lag 3 < K)
              bus.publish(new TipEvent(S - 3, 501, new byte[] {1}, System.currentTimeMillis()));
            });
    Result r = spin(5_000, tipSlot, tipBlockNo, 500, true, bus);
    assertTrue(r.shouldForge(), "woke on the fresh tip ⇒ forge late");
    assertTrue(
        r.waitedMillis() >= 15, "it waited for the fresh tip, was " + r.waitedMillis() + "ms");
  }

  @Test
  @Timeout(10)
  void waitsWhileBehindAValidatedPeerChainThenForgesOnCatchUp() throws Exception {
    AtomicLong tipSlot = new AtomicLong(S - 5); // fresh by wall-clock...
    AtomicLong tipBlockNo =
        new AtomicLong(498); // ...but two blocks behind the best validated chain
    // (vetoge2: one behind is a fair slot battle that forges at once, so the WAIT path needs a
    // gap of two — Leios slot 3819712 forged from one behind without waiting).
    TipEvents bus = new TipEvents();
    Thread.ofVirtual()
        .start(
            () -> {
              sleep(30);
              tipBlockNo.set(500); // adopted the better chain ⇒ now on-best
              bus.publish(new TipEvent(S - 4, 500, new byte[] {1}, System.currentTimeMillis()));
            });
    Result r = spin(5_000, tipSlot, tipBlockNo, 500, true, bus);
    assertTrue(r.shouldForge(), "waited for the height to catch up, then forged");
  }

  private static void sleep(long ms) {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Test
  @Timeout(10)
  void staleBoundBoostsDoNotGateAFreshTipButBoundBoostsDo() {
    // CRITICAL-5: boosts published against a PREVIOUS our-tip hash must be dropped (forTip);
    // the same boosts bound to the current tip hash gate the forge.
    byte[] tipHash = new byte[32];
    java.util.Arrays.fill(tipHash, (byte) 0xAA);
    byte[] staleHash = new byte[32];
    java.util.Arrays.fill(staleHash, (byte) 0xBB);
    SelectView ours = new SelectView(500, S - 5, new byte[28], 0, new byte[64]);
    SelectView cand = new SelectView(498, S - 4, new byte[28], 0, new byte[64]);
    java.util.function.Supplier<ForgeSyncGate.WeightedBoosts> stale =
        () -> new ForgeSyncGate.WeightedBoosts(0, 10, true, staleHash);
    java.util.function.Supplier<ForgeSyncGate.WeightedBoosts> fresh =
        () -> new ForgeSyncGate.WeightedBoosts(0, 10, true, tipHash);
    Result staleResult =
        LateForgeSpinner.awaitForgeableTip(
            S,
            K,
            2_000,
            () -> WALL,
            System::currentTimeMillis,
            () -> new TipView(S - 5, 500, tipHash),
            () -> 500,
            false,
            new TipEvents(),
            () -> ours,
            () -> new ForgeSyncGate.BestCandidateTip(cand, new byte[32]),
            true,
            com.zw3rk.bean.consensus.ChainOrder.conway(),
            stale);
    assertTrue(staleResult.shouldForge(), "stale-bound boosts are ignored: legacy height forges");
    Result freshResult =
        LateForgeSpinner.awaitForgeableTip(
            S,
            K,
            2_000,
            () -> WALL,
            System::currentTimeMillis,
            () -> new TipView(S - 5, 500, tipHash),
            () -> 500,
            false,
            new TipEvents(),
            () -> ours,
            () -> new ForgeSyncGate.BestCandidateTip(cand, new byte[32]),
            true,
            com.zw3rk.bean.consensus.ChainOrder.conway(),
            fresh);
    assertFalse(freshResult.shouldForge(), "bound candidate >=2 heavier: weighted gate skips");
  }

  @Test
  @Timeout(10)
  void atomicSnapshotIsReadOncePerIterationWithNoTornPair() {
    // BLOCKER-3: the spinner consumes ONE ForgeGateSnapshot per iteration. The supplier returns
    // a HEAVY snapshot first and a LIGHT (unboosted) one afterwards: a torn implementation
    // pairing best-from-now with boosts-from-later (or re-reading) would forge; the atomic
    // read must decide on the first snapshot alone — and read the supplier exactly once. The
    // zero window makes the non-forgeable verdict SKIP (not WAIT) on that single iteration.
    byte[] tipHash = new byte[32];
    java.util.Arrays.fill(tipHash, (byte) 0xAA);
    SelectView ours = new SelectView(500, S - 5, new byte[28], 0, new byte[64]);
    SelectView cand = new SelectView(498, S - 4, new byte[28], 0, new byte[64]);
    ForgeSyncGate.ForgeGateSnapshot heavy =
        new ForgeSyncGate.ForgeGateSnapshot(
            new ForgeSyncGate.BestCandidateTip(cand, new byte[32]),
            new ForgeSyncGate.WeightedBoosts(0, 10, true, tipHash),
            tipHash);
    ForgeSyncGate.ForgeGateSnapshot light =
        new ForgeSyncGate.ForgeGateSnapshot(
            new ForgeSyncGate.BestCandidateTip(cand, new byte[32]),
            ForgeSyncGate.WeightedBoosts.INACTIVE,
            tipHash);
    AtomicInteger reads = new AtomicInteger();
    java.util.function.Supplier<ForgeSyncGate.ForgeGateSnapshot> snapSupplier =
        () -> reads.incrementAndGet() == 1 ? heavy : light;
    Result r =
        LateForgeSpinner.awaitForgeableTip(
            S,
            K,
            0,
            () -> WALL,
            System::currentTimeMillis,
            () -> new TipView(S - 5, 500, tipHash),
            () -> 500,
            false,
            new TipEvents(),
            () -> ours,
            snapSupplier,
            true,
            com.zw3rk.bean.consensus.ChainOrder.conway());
    assertFalse(r.shouldForge(), "the single atomic snapshot (heavy) governs: no torn forge");
    assertEquals(1, reads.get(), "exactly one snapshot read for the single decision iteration");
  }
}
