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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * The TURBO snapshot-residue catch-up loop (lode/plan/turbo-snapshot-residue.md): plan the settled
 * span, run a bulk pass, and — since the network tip T advances while turbo runs — re-probe and
 * re-extend until the newly-settled residue falls below a unit, then hand off to the serial
 * follower. Driven here with scripted probe/run seams (no network), so the iterate/handoff control
 * flow is exercised in isolation.
 */
final class TurboResidueCatchUpTest {

  private static final long K = 2160;
  private static final int UNIT = 1000;

  private static Tip tip(long blockNo) {
    return new Tip(Point.at(blockNo * 20, new byte[] {(byte) blockNo}), blockNo);
  }

  /** A probe seam that replays a scripted sequence of tip-sets, repeating the last one forever. */
  private static java.util.function.Supplier<List<Tip>> scriptedTips(List<List<Tip>> script) {
    Deque<List<Tip>> q = new ArrayDeque<>(script);
    return () -> q.size() > 1 ? q.poll() : q.peek();
  }

  @Test
  void singlePassThenHandsOffWhenTheTipDidNotAdvance() {
    // Snapshot at 90_000; tip 100_000 ⇒ settled boundary 97_840. One pass reaches it; a re-probe
    // shows the same tip (no advance) ⇒ hand off at 97_840.
    AtomicInteger passes = new AtomicInteger();
    long handoff =
        TurboResidueCatchUp.catchUpLoop(
            90_000,
            K,
            UNIT,
            8,
            scriptedTips(List.of(List.of(tip(100_000)))),
            target -> {
              passes.incrementAndGet();
              return target; // the pass reached its boundary exactly
            });
    assertEquals(100_000 - K, handoff, "hand off at T−k");
    assertEquals(1, passes.get(), "one bulk pass; no re-extend when the tip is static");
  }

  @Test
  void reExtendsWhenTheTipAdvancedByAtLeastAUnitDuringTurbo() {
    // First probe: tip 100_000 (boundary 97_840). While the pass runs, T advances to 101_500
    // (boundary 99_340 — 1_500 more settled ≥ unit) ⇒ a second pass. Then the tip is static ⇒ off.
    AtomicInteger passes = new AtomicInteger();
    long handoff =
        TurboResidueCatchUp.catchUpLoop(
            90_000,
            K,
            UNIT,
            8,
            scriptedTips(List.of(List.of(tip(100_000)), List.of(tip(101_500)))),
            target -> {
              passes.incrementAndGet();
              return target;
            });
    assertEquals(101_500 - K, handoff, "hand off at the advanced T−k");
    assertEquals(2, passes.get(), "re-extended for the ≥1-unit advance");
  }

  @Test
  void doesNotReExtendForASubUnitAdvance() {
    // T advances only 500 blocks during turbo (< unit) — hand off; the follower does the sub-unit
    // tail plus the volatile window.
    AtomicInteger passes = new AtomicInteger();
    long handoff =
        TurboResidueCatchUp.catchUpLoop(
            90_000,
            K,
            UNIT,
            8,
            scriptedTips(List.of(List.of(tip(100_000)), List.of(tip(100_500)))),
            target -> {
              passes.incrementAndGet();
              return target;
            });
    assertEquals(100_000 - K, handoff);
    assertEquals(1, passes.get(), "no second pass for a sub-unit advance");
  }

  @Test
  void skipsTurboEntirelyWhenTheResidueIsBelowAUnit() {
    // Snapshot 99_000, tip 100_000 ⇒ boundary 97_840 < snapshot ⇒ nothing settled to turbo.
    AtomicInteger passes = new AtomicInteger();
    long handoff =
        TurboResidueCatchUp.catchUpLoop(
            99_000,
            K,
            UNIT,
            8,
            scriptedTips(List.of(List.of(tip(100_000)))),
            target -> {
              passes.incrementAndGet();
              return target;
            });
    assertEquals(99_000, handoff, "hand off at the snapshot — the follower does the whole gap");
    assertEquals(0, passes.get(), "no turbo pass at all");
  }

  @Test
  void handsOffWhatWasFetchedWhenAPassFallsShort() {
    // Peers do not serve the whole span: the pass reaches only 95_000 of the 97_840 target. Hand
    // off there rather than loop — the follower fetches the rest serially.
    AtomicInteger passes = new AtomicInteger();
    long handoff =
        TurboResidueCatchUp.catchUpLoop(
            90_000,
            K,
            UNIT,
            8,
            scriptedTips(List.of(List.of(tip(100_000)))),
            target -> {
              passes.incrementAndGet();
              return 95_000; // short of the 97_840 target
            });
    assertEquals(95_000, handoff, "hand off the short-reached boundary");
    assertEquals(1, passes.get(), "a short pass hands off, it does not spin");
  }

  @Test
  void tipRegressionMidLoopNeverRunsABackwardPass() {
    // A later probe returns a LOWER tip (a laggier peer answered / a shallow rollback). The
    // boundary
    // must not regress and no backward pass runs — hand off at the high-water mark.
    AtomicInteger passes = new AtomicInteger();
    long handoff =
        TurboResidueCatchUp.catchUpLoop(
            90_000,
            K,
            UNIT,
            8,
            scriptedTips(List.of(List.of(tip(100_000)), List.of(tip(98_000)))),
            target -> {
              passes.incrementAndGet();
              return target;
            });
    assertEquals(100_000 - K, handoff, "boundary held at the monotone high-water mark");
    assertEquals(1, passes.get(), "the regressed re-probe triggers no second pass");
  }

  @Test
  void respectsTheMaxPassBoundEvenWhenTheTipKeepsRacing() {
    // A pathological tip that advances a full unit on every probe must not loop forever.
    AtomicInteger passes = new AtomicInteger();
    java.util.function.Supplier<List<Tip>> everAdvancing =
        () -> List.of(tip(100_000L + 2_000L * passes.get()));
    long handoff =
        TurboResidueCatchUp.catchUpLoop(
            90_000,
            K,
            UNIT,
            3,
            everAdvancing,
            target -> {
              passes.incrementAndGet();
              return target;
            });
    assertEquals(3, passes.get(), "capped at maxPasses");
    assertTrue(handoff > 90_000, "still made forward progress");
  }
}
