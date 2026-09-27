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
package com.zw3rk.bean.consensus.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Tests for {@link LeiosParams}: the timing arithmetic, the mempool floor, and input validation.
 */
final class LeiosParamsTest {

  // lHdr=2, lVote=5, lDiff=4, sizes, σ_c=0.6, τ=0.75.
  private static LeiosParams params() {
    return new LeiosParams(2, 5, 4, 90_112, 10_485_760, 10_485_760, 60, 100, 3, 4);
  }

  @Test
  void timingWindowsFollowTheSpecFormulae() {
    LeiosParams p = params();
    assertEquals(6, p.equivocationWindow()); // 3·lHdr
    assertEquals(15, p.reservationTtl()); // 3·lHdr + lVote + lDiff = 6+5+4
    assertEquals(106, p.votingOpensAt(100)); // announce + 6
    assertEquals(115, p.reservationExpirySlot(100)); // announce + 15
  }

  @Test
  void votingOpenAndReservationBoundaries() {
    LeiosParams p = params();
    assertFalse(p.votingOpen(100, 105)); // before announce+6
    assertTrue(p.votingOpen(100, 106)); // exactly at the window
    assertTrue(p.withinReservation(100, 115)); // exactly at the reservation expiry
    assertFalse(p.withinReservation(100, 116)); // past it
  }

  @Test
  void mempoolFloorIsTwiceRbPlusEbTx() {
    LeiosParams p = params();
    assertEquals(2L * (90_112 + 10_485_760), p.minMempoolBytes());
  }

  @Test
  void rejectsNonPositivePeriodsAndBadFractions() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosParams(0, 5, 4, 1, 1, 1, 60, 100, 3, 4)); // lHdr=0
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosParams(2, 5, 4, 1, 1, 1, 101, 100, 3, 4)); // σ_c > 1
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosParams(2, 5, 4, 1, 1, 1, 60, 100, 0, 4)); // τ = 0
  }

  @Test
  void respinVoteWindowIsAnnouncePlus3ToPlus7Inclusive() {
    // The live testnet respin parameters (lode/research/leios/respin-wire-2026-07.md): L_hdr=1 ⇒
    // voting opens at announce+3 (lHdrWaitSlots=3), L_vote=4 ⇒ the deadline is announce+7 —
    // upstream LeiosVoting.hs: deadlineSlot = aw + lHdrWaitSlots + lVoteWindowSlots, TooLate when
    // currentSlot > deadlineSlot (i.e. +7 is still IN the window).
    LeiosParams p = new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);
    long announce = 1000;
    org.junit.jupiter.api.Assertions.assertEquals(1003, p.votingOpensAt(announce));
    org.junit.jupiter.api.Assertions.assertEquals(1007, p.voteDeadlineSlot(announce));
    org.junit.jupiter.api.Assertions.assertFalse(
        p.withinVoteWindow(announce, 1002), "announce+2 is before the window");
    org.junit.jupiter.api.Assertions.assertTrue(
        p.withinVoteWindow(announce, 1003), "announce+3 opens the window");
    org.junit.jupiter.api.Assertions.assertTrue(
        p.withinVoteWindow(announce, 1007), "announce+7 (the deadline) is still in the window");
    org.junit.jupiter.api.Assertions.assertFalse(
        p.withinVoteWindow(announce, 1008), "announce+8 is TooLate");
  }

  @Test
  void minCertificationGapIsTheUpstreamConstantTen() {
    org.junit.jupiter.api.Assertions.assertEquals(10, LeiosParams.MIN_CERTIFICATION_GAP);
  }
}
