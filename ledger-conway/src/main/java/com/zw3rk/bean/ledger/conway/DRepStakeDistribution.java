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

import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.ToLongFunction;

/**
 * The DRep stake distribution — total stake (lovelace) backing each {@link DRep} — used to tally
 * DRep votes against the voting thresholds. Increment 3c of the live-pparams enactment milestone
 * ({@code lode/plan/conway-governance-pparam-enactment.md}), the deliverable that closes the plan's
 * "DRep stake distribution" step: it joins the accumulated {@link VoteDelegationState} (staker →
 * DRep) with each staker's stake amount.
 *
 * <p>Mirrors the upstream {@code computeDRepDistr} (cardano-ledger {@code
 * Conway/Governance/DRepPulser.hs}) byte-for-semantics:
 *
 * <ul>
 *   <li>stake delegated to a DRep <em>credential that is not currently registered</em> is
 *       <b>excluded</b> (it backs no active DRep);
 *   <li>the {@code always-abstain} and {@code always-no-confidence} pseudo-DReps are aggregated as
 *       ordinary entries (they need no registration) — they then feed the auto-abstain / explicit
 *       no-confidence terms of the tally.
 * </ul>
 *
 * <p>The per-staker stake amount is supplied by the caller ({@code stakeOf}) — at the epoch
 * snapshot this is each stake credential's UTxO + rewards total (mirroring the existing SPO stake
 * snapshot). Keeping it injected leaves this computation pure and unit-testable; the stake-source
 * wiring lives at integration.
 */
public record DRepStakeDistribution(Map<DRep, Long> perDRep) {

  public DRepStakeDistribution {
    perDRep = Collections.unmodifiableMap(new LinkedHashMap<>(perDRep));
  }

  /**
   * Build the distribution from the current vote-delegations, weighting each by its staker's stake.
   * Stake to an unregistered DRep credential is dropped; the two pseudo-DReps are kept.
   */
  public static DRepStakeDistribution from(
      VoteDelegationState state, ToLongFunction<Credential> stakeOf) {
    Map<DRep, Long> distr = new LinkedHashMap<>();
    state
        .delegations()
        .forEach(
            (staker, target) -> {
              if (target instanceof DRep.Credentialed c && !state.isRegistered(c.credential())) {
                return; // stake behind an unregistered DRep credential backs no active DRep
              }
              distr.merge(target, stakeOf.applyAsLong(staker), Long::sum);
            });
    return new DRepStakeDistribution(distr);
  }

  /** Total stake backing {@code dRep} (0 if it holds none). */
  public long stakeOf(DRep dRep) {
    return perDRep.getOrDefault(dRep, 0L);
  }
}
