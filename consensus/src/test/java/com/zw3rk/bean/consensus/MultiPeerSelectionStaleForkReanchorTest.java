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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.MultiPeerSelection.StaleForkReanchorDecision;
import com.zw3rk.bean.consensus.MultiPeerSelection.StaleForkReanchorMode;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Fix 1 (adopt-side fork-lock escape; RCA
 * lode/research/consensus/2026-07-22-leios-sustained-load-tip-wedge.md §6): the pure {@link
 * MultiPeerSelection#staleForkReanchor} decision. It fires ONLY on the conjunction of (a) a
 * strictly-higher stale own-fork, (b) provably far behind wall-clock, (c) a sustained
 * delivery-drought, and (d) a fresher-final-slot fetchable candidate — the narrow gate that makes
 * the escape strictly narrower than the {@code #171} equal-height abandon and #175-safe (never a
 * stale sibling, never near the tip). Each negative below drops exactly one of (a)-(d) and asserts
 * KEEP, so the guards are pinned as tightly as the positive.
 */
final class MultiPeerSelectionStaleForkReanchorTest {

  /** The leios producer selection (abandon ON) — the only path Fix 1 ever arms on. */
  private final MultiPeerSelection selection =
      new MultiPeerSelection(ChainOrder.conway(), /* abandonOwnForkAtEqualHeight= */ true);

  // The follower's live thresholds (mirrored here so the pure decision is asserted at real values):
  // (b) 3× the forge-side 90-slot wall-clock floor, (c) the 45 s delivery-drought window.
  private static final long MAX_BEHIND = 270;
  private static final long DROUGHT_WINDOW_MILLIS = 45_000;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static SelectView view(long blockNo, long slot, int issuer, int vrf) {
    return new SelectView(blockNo, slot, filled(28, issuer), 0, filled(64, vrf));
  }

  // bean's tip: a 5-block private fork, tip block 8 at slot 350 (densely packed, low slots).
  private static final SelectView OUR_TIP = view(8, 350, 0x40, 0x40);
  // the network's fresher candidate: strictly SHORTER (block 7) but a fresher final slot (560 >
  // 350).
  private static final SelectView FRESHER_CANDIDATE = view(7, 560, 0x4A, 0x4A);
  private static final Map<String, SelectView> ONE_FRESHER = Map.of("P", FRESHER_CANDIDATE);

  // A wall-clock far ahead of bean's tip (gap 4650 ≫ 270 = provably far behind) and a drought well
  // past the 45 s window — the two "environment" conditions the positive case holds fixed.
  private static final long WALLCLOCK_FAR = 5000;
  private static final long DROUGHT_PAST = 60_000;

  private Optional<StaleForkReanchorDecision> decide(
      SelectView ourTip, Map<String, SelectView> tips, long wallClock, long droughtMillis) {
    return selection.staleForkReanchor(
        ourTip, tips, wallClock, MAX_BEHIND, droughtMillis, DROUGHT_WINDOW_MILLIS);
  }

  // ---------------------------------------------------------------- the positive (the wedge
  // escape)

  @Test
  void firesOnAStrictlyHigherStaleOwnForkWithAFresherCandidate() {
    Optional<StaleForkReanchorDecision> d =
        decide(OUR_TIP, ONE_FRESHER, WALLCLOCK_FAR, DROUGHT_PAST);
    assertTrue(d.isPresent(), "all of (a)-(d) hold — re-anchor to the fresher network candidate");
    assertEquals("P", d.get().peer());
    assertEquals(FRESHER_CANDIDATE, d.get().candidate());
    assertEquals(
        WALLCLOCK_FAR - OUR_TIP.slot(), d.get().wallClockGap(), "gap = wall-clock − tip slot");
    assertEquals(DROUGHT_PAST, d.get().droughtMillis());
  }

  @Test
  void picksTheStrictBestCandidateAmongSeveralLowerPeers() {
    // Two network peers, both strictly lower than bean; the strict-best (longest, block 7) is
    // chosen.
    Map<String, SelectView> tips =
        Map.of("hi", view(7, 560, 0x4A, 0x10), "lo", view(6, 555, 0x4B, 0x10));
    Optional<StaleForkReanchorDecision> d = decide(OUR_TIP, tips, WALLCLOCK_FAR, DROUGHT_PAST);
    assertTrue(d.isPresent());
    assertEquals("hi", d.get().peer(), "re-anchor to the strict-best (longest) network candidate");
  }

  // ---------------------------------------------------------------- (a): not a strictly-higher
  // fork

  @Test
  void keepsWhenAnEqualHeightCandidateExists() {
    // An equal-height sibling is handled by #171/#175 in bestPeer, NOT by the stale-fork escape.
    Map<String, SelectView> tips = Map.of("P", view(8, 560, 0x4A, 0x4A));
    assertTrue(
        decide(OUR_TIP, tips, WALLCLOCK_FAR, DROUGHT_PAST).isEmpty(),
        "equal height ⇒ not a strictly-higher own-fork ⇒ KEEP");
  }

  @Test
  void keepsWhenTheNetworkIsStrictlyHigher() {
    // If a candidate is higher, bean is NOT ahead — bestPeer's clause-1 would already adopt it.
    Map<String, SelectView> tips = Map.of("P", view(9, 560, 0x4A, 0x4A));
    assertTrue(decide(OUR_TIP, tips, WALLCLOCK_FAR, DROUGHT_PAST).isEmpty());
  }

  @Test
  void keepsWhenThereAreNoCandidates() {
    assertTrue(decide(OUR_TIP, Map.of(), WALLCLOCK_FAR, DROUGHT_PAST).isEmpty());
  }

  // ---------------------------------------------------------------- (b): not far behind wall-clock

  @Test
  void keepsWhenBeanIsNearTheTip() {
    // The #175 guard: never abandon our higher fork when we are at/near the tip (gap 50 < 270),
    // even
    // though a fresher-slot candidate exists. This is the primary safety against churn.
    long nearWallClock = OUR_TIP.slot() + 50;
    assertTrue(
        decide(OUR_TIP, ONE_FRESHER, nearWallClock, DROUGHT_PAST).isEmpty(),
        "not far behind wall-clock ⇒ KEEP (never abandon a near-tip higher fork)");
  }

  @Test
  void keepsWhenTheWallClockIsUnknown() {
    assertTrue(
        decide(OUR_TIP, ONE_FRESHER, -1L, DROUGHT_PAST).isEmpty(),
        "unknown wall-clock (< 0) ⇒ KEEP");
  }

  // ---------------------------------------------------------------- (c): no sustained drought

  @Test
  void keepsWhenTheDroughtIsShort() {
    assertTrue(
        decide(OUR_TIP, ONE_FRESHER, WALLCLOCK_FAR, 10_000).isEmpty(),
        "drought under the 45 s window ⇒ KEEP");
  }

  // ---------------------------------------------------------------- (d): candidate is a stale
  // sibling

  @Test
  void keepsWhenTheCandidateIsNotFresherBySlot() {
    // A strictly-shorter candidate whose final slot is OLDER than bean's tip is a stale sibling,
    // not
    // fresher network activity — re-anchoring onto it would be exactly the churn #175 forbids.
    Map<String, SelectView> staleSibling = Map.of("P", view(7, 340, 0x4A, 0x4A));
    assertTrue(
        decide(OUR_TIP, staleSibling, WALLCLOCK_FAR, DROUGHT_PAST).isEmpty(),
        "candidate not fresher by final slot ⇒ KEEP (stale sibling)");
  }

  @Test
  void keepsWhenTheCandidateFinalSlotEqualsOurs() {
    Map<String, SelectView> sameSlot = Map.of("P", view(7, OUR_TIP.slot(), 0x4A, 0x4A));
    assertTrue(decide(OUR_TIP, sameSlot, WALLCLOCK_FAR, DROUGHT_PAST).isEmpty());
  }

  // ---------------------------------------------------------------- the rollout-mode flag parse

  @Test
  void modeParsesOffMonitorEnforceAndDefaultsSafeToOff() {
    assertEquals(StaleForkReanchorMode.OFF, StaleForkReanchorMode.parse(null));
    assertEquals(StaleForkReanchorMode.OFF, StaleForkReanchorMode.parse(""));
    assertEquals(StaleForkReanchorMode.OFF, StaleForkReanchorMode.parse("off"));
    assertEquals(StaleForkReanchorMode.OFF, StaleForkReanchorMode.parse("false"));
    assertEquals(StaleForkReanchorMode.OFF, StaleForkReanchorMode.parse("garbage"));
    assertEquals(StaleForkReanchorMode.MONITOR, StaleForkReanchorMode.parse("monitor"));
    assertEquals(StaleForkReanchorMode.MONITOR, StaleForkReanchorMode.parse("  MONITOR "));
    assertEquals(StaleForkReanchorMode.ENFORCE, StaleForkReanchorMode.parse("enforce"));
    assertEquals(StaleForkReanchorMode.ENFORCE, StaleForkReanchorMode.parse("true"));
  }
}
