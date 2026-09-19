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
 *   <li>the <b>SPO stake</b> — the live per-pool active stake; total active stake is its sum. Each
 *       pool's default vote is {@code NO} (exact for {@code HardForkInitiation}; conservative
 *       elsewhere — it can only lower the SPO ratio, never wrongly accept), matching {@code
 *       buildInputs}.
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
   * Build the live {@link Inputs} for the epoch being entered.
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
   * {@code defaultStakePoolVote}: a pool that does not vote falls back to what its reward account is
   * delegated to — always-abstain ⇒ {@code ABSTAIN}, always-no-confidence ⇒ {@code NO_CONFIDENCE},
   * else {@code NO}). This matters for the SPO tally: an {@code ABSTAIN} default removes the pool's
   * stake from the denominator, so a population that mostly delegates-to-abstain does not dilute the
   * yes-ratio (the all-{@code NO} default of the other overload understates it).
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
