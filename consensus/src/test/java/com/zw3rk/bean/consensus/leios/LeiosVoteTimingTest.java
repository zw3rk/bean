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
 * The vote window follows the governed keys 40 and 41 in milliseconds, as upstream does from
 * rc-2026w44 ({@code LeiosDemoTypes.hs leiosVoteTiming}, {@code LeiosVoting.hs newVoteTimers} and
 * the {@code now > deadline} TooLate test, ouroboros-consensus {@code 2416493b}).
 */
final class LeiosVoteTimingTest {

  /** key 40/41/42 = {@code a}/{@code v}/7000 ms at 1000 ms per slot, as production converts. */
  private static LeiosParams params(long announcementMs, long voteMs) {
    return LeiosParams.fromDijkstraGenesis(
        announcementMs, voteMs, 7000, 500, 3, 4, 308_000, 2_000_000, 90_112, 1000);
  }

  @Test
  void theUpstreamDefaultIsThreeAndFourSeconds() {
    assertEquals(new LeiosVoteTiming(3000, 4000), LeiosVoteTiming.DEFAULT);
  }

  /** (+) Live parameters: the same slot window bean voted by before, [announce+3, announce+7]. */
  @Test
  void theLiveParametersGiveTodaysSlotWindow() {
    LeiosParams p = params(1000, 4000);
    assertEquals(LeiosVoteTiming.DEFAULT, p.voteTiming());
    long a = 5000;
    assertEquals(a + 3, p.votingOpensAt(a));
    assertEquals(a + 7, p.voteDeadlineSlot(a));
    for (long now = a - 1; now <= a + 10; now++) {
      boolean expected = now >= a + 3 && now <= a + 7;
      assertEquals(expected, p.withinVoteWindow(a, now), "slot " + now);
    }
  }

  /** The instant boundaries: open AT onset+3 s, still in time AT onset+7 s, TooLate 1 ms later. */
  @Test
  void bothEndsAreInclusiveInstantsAndTooLateIsStrict() {
    LeiosVoteTiming t = params(1000, 4000).voteTiming();
    long onset = 1_792_281_600_000L;
    assertFalse(t.within(onset, onset + 2_999), "before the equivocation wait");
    assertTrue(t.within(onset, onset + 3_000), "the timer fires at voteAt");
    assertTrue(t.within(onset, onset + 7_000), "now == deadline is not too late");
    assertFalse(t.tooLate(onset, onset + 7_000));
    assertTrue(t.tooLate(onset, onset + 7_001), "now > deadline is TooLate");
    assertFalse(t.within(onset, onset + 7_001));
    // Within the deadline slot the instant rule closes the window at its onset: a vote at
    // onset+7.5 s is late, as it is upstream.
    assertFalse(t.within(onset, onset + 7_500));
  }

  /** (−) key 41 = 3800 ms: the deadline moves to onset+6.8 s, not rounded up to a whole slot. */
  @Test
  void aVotePeriodOf3800MsEndsInsideTheSixthSlot() {
    LeiosParams p = params(1000, 3800);
    assertEquals(4, p.lVote(), "the slot count rounds up");
    LeiosVoteTiming t = p.voteTiming();
    assertEquals(new LeiosVoteTiming(3000, 3800), t);
    long onset = 0;
    assertTrue(t.within(onset, 6_800));
    assertFalse(t.within(onset, 6_801));
    assertEquals(106, p.voteDeadlineSlot(100), "slot 106 begins before the deadline");
    assertTrue(p.withinVoteWindow(100, 106));
    assertFalse(p.withinVoteWindow(100, 107), "the rounded slot count would still allow 107");
  }

  /** (−) key 41 = 1100 ms (graduation F7/F8): the window is [3 s, 4.1 s]. */
  @Test
  void aVotePeriodOf1100MsLeavesTwoSlotOnsets() {
    LeiosParams p = params(1000, 1100);
    LeiosVoteTiming t = p.voteTiming();
    assertEquals(4_100, t.deadlineOffsetMs());
    assertTrue(t.within(0, 4_100));
    assertFalse(t.within(0, 4_101));
    assertEquals(103, p.votingOpensAt(100));
    assertEquals(104, p.voteDeadlineSlot(100));
    assertTrue(p.withinVoteWindow(100, 104));
    assertFalse(p.withinVoteWindow(100, 105));
  }

  /** (−) A raised key 40 delays the opening: never vote before 3 · L_hdr. */
  @Test
  void aRaisedAnnouncementPeriodDelaysTheOpening() {
    LeiosParams p = params(1500, 4000);
    LeiosVoteTiming t = p.voteTiming();
    assertEquals(4_500, t.voteOpensMs());
    assertFalse(t.within(0, 4_499), "the old 3 s opening would vote before the wait");
    assertTrue(t.within(0, 4_500));
    assertTrue(t.within(0, 8_500));
    assertFalse(t.within(0, 8_501));
    assertEquals(105, p.votingOpensAt(100), "the first slot onset at or after 4.5 s");
    assertEquals(108, p.voteDeadlineSlot(100));
    assertFalse(p.withinVoteWindow(100, 104));
    assertTrue(p.withinVoteWindow(100, 105));
  }

  /** On 2 s slots the slot projections round the right way for a 7 s deadline. */
  @Test
  void theSlotProjectionsFollowTheSlotLength() {
    LeiosParams p =
        LeiosParams.fromDijkstraGenesis(
            1000, 4000, 8000, 500, 3, 4, 308_000, 2_000_000, 90_112, 2000);
    assertEquals(102, p.votingOpensAt(100), "the first onset at or after 3 s is 4 s");
    assertEquals(103, p.voteDeadlineSlot(100), "6 s is the last onset not past 7 s");
  }

  /** Parameters stated in slots carry the same window in milliseconds. */
  @Test
  void slotStatedParametersKeepTheirSlotWindow() {
    LeiosParams p = new LeiosParams(2, 20, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);
    assertEquals(new LeiosVoteTiming(6_000, 20_000), p.voteTiming());
    assertEquals(106, p.votingOpensAt(100));
    assertEquals(126, p.voteDeadlineSlot(100));
  }

  @Test
  void aNegativeTimingIsRefused() {
    assertThrows(IllegalArgumentException.class, () -> new LeiosVoteTiming(-1, 4000));
    assertThrows(IllegalArgumentException.class, () -> new LeiosVoteTiming(3000, -1));
    assertThrows(
        IllegalArgumentException.class,
        () -> LeiosVoteTiming.DEFAULT.deadlineSlot(100, 0),
        "a zero slot length");
  }
}
