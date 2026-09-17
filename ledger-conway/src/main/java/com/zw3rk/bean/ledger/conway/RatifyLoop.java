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
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.RatifyRules.Purpose;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.DRepVotingThresholds;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.PoolVotingThresholds;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * The epoch-boundary RATIFY fold — increment 5 of the live-pparams enactment milestone ({@code
 * lode/plan/conway-governance-pparam-enactment.md}); the capstone composing {@link RatifyRules},
 * {@link Ratify}, and {@link Enact}. Modelled on upstream {@code ratifyTransition} (cardano-ledger
 * {@code Conway/Rules/Ratify.hs}): process the tabled proposals <b>in ratification order</b>; enact
 * the first eligible one and continue, threading the evolving pparams and per-purpose enacted-id
 * chain. An action is enacted iff it is not blocked by a prior <em>delaying</em> action this epoch,
 * its prev-action chain matches, and all three bodies accept it ({@link
 * Ratify#acceptedByEveryone}). A non-enacted action whose expiry epoch has passed is dropped;
 * otherwise it carries forward.
 *
 * <p>The thresholds are re-derived from the <em>current</em> (evolving) pparams via {@code dvtOf} /
 * {@code pvtOf} so that an enacted {@code ParameterChange} which changes the voting thresholds
 * (update keys 25/26) is reflected for later same-epoch proposals — faithful to upstream, which
 * judges each proposal against the in-flight enact-state's pparams. The committee status is taken
 * as constant across the epoch: the only actions that change it ({@code UpdateCommittee}, {@code
 * NoConfidence}) are <em>delaying</em>, so once one enacts nothing further is processed.
 *
 * <p><b>Scope:</b> {@code validCommitteeTerm} (only an {@code UpdateCommittee} concern) and {@code
 * withdrawalCanWithdraw} (only a {@code TreasuryWithdrawals} concern) are taken as satisfied, and
 * neither affects the served pparams. For the pparams-affecting actions ({@code ParameterChange},
 * {@code HardForkInitiation}) the fold is exact.
 *
 * <p>That sentence used to add "bean models those actions structurally (it does not decode
 * committee terms or withdrawal amounts)". The withdrawal half was false: {@code
 * Governance.GovAction.TreasuryWithdrawals} carries its reward accounts, its per-account coins and
 * the total. Believing it was the reason nothing ever moved the ADA — see BEAN-AR-20260818-26, now
 * applied at the boundary in {@code LedgerState.applyEnactedTreasuryWithdrawals}. An enacted
 * withdrawal still changes no pparam, so this loop remains the wrong place to apply it; the point
 * is that it is applied somewhere.
 */
public final class RatifyLoop {

  private RatifyLoop() {}

  /** The constitutional-committee status for the epoch: its quorum, and whether it is healthy. */
  public record CommitteeStatus(Ratio quorum, boolean elected, boolean healthy) {}

  /**
   * A tabled proposal at the epoch boundary: its id, the epoch after which it expires, the action,
   * and its three already-computed tally ratios ({@link VoteTally}). The ratios are fixed for the
   * epoch (the stake snapshot does not change within it); only the thresholds may shift as actions
   * enact.
   */
  public record Proposal(
      GovActionId id,
      long expiresAfter,
      GovAction action,
      Ratio dRepRatio,
      Ratio spoRatio,
      Ratio committeeRatio) {}

  /** The result of ratifying an epoch's proposals. */
  public record Outcome(
      byte[] pparams,
      GovRelation enacted,
      List<GovActionId> enactedIds,
      List<GovActionId> expiredIds) {}

  /**
   * Ratify the ordered proposals.
   *
   * @param ordered the tabled proposals in ratification order
   * @param pparams the served PParams positional array at the epoch boundary
   * @param enacted the per-purpose enacted-action-id chain at the epoch boundary
   * @param currentEpoch upstream's {@code reCurrentEpoch} — the epoch that just <b>completed</b>,
   *     one behind the boundary being entered (the RatifyEnv comes from a pulser built at the
   *     boundary into {@code eNo} and consumed one boundary later; cardano-ledger {@code 9edd1c66},
   *     {@code Conway/Rules/Epoch.hs:372} + {@code Governance/DRepPulser.hs:404}). Callers at an
   *     epoch boundary must pass {@code enteringEpoch - 1}.
   * @param committee the committee status for the epoch
   * @param dvtOf decode the DRep voting thresholds from a (possibly mid-epoch-updated) pparams
   * @param pvtOf decode the pool voting thresholds from a (possibly mid-epoch-updated) pparams
   */
  public static Outcome ratify(
      List<Proposal> ordered,
      byte[] pparams,
      GovRelation enacted,
      long currentEpoch,
      CommitteeStatus committee,
      Function<byte[], DRepVotingThresholds> dvtOf,
      Function<byte[], PoolVotingThresholds> pvtOf) {
    return ratify(ordered, pparams, enacted, currentEpoch, committee, dvtOf, pvtOf, pp -> false);
  }

  /**
   * Ratify the ordered proposals, honouring the Conway bootstrap phase.
   *
   * @param bootstrapOf whether the (possibly mid-epoch-updated) pparams is still in the bootstrap
   *     phase — during it the DRep gate is waived and the committee min-size gate is bypassed (see
   *     {@link RatifyThresholds}). Re-evaluated from the evolving pparams like {@code dvtOf}/{@code
   *     pvtOf}, so an enacted {@code HardForkInitiation} that ends the bootstrap takes effect
   *     immediately (it is a delaying action, so it also defers the rest of this epoch's
   *     proposals).
   */
  public static Outcome ratify(
      List<Proposal> ordered,
      byte[] pparams,
      GovRelation enacted,
      long currentEpoch,
      CommitteeStatus committee,
      Function<byte[], DRepVotingThresholds> dvtOf,
      Function<byte[], PoolVotingThresholds> pvtOf,
      Predicate<byte[]> bootstrapOf) {
    return ratify(
        ordered,
        pparams,
        enacted,
        currentEpoch,
        committee,
        dvtOf,
        pvtOf,
        bootstrapOf,
        Long.MAX_VALUE);
  }

  /**
   * Ratify the ordered proposals, honouring the Conway bootstrap phase and treasury bound (RUL-72).
   *
   * @param initialTreasury the available treasury balance entering this epoch's ratification fold
   */
  public static Outcome ratify(
      List<Proposal> ordered,
      byte[] pparams,
      GovRelation enacted,
      long currentEpoch,
      CommitteeStatus committee,
      Function<byte[], DRepVotingThresholds> dvtOf,
      Function<byte[], PoolVotingThresholds> pvtOf,
      Predicate<byte[]> bootstrapOf,
      long initialTreasury) {
    byte[] pp = pparams;
    GovRelation rel = enacted;
    boolean delayed = false;
    long treasury = initialTreasury;
    List<GovActionId> enactedIds = new ArrayList<>();
    List<GovActionId> expiredIds = new ArrayList<>();

    for (Proposal p : ordered) {
      GovAction action = p.action();
      boolean accept =
          !delayed
              && RatifyRules.prevActionAsExpected(action, rel)
              && withdrawalCanWithdraw(action, treasury)
              && Ratify.acceptedByEveryone(
                  action,
                  p.dRepRatio(),
                  p.spoRatio(),
                  p.committeeRatio(),
                  dvtOf.apply(pp),
                  pvtOf.apply(pp),
                  committee.quorum(),
                  committee.elected(),
                  committee.healthy(),
                  bootstrapOf.test(pp));
      if (accept) {
        pp = enactInto(pp, action);
        if (action instanceof GovAction.TreasuryWithdrawals tw) {
          BigInteger total = tw.totalWithdrawal();
          if (total.signum() > 0 && total.bitLength() <= 63) {
            treasury = Math.max(0, treasury - total.longValueExact());
          }
        }
        Optional<Purpose> purpose = RatifyRules.purposeOf(action);
        if (purpose.isPresent()) {
          rel = rel.withEnacted(purpose.get(), p.id());
        }
        delayed = RatifyRules.delayingAction(action);
        enactedIds.add(p.id());
      } else if (RatifyRules.isExpired(p.expiresAfter(), currentEpoch)) {
        expiredIds.add(p.id());
      }
      // otherwise the proposal is kept (carries to the next epoch).
    }
    return new Outcome(pp, rel, enactedIds, expiredIds);
  }

  /**
   * RUL-72 / DEF-07: withdrawalCanWithdraw is sum <= treasury — inclusive, and it is the only
   * treasury bound in RATIFY. True for every non-TreasuryWithdrawals action.
   */
  private static boolean withdrawalCanWithdraw(GovAction action, long treasury) {
    if (action instanceof GovAction.TreasuryWithdrawals tw) {
      BigInteger total = tw.totalWithdrawal();
      if (total.signum() < 0) {
        return false;
      }
      return total.compareTo(BigInteger.valueOf(treasury)) <= 0;
    }
    return true;
  }

  /**
   * Apply an enacted action to the served pparams ({@link Enact}); non-pparams actions are inert.
   */
  private static byte[] enactInto(byte[] pparams, GovAction action) {
    return switch (action) {
      case GovAction.ParameterChange pc ->
          Enact.applyParameterChange(pparams, pc.protocolParamUpdate());
      case GovAction.HardForkInitiation hf -> Enact.applyHardFork(pparams, hf.protocolVersion());
      // NoConfidence, UpdateCommittee, NewConstitution, TreasuryWithdrawals, InfoAction do not
      // change the protocol parameters bean serves (they change committee/constitution/treasury).
      default -> pparams;
    };
  }
}
