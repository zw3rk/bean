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
package com.zw3rk.bean.ledger.conway.api;

import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.alwaysAbstain;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.alwaysNoConfidence;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.bytes;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.credentialed;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.drepRegistration;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.poolVotes;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.proposals;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.rational;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.voteDelegation;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * P28: in the accounting projection a stake pool that did not vote counts by what its reward
 * account delegates its vote to, as on the chain. Always-abstain takes the pool's stake out of the
 * denominator; always-no-confidence is a Yes on a motion of no confidence and a No on anything
 * else; every other pool that did not vote is a No.
 *
 * <p>cardano-ledger {@code a8202cd7f3}, {@code eras/conway/impl/src/Cardano/Ledger/Conway/}: {@code
 * defaultStakePoolVote}, {@code Governance.hs:560-577}, looks the pool's registration up, then the
 * account of its reward address, then that account's DRep delegation; {@code spoAcceptedRatio},
 * {@code Rules/Ratify.hs:195-227}, applies it at {@code :217-221} to a pool without a vote, after
 * the two cases that do not read it: a hard-fork initiation ({@code :215}, always a No) and the
 * bootstrap phase ({@code :216}, always an abstention). {@code cardano-ledger-conway-1.22.1.0}, the
 * relays' revision, has the same text at {@code Governance.hs:558-575} and the same lines of {@code
 * Rules/Ratify.hs}.
 *
 * <p>The transactions are hand-built bodies ({@link ProjectionGovernanceChain}) at protocol version
 * 10; the ratio is the projection's own, read through {@code actionTally}.
 */
final class Regression_p28_silent_pool_votes_by_its_reward_account {

  private static final HexFormat HEX = HexFormat.of();

  private static final byte[] VOTING_POOL = bytes(28, 0x61);
  private static final byte[] ABSTAINING_POOL = bytes(28, 0x63);
  private static final byte[] NO_CONFIDENCE_POOL = bytes(28, 0x65);

  private static final Credential VOTING_STAKER = Credential.keyHash(bytes(28, 0x71));
  private static final Credential ABSTAINING_STAKER = Credential.keyHash(bytes(28, 0x73));
  private static final Credential NO_CONFIDENCE_STAKER = Credential.keyHash(bytes(28, 0x75));

  /** The reward accounts of the two silent pools: what they delegate their vote to decides. */
  private static final Credential ABSTAINING_ACCOUNT = Credential.keyHash(bytes(28, 0x81));

  private static final Credential NO_CONFIDENCE_ACCOUNT = Credential.keyHash(bytes(28, 0x82));
  private static final Credential DREP = Credential.keyHash(bytes(28, 0x72));

  private static final long VOTING_STAKE = 9L;
  private static final long ABSTAINING_STAKE = 5L;
  private static final long NO_CONFIDENCE_STAKE = 3L;
  private static final long EPOCH = 10L;

  /**
   * The failing half. One pool votes Yes; the other does not vote and its reward account delegates
   * to always-abstain, so its stake leaves the denominator and the ratio is 9/9. Before the fix the
   * silent pool was a No and the ratio was 9/14.
   */
  @Test
  void aSilentPoolWhoseRewardAccountAbstainsLeavesTheDenominator() {
    ProjectionGovernanceChain chain = ProjectionGovernanceChain.conwayFrom(EPOCH, 20L);
    chain.tx(
        EPOCH, Governance.TxGovernance.EMPTY, voteDelegation(ABSTAINING_ACCOUNT, alwaysAbstain()));
    GovActionId action = tabledWithTheVotingPoolsYes(chain, new GovAction.InfoAction());

    assertEquals(
        rational(1L, 1L),
        chain.spoRatio(action, ledger(VOTING_POOL, ABSTAINING_POOL)),
        "the abstaining pool's 5 are in neither side: 9 of 9");
  }

  /**
   * The other pseudo-DRep. A silent pool whose reward account delegates to always-no-confidence is
   * a Yes on a motion of no confidence and a No on any other action. With the abstaining pool
   * beside it: 12 of 12 on the motion, 9 of 12 on an info action. Before the fix both were 9/17.
   */
  @Test
  void aSilentPoolWhoseRewardAccountHasNoConfidenceVotesYesOnAMotionOfNoConfidenceOnly() {
    ProjectionGovernanceChain chain = ProjectionGovernanceChain.conwayFrom(EPOCH, 20L);
    chain.tx(
        EPOCH,
        Governance.TxGovernance.EMPTY,
        voteDelegation(ABSTAINING_ACCOUNT, alwaysAbstain()),
        voteDelegation(NO_CONFIDENCE_ACCOUNT, alwaysNoConfidence()));
    GovActionId motion =
        tabledWithTheVotingPoolsYes(chain, new GovAction.NoConfidence(Optional.empty()));
    GovActionId info = tabledWithTheVotingPoolsYes(chain, new GovAction.InfoAction());
    LedgerState ledger = ledger(VOTING_POOL, ABSTAINING_POOL, NO_CONFIDENCE_POOL);

    assertEquals(rational(1L, 1L), chain.spoRatio(motion, ledger), "9 + 3 of 17 - 5");
    assertEquals(rational(3L, 4L), chain.spoRatio(info, ledger), "9 of 17 - 5");
  }

  /**
   * The valid neighbour: every other silent pool is a No. Here the second pool's reward account
   * delegates to a credentialed DRep, the third pool's reward account delegates to nothing, and
   * then neither pool is registered at all: 9 of 17 each time.
   */
  @Test
  void aSilentPoolWithAnyOtherRewardAccountIsANo() {
    ProjectionGovernanceChain chain = ProjectionGovernanceChain.conwayFrom(EPOCH, 20L);
    chain.tx(
        EPOCH,
        Governance.TxGovernance.EMPTY,
        drepRegistration(DREP),
        voteDelegation(ABSTAINING_ACCOUNT, credentialed(DREP)));
    GovActionId action = tabledWithTheVotingPoolsYes(chain, new GovAction.InfoAction());

    assertEquals(
        rational(VOTING_STAKE, VOTING_STAKE + ABSTAINING_STAKE + NO_CONFIDENCE_STAKE),
        chain.spoRatio(action, ledger(VOTING_POOL, ABSTAINING_POOL, NO_CONFIDENCE_POOL)));
    assertEquals(
        rational(VOTING_STAKE, VOTING_STAKE + ABSTAINING_STAKE + NO_CONFIDENCE_STAKE),
        chain.spoRatio(action, unregistered(VOTING_POOL, ABSTAINING_POOL, NO_CONFIDENCE_POOL)),
        "a pool in the distribution without a registration is a No");
  }

  /**
   * The valid neighbour on the action: a hard-fork initiation never reads the default. A silent
   * pool is a No there whatever its reward account delegates to.
   */
  @Test
  void aSilentPoolIsANoOnAHardForkInitiationWhateverItsRewardAccount() {
    ProjectionGovernanceChain chain = ProjectionGovernanceChain.conwayFrom(EPOCH, 20L);
    chain.tx(
        EPOCH, Governance.TxGovernance.EMPTY, voteDelegation(ABSTAINING_ACCOUNT, alwaysAbstain()));
    GovActionId hardFork =
        tabledWithTheVotingPoolsYes(
            chain,
            new GovAction.HardForkInitiation(
                Optional.empty(), new Governance.ProtocolVersion(11L, 0L)));

    assertEquals(
        rational(VOTING_STAKE, VOTING_STAKE + ABSTAINING_STAKE),
        chain.spoRatio(hardFork, ledger(VOTING_POOL, ABSTAINING_POOL)));
  }

  // ---- the chain under test ------------------------------------------------------------------

  /** Table {@code proposed} in {@link #EPOCH} and have {@link #VOTING_POOL} vote Yes on it. */
  private static GovActionId tabledWithTheVotingPoolsYes(
      ProjectionGovernanceChain chain, GovAction proposed) {
    GovActionId action = new GovActionId(chain.tx(EPOCH, proposals(proposed, VOTING_STAKER)), 0);
    chain.tx(EPOCH, poolVotes(action, Map.of(VOTING_POOL, Vote.YES)));
    return action;
  }

  /** The stakers behind {@code pools}: one per pool, holding that pool's whole stake. */
  private static Map<Credential, byte[]> delegators(byte[]... pools) {
    Map<Credential, byte[]> poolOf = new LinkedHashMap<>();
    for (byte[] pool : pools) {
      poolOf.put(
          pool == VOTING_POOL
              ? VOTING_STAKER
              : pool == ABSTAINING_POOL ? ABSTAINING_STAKER : NO_CONFIDENCE_STAKER,
          pool);
    }
    return poolOf;
  }

  private static Map<Credential, Long> stakes() {
    Map<Credential, Long> stakes = new LinkedHashMap<>();
    stakes.put(VOTING_STAKER, VOTING_STAKE);
    stakes.put(ABSTAINING_STAKER, ABSTAINING_STAKE);
    stakes.put(NO_CONFIDENCE_STAKER, NO_CONFIDENCE_STAKE);
    return stakes;
  }

  /** A ledger at {@link #EPOCH} whose distribution holds {@code pools}, none of them registered. */
  private static LedgerState unregistered(byte[]... pools) {
    Map<Credential, byte[]> poolOf = delegators(pools);
    Map<Credential, Long> stakes = stakes();
    stakes.keySet().retainAll(poolOf.keySet());
    return ProjectionGovernanceChain.ledgerAt(EPOCH, stakes, poolOf);
  }

  /**
   * {@link #unregistered} with each pool's current registration: the voting pool's reward account
   * is its own staker, the others' are the two accounts of this test.
   */
  private static LedgerState ledger(byte[]... pools) {
    LedgerState ledger = unregistered(pools);
    Map<String, PoolParameters> registrations = new LinkedHashMap<>();
    registrations.put(HEX.formatHex(VOTING_POOL), registration(VOTING_STAKER));
    registrations.put(HEX.formatHex(ABSTAINING_POOL), registration(ABSTAINING_ACCOUNT));
    registrations.put(HEX.formatHex(NO_CONFIDENCE_POOL), registration(NO_CONFIDENCE_ACCOUNT));
    ledger.seedCurrentPoolParams(registrations);
    return ledger;
  }

  private static PoolParameters registration(Credential rewardAccount) {
    return new PoolParameters(0L, 0L, Ratio.of(0, 1), rewardAccount, List.of());
  }
}
