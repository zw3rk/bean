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
package com.zw3rk.bean.network.protocols.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * T91 (S7-R6-C1) — {@link LeiosProducerStore#publishVote} bounds the vote queue with drop-oldest,
 * mirroring the {@code offerQueue} bound: a stalled LeiosVotes server must not pin an unbounded
 * tail of superseded votes in heap. (Votes are not deduped, so every publication appends.)
 */
final class Regression_CON2_3_producer_store_votes_bounded {

  /** Mirrors {@code LeiosProducerStore.MAX_RETAINED_EBS}. */
  private static final int BOUND = 8_192;

  private static LeiosVote vote(int seed) {
    return new LeiosVote.Persistent(filled(8, seed), seed, filled(32, seed), filled(48, seed));
  }

  @Test
  void votesEvictOldestBeyondTheCap() {
    LeiosProducerStore store = new LeiosProducerStore();
    int total = BOUND + 16;
    for (int i = 0; i < total; i++) {
      store.publishVote(vote(i));
    }

    List<LeiosVote> polled = store.pollVotes(total);
    assertEquals(BOUND, polled.size(), "only the cap-many newest votes are retained");
    LeiosVote.Persistent first =
        assertInstanceOf(LeiosVote.Persistent.class, polled.get(0), "persistent test votes");
    assertEquals(total - BOUND, first.persistentVoterId(), "the oldest retained vote is in order");
  }

  private static byte[] filled(int n, int seed) {
    byte[] b = new byte[n];
    Arrays.fill(b, (byte) seed);
    return b;
  }
}
