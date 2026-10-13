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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.DelegationCerts.TxDelegations;
import com.zw3rk.bean.ledger.conway.DelegationCerts.VoteDelegation;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.SpoStake;
import com.zw3rk.bean.ledger.conway.LiveRatifyInputs;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.VoteTally;
import com.zw3rk.bean.ledger.conway.VoteTally.DefaultVote;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The stake and the default votes a DRep pulser is tallied with (remediation batch b003: P27, E11,
 * T17). Upstream is cardano-ledger {@code a8202cd7f3} under {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway}:
 *
 * <ul>
 *   <li><b>T17</b>: a DRep's stake is, per account delegated to it, the instant stake, the reward
 *       balance and the account's proposal deposits ({@code Governance/DRepPulser.hs:216}, {@code
 *       :228-232});
 *   <li><b>E11</b>: a pool's voting stake is its stake in the mark plus the proposal deposits of
 *       the accounts delegated to it, and the total grows by the same coin, when the pool is in the
 *       distribution ({@code Governance/DRepPulser.hs:220-227});
 *   <li><b>P27</b>: a pool that did not vote counts by the DRep delegation of its reward account:
 *       always-abstain leaves the denominator, always-no-confidence is a Yes on a NoConfidence
 *       motion, anything else is No ({@code Governance.hs:560-577}, applied at {@code
 *       Rules/Ratify.hs:215-221}).
 * </ul>
 */
final class Regression_b003_pulser_inputs_follow_upstream {

  private static final Credential DREP = key(0xD0);
  private static final Credential STAKER = key(0x51);
  private static final Credential PROPOSER = key(0x11);
  private static final Credential POOL_X = key(0xE1);
  private static final Credential POOL_Y = key(0xE2);
  private static final Credential REWARD_X = key(0xF1);
  private static final Credential REWARD_Y = key(0xF2);
  private static final long DEPOSIT = 100_000_000_000L;

  private static Credential key(int b) {
    byte[] hash = new byte[28];
    Arrays.fill(hash, (byte) b);
    return Credential.keyHash(hash);
  }

  /** {@code DREP} is registered; {@code delegations} are staker to DRep. */
  private static VoteDelegationState delegations(Map<Credential, DRep> delegations) {
    List<VoteDelegation> votes =
        delegations.entrySet().stream()
            .map(e -> new VoteDelegation(e.getKey(), e.getValue()))
            .toList();
    return VoteDelegationState.EMPTY.applyAll(
        List.of(new TxDelegations(votes, List.of(DREP), List.of())), 10);
  }

  private static LiveRatifyInputs.PulserLedger ledger(
      Map<Credential, Long> deposits,
      Map<Credential, Credential> poolOf,
      Map<Credential, Credential> rewardAccountOf) {
    return new LiveRatifyInputs.PulserLedger() {
      @Override
      public Map<Credential, Long> proposalDeposits() {
        return deposits;
      }

      @Override
      public Optional<Credential> stakePoolOf(Credential account) {
        return Optional.ofNullable(poolOf.get(account));
      }

      @Override
      public Optional<Credential> rewardAccountOf(Credential pool) {
        return Optional.ofNullable(rewardAccountOf.get(pool));
      }
    };
  }

  private static Inputs assemble(
      VoteDelegationState delegation,
      Map<Credential, Long> stake,
      Map<Credential, Long> pools,
      LiveRatifyInputs.PulserLedger ledger) {
    return LiveRatifyInputs.assemble(
        delegation,
        c -> stake.getOrDefault(c, 0L),
        pools,
        ledger,
        c -> false,
        new CommitteeState(List.of(), Ratio.ZERO, false, false),
        id -> 0L,
        0L);
  }

  private static Map<Credential, Long> pools(long x, long y) {
    Map<Credential, Long> pools = new LinkedHashMap<>();
    pools.put(POOL_X, x);
    pools.put(POOL_Y, y);
    return pools;
  }

  private static long stakeOf(Inputs in, Credential pool) {
    return in.spoStakes().stream()
        .filter(s -> s.poolId().equals(pool))
        .mapToLong(SpoStake::stake)
        .findFirst()
        .orElseThrow();
  }

  private static DefaultVote defaultVoteOf(Inputs in, Credential pool) {
    return in.spoStakes().stream()
        .filter(s -> s.poolId().equals(pool))
        .map(SpoStake::defaultVote)
        .findFirst()
        .orElseThrow();
  }

  // ---- T17: the DRep stake ---------------------------------------------------------------------

  @Test
  void aProposersDepositVotesWithItsDRep() {
    VoteDelegationState delegation =
        delegations(
            Map.of(STAKER, new DRep.Credentialed(DREP), PROPOSER, new DRep.Credentialed(DREP)));
    DRepStakeDistribution distr =
        DRepStakeDistribution.from(
            delegation,
            c -> c.equals(STAKER) ? 60L : 0L, // the proposer holds nothing but its deposit
            Map.of(PROPOSER, DEPOSIT));
    assertEquals(
        60L + DEPOSIT,
        distr.stakeOf(new DRep.Credentialed(DREP)),
        "stake + rewards + proposal deposits (DRepPulser.hs:216, :231)");
  }

  @Test
  void aDepositAlsoBacksThePseudoDReps() {
    VoteDelegationState delegation = delegations(Map.of(PROPOSER, new DRep.Abstain()));
    assertEquals(
        DEPOSIT,
        DRepStakeDistribution.from(delegation, c -> 0L, Map.of(PROPOSER, DEPOSIT))
            .stakeOf(new DRep.Abstain()));
  }

  /** The valid neighbours: no deposit, and a deposit of an account with no DRep, change nothing. */
  @Test
  void withoutADepositOrWithoutADRepTheStakeIsUnchanged() {
    VoteDelegationState delegation = delegations(Map.of(STAKER, new DRep.Credentialed(DREP)));
    assertEquals(
        DRepStakeDistribution.from(delegation, c -> 60L).perDRep(),
        DRepStakeDistribution.from(delegation, c -> 60L, Map.of()).perDRep());
    assertEquals(
        60L,
        DRepStakeDistribution.from(delegation, c -> 60L, Map.of(PROPOSER, DEPOSIT))
            .stakeOf(new DRep.Credentialed(DREP)),
        "the proposer delegates its vote to nobody: its deposit backs no DRep");
  }

  // ---- E11: the pool stake ---------------------------------------------------------------------

  /**
   * Pool X holds 30 and votes Yes, pool Y holds 70 and votes No. The proposer delegates to X, so
   * its deposit D is X's stake too: the ratio is (30 + D) / (100 + D), not 30 / 100.
   */
  @Test
  void aProposersDepositIsStakeOfItsPoolAndOfTheTotal() {
    Inputs in =
        assemble(
            VoteDelegationState.EMPTY,
            Map.of(),
            pools(30L, 70L),
            ledger(Map.of(PROPOSER, DEPOSIT), Map.of(PROPOSER, POOL_X), Map.of()));
    assertEquals(30L + DEPOSIT, stakeOf(in, POOL_X), "DRepPulser.hs:226");
    assertEquals(70L, stakeOf(in, POOL_Y));
    assertEquals(100L + DEPOSIT, in.totalActiveStake(), "DRepPulser.hs:227");

    Ratio ratio =
        VoteTally.spoAcceptedRatio(
            List.of(
                new VoteTally.PoolVote(stakeOf(in, POOL_X), Vote.YES, DefaultVote.NO),
                new VoteTally.PoolVote(stakeOf(in, POOL_Y), Vote.NO, DefaultVote.NO)),
            in.totalActiveStake(),
            false,
            false,
            false);
    assertEquals(Ratio.of(30L + DEPOSIT, 100L + DEPOSIT), ratio);
  }

  /**
   * The valid neighbours: an account with no pool, and an account whose pool is not in the
   * distribution, leave every stake and the total as they were.
   */
  @Test
  void aDepositOfAnAccountWithoutAPoolInTheDistributionChangesNothing() {
    Inputs undelegated =
        assemble(
            VoteDelegationState.EMPTY,
            Map.of(),
            pools(30L, 70L),
            ledger(Map.of(PROPOSER, DEPOSIT), Map.of(), Map.of()));
    assertEquals(30L, stakeOf(undelegated, POOL_X));
    assertEquals(100L, undelegated.totalActiveStake());

    Inputs elsewhere =
        assemble(
            VoteDelegationState.EMPTY,
            Map.of(),
            pools(30L, 70L),
            ledger(Map.of(PROPOSER, DEPOSIT), Map.of(PROPOSER, key(0x99)), Map.of()));
    assertEquals(2, elsewhere.spoStakes().size(), "a pool outside the distribution is not added");
    assertEquals(100L, elsewhere.totalActiveStake(), "DRepPulser.hs:223: the lookup fails");
  }

  // ---- P27: the default vote -------------------------------------------------------------------

  @Test
  void aPoolsDefaultVoteIsItsRewardAccountsDRepDelegation() {
    VoteDelegationState delegation =
        delegations(Map.of(REWARD_X, new DRep.Abstain(), REWARD_Y, new DRep.NoConfidence()));
    Inputs in =
        assemble(
            delegation,
            Map.of(),
            pools(30L, 70L),
            ledger(Map.of(), Map.of(), Map.of(POOL_X, REWARD_X, POOL_Y, REWARD_Y)));
    assertEquals(DefaultVote.ABSTAIN, defaultVoteOf(in, POOL_X), "Governance.hs:575");
    assertEquals(DefaultVote.NO_CONFIDENCE, defaultVoteOf(in, POOL_Y), "Governance.hs:576");
  }

  /** The valid neighbours: every other reward account is No (Governance.hs:577). */
  @Test
  void everyOtherRewardAccountIsNo() {
    VoteDelegationState delegation = delegations(Map.of(REWARD_X, new DRep.Credentialed(DREP)));
    Inputs in =
        assemble(
            delegation,
            Map.of(),
            pools(30L, 70L),
            ledger(Map.of(), Map.of(), Map.of(POOL_X, REWARD_X, POOL_Y, REWARD_Y)));
    assertEquals(DefaultVote.NO, defaultVoteOf(in, POOL_X), "delegated to a credentialed DRep");
    assertEquals(DefaultVote.NO, defaultVoteOf(in, POOL_Y), "no DRep delegation");

    Inputs unregistered =
        assemble(
            delegations(Map.of(REWARD_X, new DRep.Abstain())),
            Map.of(),
            pools(30L, 70L),
            ledger(Map.of(), Map.of(), Map.of()));
    assertEquals(
        DefaultVote.NO,
        defaultVoteOf(unregistered, POOL_X),
        "a pool with no current registration: Map.lookup poolId stakePools is Nothing");
  }
}
