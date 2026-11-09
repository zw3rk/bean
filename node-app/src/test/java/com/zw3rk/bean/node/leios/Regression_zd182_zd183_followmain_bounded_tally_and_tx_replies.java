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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.crypto.Blake2b;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;

/**
 * ZD182: the follower's per-RB vote tally was an unbounded, remote-fed map. ZD183: a BlockTxs reply
 * with more tx bodies than the EB has references threw an uncaught IndexOutOfBoundsException that
 * killed the EB-fetch thread.
 */
final class Regression_zd182_zd183_followmain_bounded_tally_and_tx_replies {

  /** (-) a flood of distinct RB hashes cannot grow the tally past the cap. */
  @Test
  void theVoteTallyIsBounded() {
    ConcurrentHashMap<String, Integer> tally = new ConcurrentHashMap<>();
    for (int i = 0; i < LeiosFollowMain.MAX_VOTE_TALLY_KEYS + 500; i++) {
      LeiosFollowMain.tallyVote(tally, "rb" + i);
    }
    assertEquals(LeiosFollowMain.MAX_VOTE_TALLY_KEYS, tally.size());
  }

  /** (+) a tracked RB keeps counting after the cap is reached. */
  @Test
  void aTrackedKeyStillCountsAtTheCap() {
    ConcurrentHashMap<String, Integer> tally = new ConcurrentHashMap<>();
    LeiosFollowMain.tallyVote(tally, "first");
    for (int i = 0; i < LeiosFollowMain.MAX_VOTE_TALLY_KEYS + 10; i++) {
      LeiosFollowMain.tallyVote(tally, "rb" + i);
    }
    LeiosFollowMain.tallyVote(tally, "first");
    assertEquals(2, tally.get("first"));
  }

  private static byte[] ref(byte[] tx) {
    return Blake2b.hash256(tx);
  }

  /** (+) bodies that match their references are all counted. */
  @Test
  void matchingBodiesAreVerified() {
    byte[] a = {1, 2};
    byte[] b = {3, 4};
    assertEquals(2, LeiosFollowMain.countVerified(List.of(a, b), List.of(ref(a), ref(b))));
  }

  /** (-) surplus bodies beyond the references are unverified, not an exception. */
  @Test
  void surplusBodiesAreNotCountedAndDoNotThrow() {
    byte[] a = {1, 2};
    byte[] extra = {9, 9};
    assertEquals(1, LeiosFollowMain.countVerified(List.of(a, extra), List.of(ref(a))));
  }

  /** (-) a wrong body is not counted. */
  @Test
  void aMismatchedBodyIsNotCounted() {
    byte[] a = {1, 2};
    assertEquals(0, LeiosFollowMain.countVerified(List.of(new byte[] {5}), List.of(ref(a))));
  }
}
