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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Stage A3: the Praos {@link ChainOrder} comparator, clause by clause, against
 * lode/research/consensus/chain-selection.md (sourced from ouroboros-consensus {@code comparePraos}
 * + the outer {@code SelectView} block-number compare). The order laws are pinned separately in
 * {@link ChainOrderProperties}.
 */
final class ChainOrderTest {

  private static final byte[] ISSUER_A = filled(28, 0xA1);
  private static final byte[] ISSUER_B = filled(28, 0xB2);

  private final ChainOrder order = ChainOrder.conway(); // RestrictedVRFTiebreaker 5

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A SelectView with a VRF output equal to a single byte value repeated (for easy ordering). */
  private static SelectView view(
      long blockNo, long slot, byte[] issuer, long issueNo, int vrfByte) {
    return new SelectView(blockNo, slot, issuer, issueNo, filled(64, vrfByte));
  }

  // ---- Clause 1: longest chain ----

  @Test
  void aStrictlyLongerCandidateIsPreferred() {
    SelectView ours = view(100, 10, ISSUER_A, 0, 0x10);
    SelectView longer = view(101, 11, ISSUER_B, 0, 0xFF); // worse VRF, but longer
    assertTrue(order.preferCandidate(ours, longer), "longer chain wins regardless of tiebreak");
    assertFalse(order.preferCandidate(longer, ours), "we never switch back to the shorter chain");
  }

  @Test
  void aStrictlyShorterCandidateIsNotPreferred() {
    SelectView ours = view(101, 11, ISSUER_A, 0, 0xFF); // even with a worse VRF, length dominates
    SelectView shorter = view(100, 10, ISSUER_B, 0, 0x00);
    assertFalse(order.preferCandidate(ours, shorter));
  }

  // ---- Clause 2a: same issuer + slot → higher opcert issueNo ----

  @Test
  void sameIssuerAndSlotPrefersHigherOpcert() {
    SelectView ours = view(100, 50, ISSUER_A, 3, 0x10);
    SelectView higher = view(100, 50, ISSUER_A, 4, 0x10); // same slot+issuer, higher issueNo
    assertTrue(order.preferCandidate(ours, higher));
    assertFalse(order.preferCandidate(higher, ours));
  }

  @Test
  void opcertTiebreakIsArmedOnlyWhenSlotAndIssuerMatch() {
    // Different issuer at the same slot: the opcert counter must NOT decide — it falls through to
    // the VRF tiebreak. Here both VRFs are equal, so neither is preferred.
    SelectView ours = view(100, 50, ISSUER_A, 3, 0x10);
    SelectView other = view(100, 50, ISSUER_B, 9, 0x10); // higher issueNo but different issuer
    assertFalse(order.preferCandidate(ours, other), "opcert must not arm across different issuers");
    assertFalse(order.preferCandidate(other, ours));
  }

  @Test
  void opcertTiebreakIsNotArmedAcrossDifferentSlots() {
    // Same issuer but different slot: opcert is NOT armed (needs slot equality). Falls to VRF;
    // equal
    // VRF here ⇒ no switch.
    SelectView ours = view(100, 50, ISSUER_A, 3, 0x10);
    SelectView other = view(100, 51, ISSUER_A, 9, 0x10);
    assertFalse(order.preferCandidate(ours, other));
    assertFalse(order.preferCandidate(other, ours));
  }

  // ---- Clause 2b: different issuer → lower VRF within the restricted window ----

  @Test
  void withinWindowLowerVrfWins() {
    SelectView ours = view(100, 50, ISSUER_A, 0, 0x80);
    SelectView lowerVrf = view(100, 52, ISSUER_B, 0, 0x40); // slotDist 2 ≤ 5, smaller VRF
    assertTrue(order.preferCandidate(ours, lowerVrf), "smaller VRF output wins within the window");
    assertFalse(order.preferCandidate(lowerVrf, ours));
  }

  @Test
  void withinWindowHigherVrfDoesNotWin() {
    SelectView ours = view(100, 50, ISSUER_A, 0, 0x40); // ours already has the smaller VRF
    SelectView higherVrf = view(100, 52, ISSUER_B, 0, 0x80);
    assertFalse(order.preferCandidate(ours, higherVrf));
  }

  @Test
  void equalVrfIsNeverPreferred() {
    SelectView ours = view(100, 50, ISSUER_A, 0, 0x55);
    SelectView equalVrf = view(100, 51, ISSUER_B, 0, 0x55);
    assertFalse(order.preferCandidate(ours, equalVrf));
    assertFalse(order.preferCandidate(equalVrf, ours));
  }

  @Test
  void outsideWindowChainsAreIncomparable() {
    // Slot distance 6 > maxDist 5: the VRF is NOT consulted; same-length chains are equally
    // preferable, so neither side switches (first-seen wins) even though one VRF is smaller.
    SelectView ours = view(100, 50, ISSUER_A, 0, 0x80);
    SelectView farLowerVrf = view(100, 56, ISSUER_B, 0, 0x01); // smaller VRF but slotDist 6
    assertFalse(order.preferCandidate(ours, farLowerVrf), "beyond the window: no switch");
    assertFalse(order.preferCandidate(farLowerVrf, ours));
  }

  @Test
  void slotDistanceExactlyMaxDistIsStillWithinTheWindow() {
    SelectView ours = view(100, 50, ISSUER_A, 0, 0x80);
    SelectView lowerVrf = view(100, 55, ISSUER_B, 0, 0x40); // slotDist exactly 5 = maxDist
    assertTrue(order.preferCandidate(ours, lowerVrf));
  }

  // ---- The documented non-transitivity worked example (Common.hs, maxDist = 5) ----

  @Test
  void reproducesTheNonTransitivityWorkedExample() {
    // From upstream Common.hs:  a@(slot0,vrf3), b@(slot3,vrf2), c@(slot6,vrf1), all equal length.
    // prefer a→b and b→c hold (slotDist 3 ≤ 5, smaller VRF wins), but a→c does NOT (slotDist 6 >
    // 5).
    SelectView a = view(100, 0, ISSUER_A, 0, 3);
    SelectView b = view(100, 3, ISSUER_B, 0, 2);
    SelectView c = view(100, 6, filled(28, 0xC3), 0, 1);
    assertTrue(order.preferCandidate(a, b), "a→b: within window, b has smaller VRF");
    assertTrue(order.preferCandidate(b, c), "b→c: within window, c has smaller VRF");
    assertFalse(order.preferCandidate(a, c), "a→c: slotDist 6 > 5 ⇒ incomparable, no switch");
  }

  // ---- Unrestricted flavor (pre-Conway; not used by bean but the comparator supports it) ----

  @Test
  void unrestrictedFlavorComparesVrfRegardlessOfSlotDistance() {
    ChainOrder unrestricted = new ChainOrder(new VrfTiebreakerFlavor.Unrestricted());
    SelectView ours = view(100, 0, ISSUER_A, 0, 0x80);
    SelectView farLowerVrf = view(100, 1_000, ISSUER_B, 0, 0x01);
    assertTrue(
        unrestricted.preferCandidate(ours, farLowerVrf), "no slot-distance gate when unrestricted");
  }

  // ---- T108: the slot distance is unsigned-safe ----

  @Test
  void unsignedSlotsStraddlingTwoTo63AreNotWithinVrfWindow() {
    // 10 and 2^63 + 5 are adjacent as SIGNED longs but half the uint64 range apart as slots, so
    // under Restricted(5) they are incomparable — a signed distance would wrongly arm the tiebreak.
    SelectView low = view(100, 10L, ISSUER_A, 0, 0x10);
    SelectView high = view(100, 0x8000_0000_0000_0005L, ISSUER_B, 0, 0x00);
    assertFalse(
        order.withinVrfWindow(low, high),
        "unsigned slot distance 2^63 - 5 >> 5: out of the VRF window");
    assertFalse(order.withinVrfWindow(high, low), "the window check is symmetric in its arguments");
    assertTrue(
        order.withinVrfWindow(low, view(100, 14L, ISSUER_B, 0, 0x00)),
        "genuinely close slots stay inside the window");
  }
}
