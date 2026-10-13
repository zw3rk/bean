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

import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.DRepVotingThresholds;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.PoolVotingThresholds;

/**
 * The Conway RATIFY decision — increment 5 of the live-pparams enactment milestone ({@code
 * lode/plan/conway-governance-pparam-enactment.md}). This part is {@code acceptedByEveryone}
 * (upstream {@code Conway/Rules/Ratify.hs}): a governance action is accepted by the votes iff
 * <b>all three</b> bodies accept it — the constitutional committee, the SPOs, and the DReps — each
 * comparing its tally ratio ({@link VoteTally}) against its selected threshold ({@link
 * RatifyThresholds}). A body that does not vote on the action ({@code NoVotingAllowed}) passes
 * automatically; a body for which the action can never pass ({@code NoVotingThreshold}, e.g. {@code
 * InfoAction} or a missing committee) fails.
 *
 * <p>The remaining RATIFY rules around this vote test — action expiry, the {@code prevGovActionId}
 * chain per action purpose, the delay/ordering of "delaying" actions, and one-hard-fork-per-epoch —
 * plus ENACT (applying a ratified action to the pparams / protocol version) are the rest of
 * increment 5 + 6.
 */
public final class Ratify {

  private Ratify() {}

  /**
   * Whether the three voting bodies all accept {@code action}, given each body's tally ratio, the
   * current voting thresholds, the committee's quorum, and the committee's status. Mirrors {@code
   * acceptedByEveryone = committeeAccepted && spoAccepted && dRepAccepted}.
   *
   * @param action the governance action being ratified
   * @param dRepRatio the DRep accepted ratio ({@link VoteTally#dRepAcceptedRatio})
   * @param spoRatio the SPO accepted ratio ({@link VoteTally#spoAcceptedRatio})
   * @param committeeRatio the committee accepted ratio ({@link VoteTally#committeeAcceptedRatio})
   * @param dvt the current DRep voting thresholds (from pparams)
   * @param pvt the current pool voting thresholds (from pparams)
   * @param committeeQuorum the current committee's quorum (its {@code ccThreshold})
   * @param committeeElected whether a committee is currently elected (not in a no-confidence state)
   * @param committeeHealthy whether the committee exists and is at/above the minimum size
   */
  public static boolean acceptedByEveryone(
      GovAction action,
      Ratio dRepRatio,
      Ratio spoRatio,
      Ratio committeeRatio,
      DRepVotingThresholds dvt,
      PoolVotingThresholds pvt,
      Ratio committeeQuorum,
      boolean committeeElected,
      boolean committeeHealthy) {
    return acceptedByEveryone(
        action,
        dRepRatio,
        spoRatio,
        committeeRatio,
        dvt,
        pvt,
        committeeQuorum,
        committeeElected,
        committeeHealthy,
        false);
  }

  /**
   * As {@link #acceptedByEveryone(GovAction, Ratio, Ratio, Ratio, DRepVotingThresholds,
   * PoolVotingThresholds, Ratio, boolean, boolean)}, honouring the Conway {@code bootstrap} phase:
   * the DRep thresholds reset to zero and the committee min-size gate is bypassed (see {@link
   * RatifyThresholds}). The bypass is for a committee that exists: with {@code committeeElected}
   * false the committee gate is closed in the bootstrap phase too (T2).
   */
  public static boolean acceptedByEveryone(
      GovAction action,
      Ratio dRepRatio,
      Ratio spoRatio,
      Ratio committeeRatio,
      DRepVotingThresholds dvt,
      PoolVotingThresholds pvt,
      Ratio committeeQuorum,
      boolean committeeElected,
      boolean committeeHealthy,
      boolean bootstrap) {
    return RatifyThresholds.accepts(
            RatifyThresholds.committeeThreshold(
                action, committeeQuorum, committeeElected, committeeHealthy, bootstrap),
            committeeRatio)
        && RatifyThresholds.accepts(
            RatifyThresholds.spoThreshold(action, pvt, committeeElected), spoRatio)
        && RatifyThresholds.accepts(
            RatifyThresholds.dRepThreshold(action, dvt, committeeElected, bootstrap), dRepRatio);
  }
}
