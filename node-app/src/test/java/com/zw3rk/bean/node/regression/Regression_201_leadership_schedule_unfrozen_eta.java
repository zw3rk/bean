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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.LeaderElection;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.HeaderMonitor;
import com.zw3rk.bean.node.LiveEpochNonce;
import java.math.BigInteger;
import java.util.Collections;
import java.util.List;
import java.util.SortedSet;
import java.util.TreeSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * #201 — the node published a <b>next-epoch η it had not yet frozen</b>, so both leadership-schedule
 * consumers (the operator iCalendar and, worse, the producer's forge-facing {@code
 * LeadershipScheduleProvider}) baked a schedule from a still-evolving candidate nonce.
 *
 * <p><b>Field evidence, mainnet node-1, 2026-08-02</b>, while catching up from the 9.5-day #156
 * wedge. Epoch 646's schedule was emitted twice, and epoch 647's twice, each time from the same pool
 * with the same σ source — and the two slot sets for the same epoch are <b>disjoint</b>:
 *
 * <pre>
 * 10:08:58Z  epoch 646 → [193756695, 193892909, 193912791, 193938679, 193968974, 194021677,
 *                         194054349, 194094708]   (tip still in epoch 645)
 * 14:28:08Z  epoch 646 → [193773513, 193991647, 194058946]                (tip now in epoch 646)
 * 14:29:48Z  epoch 647 → [194142566, 194359608, 194478267]   (tip still in epoch 646)
 * 21:46:59Z  epoch 647 → [194291182, 194296837, 194533624]   (tip now in epoch 647)
 * </pre>
 *
 * <p><b>Why that pins the cause to η and not σ.</b> The Praos test is {@code leaderValue(VRF(slot,
 * η)) < 1 − (1−f)^σ}. σ enters only through the threshold, which is monotone in σ, so for a fixed η
 * and VRF key the leader set for a smaller σ is a <b>subset</b> of the set for a larger σ — a σ
 * error (a stale snapshot, a mis-keyed epoch distribution, σ-6) can only grow or shrink one set, it
 * can never replace it with a disjoint one. Disjoint sets therefore prove the VRF <em>input</em>
 * moved, i.e. η. This test encodes both halves: the nesting property, and the observed disjointness.
 *
 * <p><b>The mechanism.</b> {@link LiveEpochNonce#nextEpochNonce} served the winning validator's
 * projected η(E+1) unconditionally. η(E+1) = {@code candidate ⭒ lastEpochBlock} is final only once
 * <em>our own</em> chain passes {@code firstSlot(E+1) − 4k/f}; until then the candidate is still
 * evolving with every block folded. Both readiness gates keyed off the wrong clock — the iCalendar
 * loop off {@link LiveEpochNonce#networkTipSlot} (the highest tip a <em>peer</em> announced) and
 * {@code LeadershipScheduleProvider.etaReady} off the forge loop's <em>wall-clock</em> slot — so
 * while the node was ~818 000 slots behind, both read "frozen" from the network's progress while our
 * own fold was an epoch short of the freeze point.
 *
 * <p>The fix is at the source rather than at either gate: a validator that has not frozen its
 * candidate publishes no next-epoch η at all, so {@code forEpoch(E+1)} and {@code nextEpochNonce()}
 * return {@code null} and every consumer defers — the emitter withholds, the provider reports {@code
 * ETA_NOT_READY}, and the producer falls back to the live per-slot leader check.
 */
final class Regression_201_leadership_schedule_unfrozen_eta {

  private static final long MAINNET_K = 2160;
  private static final long WINDOW = HeaderMonitor.randomnessStabilisationWindow(MAINNET_K);
  private static final EpochSchedule MAINNET = EpochSchedule.forNetwork("mainnet");

  private static final byte[] ETA_646 = filled((byte) 0x64);
  private static final byte[] PROJECTED_647 = filled((byte) 0x65);

  /** node-1's own applied tip when it emitted epoch 647's schedule the first time (2026-08-02). */
  private static final long TIP_INSIDE_646 = 193_716_099L;

  @Test
  @DisplayName("a validator that has not frozen its candidate publishes no next-epoch η")
  void unfrozenNextEpochNonceIsNotServed() {
    LiveEpochNonce live = new LiveEpochNonce();
    // Peers announce a tip deep inside epoch 647 — the node is 818 000 slots behind them.
    live.observeNetworkTip(194_114_469L);
    long freezePoint = MAINNET.firstSlotOf(647) - WINDOW;
    assertTrue(TIP_INSIDE_646 < freezePoint, "the field tip really was short of the freeze point");

    live.set(646, ETA_646, PROJECTED_647, frozen(TIP_INSIDE_646, 646));

    // (−) the failing case: before OUR chain reaches the freeze point, η(647) must not be served,
    // however far ahead the peer-announced network tip is.
    assertNull(live.nextEpochNonce(), "an unfrozen candidate η must not be published");
    assertNull(live.forEpoch(647), "nor served through forEpoch — the producer must defer");
    // The current epoch's η is unaffected: it was finalised at the boundary we already crossed.
    assertArrayEquals(ETA_646, live.forEpoch(646), "η for the epoch we are IN stays available");
  }

  @Test
  @DisplayName("once our own fold passes the stabilisation point the next-epoch η is served")
  void frozenNextEpochNonceIsServed() {
    LiveEpochNonce live = new LiveEpochNonce();
    long atFreeze = MAINNET.firstSlotOf(647) - WINDOW;

    // (+) the correct case: our own tip has reached the freeze point, so η(647) is final.
    live.set(646, ETA_646, PROJECTED_647, frozen(atFreeze, 646));

    assertArrayEquals(PROJECTED_647, live.nextEpochNonce(), "a frozen candidate η is published");
    assertArrayEquals(PROJECTED_647, live.forEpoch(647), "and served for the next epoch (FOLLOW-6)");
    assertNull(live.forEpoch(648), "two epochs out is still unknowable");
  }

  @Test
  @DisplayName("the field-observed slot sets are disjoint, which only an η change can produce")
  void disjointSlotSetsCannotComeFromSigma() {
    SortedSet<Long> firstEmission =
        new TreeSet<>(
            List.of(
                193_756_695L,
                193_892_909L,
                193_912_791L,
                193_938_679L,
                193_968_974L,
                194_021_677L,
                194_054_349L,
                194_094_708L));
    SortedSet<Long> secondEmission =
        new TreeSet<>(List.of(193_773_513L, 193_991_647L, 194_058_946L));
    assertTrue(
        Collections.disjoint(firstEmission, secondEmission),
        "mainnet epoch 646's two emissions share not one slot");

    // The nesting property that makes the above an η proof: for a fixed leader value, admission is
    // monotone in σ, so the leader set for σ₁ < σ₂ is contained in the set for σ₂. Two schedules
    // computed under one η can therefore only ever be nested, never disjoint.
    Ratio f = Ratio.of(1, 20);
    SortedSet<Long> small = new TreeSet<>();
    SortedSet<Long> large = new TreeSet<>();
    for (long slot = 0; slot < 4_000; slot++) {
      BigInteger leaderValue = syntheticLeaderValue(slot);
      if (LeaderElection.isLeader(leaderValue, Ratio.of(1, 1_000), f)) {
        small.add(slot);
      }
      if (LeaderElection.isLeader(leaderValue, Ratio.of(4, 1_000), f)) {
        large.add(slot);
      }
    }
    assertFalse(small.isEmpty(), "the synthetic sweep must elect something at the smaller σ");
    assertTrue(large.containsAll(small), "a σ change can only ever nest one leader set in another");
  }

  // --- helpers ---------------------------------------------------------------------------------

  /**
   * The candidate-freeze predicate, stated exactly as {@code PraosNonces.applyContribution} states
   * it ({@code beforeFreeze = slot + stabilityWindow < firstSlotOfNextEpoch}): the candidate is
   * frozen once our own folded tip satisfies the negation.
   */
  private static boolean frozen(long ourTipSlot, long currentEpoch) {
    return ourTipSlot + WINDOW >= MAINNET.firstSlotOf(currentEpoch + 1);
  }

  /** A deterministic stand-in for {@code leaderValue(VRF(slot, η))} — no VRF key needed. */
  private static BigInteger syntheticLeaderValue(long slot) {
    return LeaderElection.leaderValue(
        com.zw3rk.bean.crypto.Blake2b.hash256(
            java.nio.ByteBuffer.allocate(Long.BYTES).putLong(slot).array()));
  }

  private static byte[] filled(byte value) {
    byte[] nonce = new byte[32];
    java.util.Arrays.fill(nonce, value);
    return nonce;
  }

  @Test
  @DisplayName("the freeze predicate matches the mainnet window the emitter already uses")
  void freezeWindowMatchesTheEmitter() {
    assertEquals(172_800L, WINDOW, "mainnet 4k/f = 80k");
    assertNotNull(MAINNET, "mainnet epoch schedule");
  }
}
