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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.function.ToLongFunction;
import org.junit.jupiter.api.Test;

/**
 * The vote-delegation graph + stake-weighted DRep voting power ({@link GovernanceStateTracker}).
 * Synthetic ground truth: each credential's stake is defined by construction, so the expected
 * voting power is hand-computable and asserted without any oracle.
 */
final class GovernanceStateTrackerTest {

  private final Credential drepA = Credential.keyHash(Fixtures.hash28(0xA0));
  private final Credential drepB = Credential.keyHash(Fixtures.hash28(0xB0));
  private final Credential s1 = Credential.keyHash(Fixtures.hash28(0x01));
  private final Credential s2 = Credential.keyHash(Fixtures.hash28(0x02));
  private final Credential s3 = Credential.keyHash(Fixtures.hash28(0x03));
  private final byte[] pool = Fixtures.hash28(0x0B);

  /** A known-stake source: each credential's active stake is fixed by construction. */
  private final ToLongFunction<Credential> stake =
      forMap(Map.of(s1, 10_000_000L, s2, 3_000_000L, s3, 7_000_000L));

  private static ToLongFunction<Credential> forMap(Map<Credential, Long> m) {
    return c -> m.getOrDefault(c, 0L);
  }

  private Cert voteDeleg(Credential staker, Credential drep) {
    return new Cert.DelegStaking(staker, new Cert.Delegatee.Vote(new Cert.DRep.Cred(drep)));
  }

  private Cert stakeVoteRegDeleg(Credential staker, Credential drep) {
    return new Cert.RegDeleg(
        staker, new Cert.Delegatee.StakeVote(pool, new Cert.DRep.Cred(drep)), 2_000_000L);
  }

  private static LedgerStateEventProjection.DRep cred(Credential credential) {
    return new LedgerStateEventProjection.CredentialDRep(
        new LedgerStateEventProjection.Credential(credential.isScript(), credential.hash()));
  }

  private static IngestBlock block(long slot, int hash, long blockNo, Cert... certs) {
    return new IngestBlock(
        Fixtures.point(slot, hash), blockNo, List.of(Fixtures.btxCerts(true, certs)));
  }

  // -------------------------------------------------------------------- positive

  @Test
  void tracksVoteDelegationsAndComputesVotingPower() {
    GovernanceStateTracker t = new GovernanceStateTracker();
    // s1 vote-delegates to A (vote_deleg), s3 registers+delegates to A (stake_vote_reg_deleg),
    // s2 vote-delegates to B.
    t.apply(
        block(
            100,
            0x11,
            1,
            voteDeleg(s1, drepA),
            stakeVoteRegDeleg(s3, drepA),
            voteDeleg(s2, drepB)));

    assertEquals(2, t.delegatorCount(cred(drepA)));
    assertEquals(1, t.delegatorCount(cred(drepB)));
    assertTrue(t.delegatorsOf(cred(drepA)).contains(s1));
    assertTrue(t.delegatorsOf(cred(drepA)).contains(s3));

    // A = s1 (10M) + s3 (7M) = 17M ; B = s2 (3M).
    assertEquals(17_000_000L, t.votingPowerOf(cred(drepA), stake));
    assertEquals(17_000_000L, t.votingPowerOfCredential(drepA, stake));
    assertEquals(3_000_000L, t.votingPowerOf(cred(drepB), stake));
    assertEquals(2, t.delegatedDrepCount());
  }

  @Test
  void reDelegationMovesStakeBetweenDReps() {
    GovernanceStateTracker t = new GovernanceStateTracker();
    t.apply(block(100, 0x11, 1, voteDeleg(s1, drepA)));
    assertEquals(10_000_000L, t.votingPowerOf(cred(drepA), stake));
    // s1 now re-delegates its vote to B.
    t.apply(block(200, 0x22, 2, voteDeleg(s1, drepB)));
    assertEquals(0L, t.votingPowerOf(cred(drepA), stake));
    assertEquals(0, t.delegatorCount(cred(drepA)));
    assertEquals(10_000_000L, t.votingPowerOf(cred(drepB), stake));
  }

  // -------------------------------------------------------------------- negative

  @Test
  void stakeOnlyDelegationHasNoVoteEdgeAndUnknownDRepIsZero() {
    GovernanceStateTracker t = new GovernanceStateTracker();
    // Pool-only delegation carries no vote target.
    t.apply(block(100, 0x11, 1, new Cert.DelegStaking(s1, new Cert.Delegatee.Stake(pool))));
    assertEquals(0, t.delegatorCount(cred(drepA)));
    assertEquals(0L, t.votingPowerOf(cred(drepA), stake)); // no delegators
    assertTrue(t.voteDelegationOf(s1).isEmpty());
    // A DRep nobody delegates to has zero voting power.
    assertEquals(0L, t.votingPowerOfCredential(drepB, stake));
  }

  @Test
  void deregistrationClearsVoteDelegation() {
    GovernanceStateTracker t = new GovernanceStateTracker();
    t.apply(block(100, 0x11, 1, voteDeleg(s1, drepA)));
    assertEquals(10_000_000L, t.votingPowerOf(cred(drepA), stake));
    // Deregistering the stake credential drops its vote delegation.
    t.apply(block(200, 0x22, 2, new Cert.UnRegStaking(s1, OptionalLong.of(2_000_000L))));
    assertEquals(0L, t.votingPowerOf(cred(drepA), stake));
    assertTrue(t.voteDelegationOf(s1).isEmpty());
  }

  @Test
  void invalidTransactionsAreNotFolded() {
    GovernanceStateTracker t = new GovernanceStateTracker();
    var invalid = Fixtures.btxCerts(false, voteDeleg(s1, drepA));
    t.apply(new IngestBlock(Fixtures.point(100, 0x11), 1, List.of(invalid)));
    assertEquals(0L, t.votingPowerOf(cred(drepA), stake)); // phase-2-failed tx applies no certs
  }

  // -------------------------------------------------------------------- rollback

  @Test
  void rollbackRestoresPriorDelegationGraph() {
    GovernanceStateTracker t = new GovernanceStateTracker();
    t.apply(block(100, 0x11, 1, voteDeleg(s1, drepA)));
    t.apply(block(200, 0x22, 2, voteDeleg(s1, drepB))); // re-delegate A -> B
    assertEquals(10_000_000L, t.votingPowerOf(cred(drepB), stake));

    // Roll back the re-delegation: s1 is back on A.
    t.rollbackTo(Fixtures.point(100, 0x11));
    assertEquals(10_000_000L, t.votingPowerOf(cred(drepA), stake));
    assertEquals(0L, t.votingPowerOf(cred(drepB), stake));

    // Roll all the way to origin: the graph is empty.
    t.rollbackToOrigin();
    assertEquals(0L, t.votingPowerOf(cred(drepA), stake));
    assertTrue(t.tip().isEmpty());
  }

  @Test
  void certificateOrderWithinABlockIsPreservedAndRollsBackAsOneUnit() {
    GovernanceStateTracker t = new GovernanceStateTracker();
    t.apply(block(100, 0x11, 1, voteDeleg(s1, drepA)));

    t.apply(
        block(
            200,
            0x22,
            2,
            voteDeleg(s1, drepB),
            new Cert.UnRegStaking(s1, OptionalLong.empty()),
            voteDeleg(s1, drepB)));
    assertEquals(10_000_000L, t.votingPowerOf(cred(drepB), stake));
    assertEquals(0L, t.votingPowerOf(cred(drepA), stake));

    t.rollbackTo(Fixtures.point(100, 0x11));
    assertEquals(10_000_000L, t.votingPowerOf(cred(drepA), stake));
    assertEquals(0L, t.votingPowerOf(cred(drepB), stake));
  }
}
