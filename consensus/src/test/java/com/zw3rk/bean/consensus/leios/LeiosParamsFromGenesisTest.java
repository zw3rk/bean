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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * THE UNIT TRAP. bean holds the Leios round lengths as SLOT COUNTS; the {@code
 * prototype-2026w36} protocol parameters state them in MILLISECONDS ({@code Milliseconds32},
 * cardano-ledger {@code 1587f21a7d1306dc590c2749a5c66232ef66aad0}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:345-347}). Reading a millisecond figure
 * as a slot count would open the vote window thousands of slots late and never certify anything, so
 * the conversion is explicit, uses the network's own {@code slotLength}, and is pinned here.
 *
 * <p>The certification gap is converted from the TOTAL, not from the already-converted parts:
 * upstream is
 *
 * <pre>{@code
 * minCertificationGap slotLength pp = SlotNo . fromIntegral $ (totalMs + slotMs - 1) `div` slotMs
 *   where totalMs = 3 * ms (pp ^. ppLeiosAnnouncementPeriodLengthL)
 *                 +     ms (pp ^. ppLeiosVotePeriodLengthL)
 *                 +     ms (pp ^. ppLeiosDiffusionPeriodLengthL)
 * }</pre>
 *
 * (ouroboros-consensus {@code 5ed44e5f25b3abb42425d0a6e44947d9fb6f6295}, {@code
 * ouroboros-consensus/src/ouroboros-consensus/LeiosDemoTypes.hs:2145-2159}) — one ceiling over the
 * sum, which is NOT the sum of the ceilings whenever a period is not a whole number of slots.
 */
final class LeiosParamsFromGenesisTest {

  /** The musashi slot length: one second. */
  private static final long ONE_SECOND_MS = 1000;

  @Test
  void convertsMillisecondPeriodsToSlotCounts() {
    LeiosParams p =
        LeiosParams.fromDijkstraGenesis(
            /* announcementPeriodMs= */ 1000,
            /* votePeriodMs= */ 4000,
            /* diffusionPeriodMs= */ 40_000,
            /* committeeSize= */ 500,
            /* quorumNum= */ 3,
            /* quorumDen= */ 4,
            /* maxEndorserBlockReferencesSize= */ 65_536,
            /* maxEndorserBlockTxsSize= */ 12_000_000,
            /* sizeRb= */ 90_112,
            ONE_SECOND_MS);
    assertEquals(1, p.lHdr());
    assertEquals(4, p.lVote());
    assertEquals(40, p.lDiff());
    assertEquals(500, p.committeeSize());
    assertEquals(3, p.tauNum());
    assertEquals(4, p.tauDen());
    assertEquals(65_536, p.sizeEb());
    assertEquals(12_000_000, p.sizeEbTx());
    assertEquals(90_112, p.sizeRb());
  }

  /** A partially elapsed slot has not elapsed: every period rounds UP. */
  @Test
  void roundsEachPeriodUpToAWholeSlot() {
    LeiosParams p =
        LeiosParams.fromDijkstraGenesis(
            1, 1001, 2000, 100, 3, 4, 1024, 2048, 90_112, ONE_SECOND_MS);
    assertEquals(1, p.lHdr(), "1 ms is still one whole slot of waiting");
    assertEquals(2, p.lVote(), "1001 ms spans two slots");
    assertEquals(2, p.lDiff());
  }

  /**
   * The gap is one ceiling over the total. With a 1 ms announcement period, three of them plus a
   * 1 ms vote and a 1 ms diffusion period is 5 ms — ONE slot — where the sum of the per-period
   * ceilings would be five.
   */
  @Test
  void derivesTheCertificationGapFromTheTotalNotFromTheRoundedParts() {
    LeiosParams p = LeiosParams.fromDijkstraGenesis(1, 1, 1, 100, 3, 4, 1024, 2048, 90_112,
        ONE_SECOND_MS);
    assertEquals(1, p.minCertificationGap(), "ceil((3*1 + 1 + 1)/1000) = 1");
    assertEquals(
        5,
        p.reservationTtl(),
        "the SLOT-COUNT reservation TTL still sums the rounded parts — it is a different quantity");

    LeiosParams musashi =
        LeiosParams.fromDijkstraGenesis(
            1000, 4000, 40_000, 500, 3, 4, 65_536, 12_000_000, 90_112, ONE_SECOND_MS);
    assertEquals(47, musashi.minCertificationGap(), "ceil((3*1000 + 4000 + 40000)/1000)");
  }

  @Test
  void halfSecondSlotsDoubleTheSlotCounts() {
    LeiosParams p =
        LeiosParams.fromDijkstraGenesis(
            1000, 4000, 40_000, 500, 3, 4, 65_536, 12_000_000, 90_112, /* slotLengthMs= */ 500);
    assertEquals(2, p.lHdr());
    assertEquals(8, p.lVote());
    assertEquals(80, p.lDiff());
    assertEquals(94, p.minCertificationGap());
  }

  @Test
  void refusesAZeroSlotLengthRatherThanInventingAnAnswer() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                LeiosParams.fromDijkstraGenesis(
                    1000, 4000, 40_000, 500, 3, 4, 65_536, 12_000_000, 90_112, 0));
    assertTrue(e.getMessage().contains("slot length"), e.getMessage());
  }

  /**
   * A committee size of zero yields the empty committee upstream ({@code selectLeiosCommittee _ _ 0
   * _ = emptyLeiosCommittee}, cardano-ledger {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/State/LeiosCommittee.hs}); it is a legal governed
   * value (the upstream test genesis ships it), so it must not be rejected as "not positive".
   */
  @Test
  void aZeroCommitteeSizeIsLegal() {
    LeiosParams p =
        LeiosParams.fromDijkstraGenesis(1000, 4000, 40_000, 0, 3, 4, 65_536, 12_000_000, 90_112,
            ONE_SECOND_MS);
    assertEquals(0, p.committeeSize());
  }

  /** The deployed generation's hardcoded parameters keep their behaviour, gap 10 included. */
  @Test
  void theW35ConvenienceConstructorKeepsTodaysValues() {
    LeiosParams p = new LeiosParams(1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4);
    assertEquals(0, p.committeeSize(), "w35 selects by stake coverage, not by a governed size");
    assertEquals(
        LeiosParams.MIN_CERTIFICATION_GAP,
        p.minCertificationGap(),
        "the prototype-2026w35 upstream constant");
    assertEquals(10, p.minCertificationGap());
  }
}
