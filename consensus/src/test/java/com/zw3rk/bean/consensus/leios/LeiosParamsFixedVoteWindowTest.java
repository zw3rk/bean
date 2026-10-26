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
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The fixed vote window mirrors upstream's {@code lHdrWait = 3 s} + {@code lVoteWindow = 4 s}
 * ({@code LeiosVoting.hs}, ouroboros-consensus {@code 7ff142d5}), which ignore the governed keys 40
 * and 41. On the live parameters (key 40 = 1000 ms, key 41 = 4000 ms, 1 s slots) it equals the
 * window the parameters imply.
 */
final class LeiosParamsFixedVoteWindowTest {

  private static LeiosParams live() {
    // key 40/41/42 = 1000/4000/7000 ms at 1000 ms per slot, through the production conversion.
    return LeiosParams.fromDijkstraGenesis(
        1000, 4000, 7000, 500, 3, 4, 308_000, 2_000_000, 90_112, 1000);
  }

  @Test
  void onTheLiveParametersTheFixedAndGovernedWindowsAreEqual() {
    LeiosParams p = live();
    long a = 5000;
    assertEquals(p.votingOpensAt(a), p.fixedVotingOpensAt(a));
    assertEquals(a + 3, p.fixedVotingOpensAt(a));
    assertEquals(p.voteDeadlineSlot(a), p.fixedVoteDeadlineSlot(a));
    assertEquals(a + 7, p.fixedVoteDeadlineSlot(a));
    for (long now = a; now <= a + 10; now++) {
      assertEquals(p.withinVoteWindow(a, now), p.withinFixedVoteWindow(a, now), "slot " + now);
    }
    assertFalse(p.voteWindowParamDiffers());
  }

  @Test
  void theDeadlineSlotIsInsideAndTheNextIsTooLate() {
    LeiosParams p = live();
    assertFalse(p.withinFixedVoteWindow(100, 102));
    assertTrue(p.withinFixedVoteWindow(100, 103));
    assertTrue(p.withinFixedVoteWindow(100, 107), "bean includes the deadline slot (E1)");
    assertFalse(p.withinFixedVoteWindow(100, 108), "announce+8 is TooLate");
  }

  @Test
  void movingKeys40And41DoesNotMoveTheFixedWindow() {
    // F6/F7 lower L_vote (key 41); a governed L_hdr change would move key 40.
    LeiosParams f7 =
        LeiosParams.fromDijkstraGenesis(
            1000, 1100, 4100, 500, 3, 4, 308_000, 2_000_000, 90_112, 1000);
    assertEquals(2, f7.lVote());
    assertEquals(103, f7.fixedVotingOpensAt(100));
    assertEquals(107, f7.fixedVoteDeadlineSlot(100));
    assertTrue(f7.voteWindowParamDiffers());
    assertEquals(105, f7.voteDeadlineSlot(100), "the governed window is not the one voted by");

    LeiosParams hdr2 =
        LeiosParams.fromDijkstraGenesis(
            2000, 4000, 7000, 500, 3, 4, 308_000, 2_000_000, 90_112, 1000);
    assertEquals(103, hdr2.fixedVotingOpensAt(100));
    assertEquals(106, hdr2.votingOpensAt(100));
    assertTrue(hdr2.voteWindowParamDiffers());
  }

  @Test
  void theFixedWindowFollowsTheSlotLengthNotTheParameters() {
    // 2 s slots: upstream's 3 s and 4 s are 2 and 2 slots, rounded up.
    LeiosParams p =
        LeiosParams.fromDijkstraGenesis(
            2000, 4000, 8000, 500, 3, 4, 308_000, 2_000_000, 90_112, 2000);
    assertEquals(2, p.fixedVoteWaitSlots());
    assertEquals(2, p.fixedVoteWindowSlots());
    assertEquals(104, p.fixedVoteDeadlineSlot(100));
  }
}
