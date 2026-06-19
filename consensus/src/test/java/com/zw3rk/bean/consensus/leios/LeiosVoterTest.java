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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.network.protocols.leios.LeiosVote;
import java.math.BigInteger;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link LeiosVoter}: a committee member casts a verifiable vote; a non-member does not.
 */
final class LeiosVoterTest {

  private static byte[] pid(int n) {
    return new byte[] {(byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n};
  }

  private static LeiosCommittee committee() {
    return LeiosCommittee.select(
        List.of(new PoolStake(pid(1), 100), new PoolStake(pid(2), 80), new PoolStake(pid(3), 60)),
        1,
        1);
  }

  @Test
  void committeeMemberCastsAVerifiablePersistentVote() {
    LeiosCommittee c = committee();
    byte[] poolId = pid(2);
    BigInteger sk = BlsVote.secretKeyFromSeed(poolId);
    byte[] ebHash = new byte[32];
    byte[] eid = new byte[8];

    Optional<LeiosVote> v = LeiosVoter.vote(c, poolId, sk, eid, ebHash);
    assertTrue(v.isPresent());
    LeiosVote.Persistent p = (LeiosVote.Persistent) v.get();
    assertEquals(c.voterId(poolId).orElseThrow(), p.persistentVoterId());
    // The vote's sigma_m verifies under this pool's key over (election_id, eb_hash).
    assertTrue(BlsVote.verifyPersistentVote(BlsVote.publicKey(sk), eid, ebHash, p.voteSignature()));
  }

  @Test
  void nonMemberDoesNotVote() {
    LeiosCommittee c = committee();
    byte[] outsider = pid(99);
    Optional<LeiosVote> v =
        LeiosVoter.vote(
            c, outsider, BlsVote.secretKeyFromSeed(outsider), new byte[8], new byte[32]);
    assertTrue(v.isEmpty());
  }
}
