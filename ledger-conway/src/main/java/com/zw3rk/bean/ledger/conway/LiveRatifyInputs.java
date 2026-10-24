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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.SpoStake;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

/**
 * Assemble the per-epoch RATIFY {@link Inputs} from <b>live</b> chain state — the recurring
 * counterpart to {@link SnapshotGovStateLoader#buildInputs}, which can only serve the first {@code
 * E → E+1} boundary because the snapshot's pulser distributions are frozen at the snapshot epoch
 * (HE-B1, {@code lode/plan/conway-governance-pparam-enactment.md}). Recomputing the inputs each
 * boundary from the followed chain is what makes governance pparam enactment recurring.
 *
 * <p><b>What is live (verified):</b>
 *
 * <ul>
 *   <li>the <b>DRep stake distribution</b> — {@link DRepStakeDistribution#from} over the live
 *       {@link VoteDelegationState} (the staker→DRep map {@code GovernanceTracker} maintains)
 *       weighted by each staker's live active stake ({@code utxoStakeOf + rewardBalanceOf});
 *       unregistered-DRep stake is dropped, the abstain/no-confidence pseudo-DReps kept — the
 *       upstream {@code computeDRepDistr} rules;
 *   <li>the <b>SPO stake</b> — the per-pool active stake of the mark; total active stake is its
 *       sum. With a {@link PulserLedger} each pool also gets the proposal deposits of the accounts
 *       delegated to it and its default vote from its reward account ({@link
 *       #assemble(VoteDelegationState, ToLongFunction, Map, PulserLedger, Predicate,
 *       CommitteeState, ToLongFunction, long)}), as upstream's DRep pulser computes them. The
 *       overloads without one count neither.
 * </ul>
 *
 * <p><b>What is best-effort (the documented gaps the oracle soak surfaces, HE-B1 remainder):</b>
 * the DRep-expiry predicate, the committee state (its cross-boundary evolution), and the per-action
 * expiry are passed in by the caller. Until those are tracked live they are snapshot-seeded, so a
 * candidate enactment that hinges on them can diverge from the node — which is exactly what the
 * recurring-RATIFY <em>monitor</em> compares against a live cardano-node before the apply/carve-out
 * flip is allowed. This keeps the mechanism honest: live where verified, explicitly best-effort
 * otherwise, and never applied until the cross-check is clean.
 *
 * <p>Pure and unit-testable; the recurring trigger + the candidate-vs-oracle comparison live in the
 * node-app monitor that calls this.
 */
public final class LiveRatifyInputs {

  private LiveRatifyInputs() {}

  /**
   * What the DRep pulser reads from the ledger beside the stake (cardano-ledger {@code a8202cd7f3}
   * {@code Conway/Governance.hs:497-514}), as of the boundary the pulser is frozen at: after that
   * boundary's reward payout, pool reaping and deposit returns, before the first block of the new
   * epoch.
   */
  public interface PulserLedger {

    /**
     * {@code dpProposalDeposits}: the deposits of the proposals still tabled, summed per return
     * credential ({@code Conway/Governance/Proposals.hs:566-577}).
     */
    Map<Credential, Long> proposalDeposits();

    /** The pool {@code account} delegates its stake to ({@code dpAccounts}), if any. */
    java.util.Optional<Credential> stakePoolOf(Credential account);

    /** The reward account of {@code pool}'s current registration ({@code dpStakePools}), if any. */
    java.util.Optional<Credential> rewardAccountOf(Credential pool);

    /** No deposits, no stake delegation, no pool registration. */
    PulserLedger NONE =
        new PulserLedger() {
          @Override
          public Map<Credential, Long> proposalDeposits() {
            return Map.of();
          }

          @Override
          public java.util.Optional<Credential> stakePoolOf(Credential account) {
            return java.util.Optional.empty();
          }

          @Override
          public java.util.Optional<Credential> rewardAccountOf(Credential pool) {
            return java.util.Optional.empty();
          }
        };
  }

  /**
   * The default vote of a pool that did not vote, from what its reward account delegates its vote
   * to: upstream {@code defaultStakePoolVote} (cardano-ledger {@code a8202cd7f3} {@code
   * Conway/Governance.hs:560-577}; the relays' {@code cardano-ledger-conway-1.22.1.0} has it at
   * {@code :558-575}). Always-abstain is {@code ABSTAIN}, always-no-confidence is {@code
   * NO_CONFIDENCE}; a credentialed DRep, no delegation, an unregistered reward account and an
   * unregistered pool are all {@code NO}. {@code Conway/Rules/Ratify.hs:215-221} applies it: not on
   * a HardForkInitiation and not in protocol version 9 ({@link VoteTally#spoAcceptedRatio}).
   *
   * @param rewardAccountDelegation the DRep delegation of the pool's reward account, if the pool is
   *     registered and that account has one
   */
  public static VoteTally.DefaultVote defaultVote(
      java.util.Optional<DelegationCerts.DRep> rewardAccountDelegation) {
    return switch (rewardAccountDelegation.orElse(null)) {
      case DelegationCerts.DRep.Abstain a -> VoteTally.DefaultVote.ABSTAIN;
      case DelegationCerts.DRep.NoConfidence n -> VoteTally.DefaultVote.NO_CONFIDENCE;
      case DelegationCerts.DRep.Credentialed c -> VoteTally.DefaultVote.NO;
      case null -> VoteTally.DefaultVote.NO;
    };
  }

  /**
   * The RATIFY {@link Inputs} of one DRep pulser, as upstream computes them:
   *
   * <ul>
   *   <li>a <b>pool that did not vote</b> counts by its reward account's DRep delegation ({@link
   *       #defaultVote}), read from {@code ledger}'s pool registrations and {@code
   *       delegationState};
   *   <li><b>proposal deposits</b> count as stake: in the DRep stake of the return account's DRep
   *       ({@link DRepStakeDistribution#from(VoteDelegationState, ToLongFunction, Map)}), and in
   *       the stake of the pool the return account delegates to, and in the total, when that pool
   *       is in the distribution ({@code addToPoolDistr}, {@code
   *       Conway/Governance/DRepPulser.hs:220-227}).
   * </ul>
   *
   * @param stakeOf each staking credential's UTxO stake plus reward balance at the boundary
   * @param poolStakes the pool distribution of the mark frozen at the boundary ({@code
   *     ssStakeMarkPoolDistr}, {@code Conway/Rules/Epoch.hs:297})
   */
  public static Inputs assemble(
      VoteDelegationState delegationState,
      ToLongFunction<Credential> stakeOf,
      Map<Credential, Long> poolStakes,
      PulserLedger ledger,
      Predicate<Credential> dRepExpired,
      CommitteeState committee,
      ToLongFunction<GovActionId> expiresAfter,
      long treasury) {
    Map<Credential, Long> deposits = ledger.proposalDeposits();
    DRepStakeDistribution dRepDistribution =
        DRepStakeDistribution.from(delegationState, stakeOf, deposits);

    // The pools in the order given; only a pool already in the distribution takes a deposit.
    // GOV36-1: the live tally preserves the snapshot minimum-1 base pool total
    // (StakeSnapshots.totalActiveStake): when every pool has 0 base active stake but proposal
    // deposits D > 0 ride on them, the total is D + 1, not D. Deposits merged below are tracked
    // separately so the base sum stays visible.
    long basePoolStakeSum = 0L;
    for (long stake : poolStakes.values()) {
      basePoolStakeSum = Math.addExact(basePoolStakeSum, stake);
    }
    long proposalDepositsSum = 0L;
    Map<Credential, Long> withDeposits = new java.util.LinkedHashMap<>(poolStakes);
    for (Map.Entry<Credential, Long> deposit : deposits.entrySet()) {
      Optional<Credential> pool =
          ledger.stakePoolOf(deposit.getKey()).filter(withDeposits::containsKey);
      if (pool.isPresent()) {
        withDeposits.merge(pool.get(), deposit.getValue(), Math::addExact);
        proposalDepositsSum = Math.addExact(proposalDepositsSum, deposit.getValue());
      }
    }
    List<SpoStake> spoStakes = new ArrayList<>(withDeposits.size());
    long totalActiveStake = 0;
    for (Map.Entry<Credential, Long> e : withDeposits.entrySet()) {
      VoteTally.DefaultVote vote =
          defaultVote(ledger.rewardAccountOf(e.getKey()).flatMap(delegationState::delegationOf));
      spoStakes.add(new SpoStake(e.getKey(), e.getValue(), vote));
      totalActiveStake = Math.addExact(totalActiveStake, e.getValue());
    }
    if (basePoolStakeSum == 0L && proposalDepositsSum > 0L) {
      totalActiveStake = Math.addExact(totalActiveStake, 1L);
    }
    return new Inputs(
        dRepDistribution,
        dRepExpired,
        spoStakes,
        totalActiveStake,
        committee,
        expiresAfter,
        treasury);
  }

  /**
   * Build the live {@link Inputs} for the epoch being entered, <b>without the ledger's pool
   * registrations and proposal deposits</b>: every pool that did not vote counts as No and no
   * deposit counts as stake. That is upstream's answer only for a HardForkInitiation, in protocol
   * version 9, or when no pool's reward account delegates to a pseudo-DRep and nothing is tabled; a
   * caller that tallies a live chain uses the {@link PulserLedger} overload.
   *
   * @param delegationState the live staker→DRep vote-delegation state ({@code
   *     GovernanceTracker.delegationState()})
   * @param stakeOf each staking credential's live total active stake (UTxO + rewards)
   * @param poolStakes the live per-pool active stake (the leader-election distribution)
   * @param dRepExpired whether a DRep credential is expired this epoch (best-effort;
   *     snapshot-seeded)
   * @param committee the committee state this epoch (best-effort; snapshot-seeded + live hot-auths)
   * @param expiresAfter the expiry epoch of a tabled gov action (best-effort; snapshot-seeded)
   */
  public static Inputs assemble(
      VoteDelegationState delegationState,
      ToLongFunction<Credential> stakeOf,
      Map<Credential, Long> poolStakes,
      Predicate<Credential> dRepExpired,
      CommitteeState committee,
      ToLongFunction<GovActionId> expiresAfter,
      long treasury) {
    return assemble(
        delegationState,
        stakeOf,
        poolStakes,
        poolId -> VoteTally.DefaultVote.NO,
        dRepExpired,
        committee,
        expiresAfter,
        treasury);
  }

  /**
   * As above, deriving each pool's <em>default</em> vote via {@code poolDefaultVote} (upstream
   * {@code defaultStakePoolVote}: a pool that does not vote falls back to what its reward account
   * is delegated to — always-abstain ⇒ {@code ABSTAIN}, always-no-confidence ⇒ {@code
   * NO_CONFIDENCE}, else {@code NO}). This matters for the SPO tally: an {@code ABSTAIN} default
   * removes the pool's stake from the denominator, so a population that mostly delegates-to-abstain
   * does not dilute the yes-ratio (the all-{@code NO} default of the other overload understates
   * it).
   */
  public static Inputs assemble(
      VoteDelegationState delegationState,
      ToLongFunction<Credential> stakeOf,
      Map<Credential, Long> poolStakes,
      java.util.function.Function<Credential, VoteTally.DefaultVote> poolDefaultVote,
      Predicate<Credential> dRepExpired,
      CommitteeState committee,
      ToLongFunction<GovActionId> expiresAfter,
      long treasury) {
    DRepStakeDistribution dRepDistribution = DRepStakeDistribution.from(delegationState, stakeOf);

    List<SpoStake> spoStakes = new ArrayList<>(poolStakes.size());
    long totalActiveStake = 0;
    for (Map.Entry<Credential, Long> e : poolStakes.entrySet()) {
      spoStakes.add(new SpoStake(e.getKey(), e.getValue(), poolDefaultVote.apply(e.getKey())));
      totalActiveStake += e.getValue();
    }

    return new Inputs(
        dRepDistribution,
        dRepExpired,
        spoStakes,
        totalActiveStake,
        committee,
        expiresAfter,
        treasury);
  }
}
