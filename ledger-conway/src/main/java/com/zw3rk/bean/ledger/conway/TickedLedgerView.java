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

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * What a block judge reads of the cert/stake/pool state, as it stands <b>after</b> the epoch
 * transition into {@link #epoch} and <b>before</b> any transaction of that epoch.
 *
 * <p>Upstream ticks the ledger to a block's slot before it judges the block (cardano-ledger {@code
 * a8202cd7f3}, {@code Shelley/Rules/Tick.hs}: NEWEPOCH runs before BBODY), so the first block of an
 * epoch is judged against the rewards the boundary paid, the pools it retired and the treasury it
 * left. bean applies that transition inside the fold of the first block of the epoch, so a judge
 * that runs before the fold needs this view: the SAME transition, run on the live state and undone
 * ({@link LedgerState#dryRun}), with the answers for the accounts and pools the judged blocks touch
 * copied out in between.
 *
 * <p><b>What the view does not hold.</b> The transition is run without the governance outcome of
 * the boundary (the actions RATIFY enacts or removes there): the live fold asks the RATIFY monitor
 * for it, and that question changes the monitor's state. So when {@link #governanceInputs} is true,
 * two things are not settled by this view and a judge must not rule on them: the reward balance of
 * an account an enactment can still credit ({@link #governancePendingAccounts} for a returned
 * proposal deposit; the judge adds the targets of the tabled treasury withdrawals), and the
 * treasury.
 *
 * @param fromEpoch the epoch the state had folded into when the view was taken
 * @param epoch the epoch the transition entered
 * @param accounts registration and reward balance of the requested reward credentials
 * @param certState stake registration, deposits and pool membership of the requested credentials
 *     and pools
 * @param vrfOwners for each requested query, the other pool holding that VRF key hash
 * @param treasury the treasury after the transition, or empty when the pots are not tracked
 * @param governanceInputs whether the live fold takes a governance outcome this view left out
 * @param governancePendingAccounts the deposit-return credential of every proposal that was pending
 *     before the transition
 */
public record TickedLedgerView(
    long fromEpoch,
    long epoch,
    RewardAccountView.Accounts accounts,
    CertState certState,
    Map<VrfQuery, Optional<String>> vrfOwners,
    OptionalLong treasury,
    boolean governanceInputs,
    Set<Credential> governancePendingAccounts) {

  public TickedLedgerView {
    vrfOwners = Map.copyOf(vrfOwners);
    governancePendingAccounts = Set.copyOf(governancePendingAccounts);
  }

  /**
   * One question of {@link LedgerValidator.PoolVrfKeyHashSource}: which pool other than {@code
   * poolIdHex} holds {@code vrfKeyHashHex}.
   */
  public record VrfQuery(String vrfKeyHashHex, String poolIdHex) {}

  /**
   * What to resolve on the ticked state. The lists name everything the judged blocks touch, because
   * the ticked state exists only while the view is taken.
   *
   * @param slot the slot of the first judged block; the transition is the one its fold would run
   * @param dijkstraBlock whether that block is a Dijkstra block (the EPOCH rule is the era's)
   * @param rewardCredentials the reward accounts the blocks withdraw from
   * @param certCredentials the stake and DRep credentials their certificates and proposals name
   * @param poolIds the pools their certificates register
   * @param vrfQueries the VRF ownership questions their pool registrations ask
   */
  public record Request(
      long slot,
      boolean dijkstraBlock,
      Collection<Credential> rewardCredentials,
      Collection<Credential> certCredentials,
      Collection<String> poolIds,
      Collection<VrfQuery> vrfQueries) {

    public Request {
      rewardCredentials = List.copyOf(rewardCredentials);
      certCredentials = List.copyOf(certCredentials);
      poolIds = List.copyOf(poolIds);
      vrfQueries = List.copyOf(vrfQueries);
    }
  }

  /** The state that can be ticked: the live ledger-state tracker. */
  public interface Source {

    /** The epoch the state has folded into, or negative before it is seeded. */
    long currentEpoch();

    /**
     * The view for {@code request}, or empty when the request's slot is not past an epoch boundary
     * the state has yet to cross, or the transition cannot be run and undone here. The state is the
     * same before and after the call.
     */
    Optional<TickedLedgerView> tickedView(Request request);

    /**
     * The pools whose registration the boundary into {@code epoch} changes: those whose retirement
     * takes effect at or before it (the transition removes them and refunds their deposit) and
     * those with a staged re-registration (the transition makes its parameters and VRF key the
     * active ones). Read-only, and cheap: it does not run the transition.
     */
    Set<String> poolsChangedAtBoundary(long epoch);
  }
}
