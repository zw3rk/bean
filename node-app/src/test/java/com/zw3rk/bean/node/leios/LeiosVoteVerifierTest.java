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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link LeiosVoteVerifier} — confirming a committee vote against candidate pools by deriving their
 * voting keys from pool ids (the prototype scheme). Mirrors what the follower does to a live vote:
 * a vote cast by {@link LeiosVoteCaster#fromPoolId} for pool P must verify under candidate P and no
 * other.
 */
final class LeiosVoteVerifierTest {

  @BeforeEach
  void armPrototype() {
    // of()/fromPoolId refuse while no generation is armed; arm explicitly instead of leaking.
    LeiosPrototype.resetForTesting();
    LeiosPrototype.arm(LeiosPrototype.W42);
  }

  @AfterEach
  void disarmPrototype() {
    LeiosPrototype.resetForTesting();
  }

  private static byte[] poolId(int seed) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (seed * 13 + i + 1);
    }
    return b;
  }

  private static byte[] rbHash(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 7 + i);
    }
    return b;
  }

  @Test
  void matchesAVoteToTheCastingPool() {
    byte[] mine = poolId(1);
    byte[] other = poolId(2);
    LeiosVoteVerifier verifier = LeiosVoteVerifier.of(List.of(other, mine));
    assertEquals(2, verifier.candidateCount());

    // A vote cast as `mine` (key derived from mine's pool id) must resolve to `mine`.
    DemoLeiosNotify.Vote vote =
        LeiosVoteCaster.fromPoolId(mine, 5).castFor(rbHash(1)).orElseThrow();
    Optional<byte[]> who = verifier.whichPool(vote.rbHash(), vote.signature());
    assertTrue(who.isPresent(), "the vote must verify under some candidate");
    assertArrayEquals(mine, who.get(), "and resolve to the pool that cast it");
  }

  @Test
  void rejectsAVoteFromAnUnknownPool() {
    LeiosVoteVerifier verifier = LeiosVoteVerifier.of(List.of(poolId(1)));
    // A vote cast by a pool NOT among the candidates verifies under none.
    DemoLeiosNotify.Vote stranger =
        LeiosVoteCaster.fromPoolId(poolId(99), 0).castFor(rbHash(2)).orElseThrow();
    assertFalse(verifier.whichPool(stranger.rbHash(), stranger.signature()).isPresent());
  }

  @Test
  void rejectsATamperedVote() {
    byte[] mine = poolId(3);
    LeiosVoteVerifier verifier = LeiosVoteVerifier.of(List.of(mine));
    DemoLeiosNotify.Vote vote =
        LeiosVoteCaster.fromPoolId(mine, 1).castFor(rbHash(3)).orElseThrow();
    // Same signature, wrong announcing-RB hash ⇒ no match (the 34-byte preimage changes).
    assertFalse(verifier.whichPool(rbHash(4), vote.signature()).isPresent());
  }

  @Test
  void emptyVerifierMatchesNothing() {
    LeiosVoteVerifier verifier = LeiosVoteVerifier.of(List.of());
    assertTrue(verifier.isEmpty());
    DemoLeiosNotify.Vote vote =
        LeiosVoteCaster.fromPoolId(poolId(1), 0).castFor(rbHash(1)).orElseThrow();
    assertFalse(verifier.whichPool(vote.rbHash(), vote.signature()).isPresent());
  }
}
