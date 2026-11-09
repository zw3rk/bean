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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.RatifyRules.Purpose;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.DRepVotingThresholds;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.PoolVotingThresholds;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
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
 * judges each proposal against the in-flight enact-state's pparams. The committee's
 * <em>membership</em> is constant across the pass: the only actions that change it ({@code
 * UpdateCommittee}, {@code NoConfidence}) are <em>delaying</em>, so once one enacts nothing further
 * is processed. Its <em>health</em> is not: it is the active member count against {@code
 * committeeMinSize}, a protocol parameter a non-delaying {@code ParameterChange} can move (T18,
 * {@link #committeeHealthy}).
 *
 * <p><b>Scope:</b> the accept conjunction is upstream's in full — {@code prevActionAsExpected},
 * {@code validCommitteeTerm} ({@link #validCommitteeTerm}, L-TERM), not delayed, {@code
 * withdrawalCanWithdraw} and {@code acceptedByEveryone}. Both of the middle checks used to be
 * "taken as satisfied".
 *
 * <p>That sentence used to add "bean models those actions structurally (it does not decode
 * committee terms or withdrawal amounts)". Both halves were false: {@code UpdateCommittee} carries
 * its added members' term epochs, and {@code Governance.GovAction.TreasuryWithdrawals} carries its
 * reward accounts, its per-account coins and the total. Believing it was the reason nothing ever
 * moved the ADA — see BEAN-AR-20260818-26, now applied at the boundary in {@code
 * LedgerState.applyEnactedTreasuryWithdrawals}. An enacted withdrawal still changes no pparam, so
 * this loop remains the wrong place to apply it; the point is that it is applied somewhere.
 */
public final class RatifyLoop {

  private RatifyLoop() {}

  /**
   * The constitutional-committee status for the epoch: its quorum, whether one is elected, whether
   * it is healthy at the pparams <em>entering</em> the boundary, and how many of its members are
   * active (upstream {@code activeCommitteeSize}: a hot key that has not resigned, a term that has
   * not expired).
   *
   * <p>{@code healthy} is the caller's verdict against the entering {@code committeeMinSize}. The
   * count travels with it because the minimum can move within a pass: {@link #committeeHealthy}.
   */
  public record CommitteeStatus(Ratio quorum, boolean elected, boolean healthy, long activeSize) {

    public CommitteeStatus {
      if (activeSize < 0) {
        throw new IllegalArgumentException("a committee has no negative member count");
      }
    }

    /**
     * A status without a member count, for callers that do not exercise the size gate. Nobody is
     * counted, so once an enacted {@code ParameterChange} has moved {@code committeeMinSize} this
     * committee is healthy only at a minimum of zero.
     */
    public CommitteeStatus(Ratio quorum, boolean elected, boolean healthy) {
      this(quorum, elected, healthy, 0L);
    }
  }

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
              && validCommitteeTerm(action, pp, currentEpoch)
              && withdrawalCanWithdraw(action, treasury)
              && updateReadable(action)
              && Ratify.acceptedByEveryone(
                  action,
                  p.dRepRatio(),
                  p.spoRatio(),
                  p.committeeRatio(),
                  dvtOf.apply(pp),
                  pvtOf.apply(pp),
                  committee.quorum(),
                  committee.elected(),
                  committeeHealthy(committee, pparams, pp),
                  bootstrapOf.test(pp));
      byte[] enactedPp = accept ? enactedReadable(pp, action, dvtOf, pvtOf) : null;
      if (enactedPp != null) {
        pp = enactedPp;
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
   * ZD36: the parameters after enacting {@code action} into {@code pp}, or {@code null} when they
   * would not read. Upstream holds a decoded {@code PParams} and RATIFY cannot fail ({@code
   * PredicateFailure (RATIFY era) = Void}, {@code Conway/Rules/Ratify.hs:101} at {@code
   * a8202cd7f3}); a {@code ParameterChange} whose voting-threshold group is malformed cannot exist
   * there, because the {@code PParamsUpdate} decoder refuses it at body decode. Here {@code pp} is
   * a positional array into which an enacted update writes raw item bytes, so such an update would
   * poison every later judgement. As {@link #updateReadable} does for other fields, the action is
   * <b>not</b> ratified: it stays tabled until it expires and never reaches the parameters.
   *
   * <p>Consequently the evolving parameters always read once judged, and unreadable INCOMING
   * parameters are bean state corruption: {@code dvtOf}/{@code pvtOf} throw out of {@link #ratify}
   * when the first proposal reaches the threshold test (loud, never silently tabled; the callable
   * is evaluated before any enactment, so {@code enactedReadable} never masks it).
   */
  private static byte[] enactedReadable(
      byte[] pp,
      GovAction action,
      Function<byte[], DRepVotingThresholds> dvtOf,
      Function<byte[], PoolVotingThresholds> pvtOf) {
    try {
      byte[] next = enactInto(pp, action);
      return thresholdsReadable(next, dvtOf, pvtOf) ? next : null;
    } catch (RuntimeException unreadable) {
      return null;
    }
  }

  static boolean thresholdsReadable(
      byte[] pp,
      Function<byte[], DRepVotingThresholds> dvtOf,
      Function<byte[], PoolVotingThresholds> pvtOf) {
    try {
      dvtOf.apply(pp);
      pvtOf.apply(pp);
      return true;
    } catch (RuntimeException unreadable) {
      return false;
    }
  }

  /**
   * T11: whether the tally can read the groups of {@code action}'s update. True for every action
   * but a {@code ParameterChange} whose update {@link PParamGroups#modifiedGroups} cannot read: an
   * item that is not a map, or a map whose key is not an unsigned integer.
   *
   * <p>Upstream has no such action. The update of a tabled action is a decoded {@code
   * PParamsUpdate}, whose decoder reads a map (cardano-ledger {@code a8202cd7f3}, {@code
   * Core/PParams.hs:262-267}; {@code Decoding/Coders.hs:552-553}); {@code modifiedPPGroups} is a
   * total function of it ({@code Conway/PParams.hs:174-182}), and RATIFY cannot fail ({@code
   * PredicateFailure (RATIFY era) = Void}, {@code Conway/Rules/Ratify.hs:101}): every action of the
   * signal is judged, and one that is not ratified is kept until it expires ({@code :333-360}).
   *
   * <p>{@link Governance} refuses such an update when it reads a body, so this is the second line,
   * for an action that reached the state another way. Unguarded, the group lookup threw out of
   * {@link #ratify}, and no proposal of that boundary was enacted or expired. The action is
   * <b>not</b> ratified: no stock node holds it, so none enacts it, and refusing it only keeps it
   * tabled until it expires, while the proposals around it are judged as before.
   */
  static boolean updateReadable(GovAction action) {
    if (!(action instanceof GovAction.ParameterChange change)) {
      return true;
    }
    try {
      PParamGroups.modifiedGroups(change.protocolParamUpdate());
      return true;
    } catch (RuntimeException unreadable) {
      return false;
    }
  }

  /** The Conway PParams positional index of {@code committeeMinSize} (update key 27). */
  static final int COMMITTEE_MIN_SIZE_INDEX = 24;

  /**
   * T18: whether the committee meets {@code committeeMinSize} for the proposal about to be judged.
   * Upstream reads the minimum from the <em>evolving</em> pparams and measures the active members
   * against it (cardano-ledger {@code a8202cd7f3}, {@code Conway/Governance/Internal.hs:433-442,
   * 461-479}): {@code votingCommitteeThreshold} binds {@code pp = ensCurPParams}, and the threshold
   * is {@code SJust t | bootstrap || activeCommitteeSize >= minSize -> VotingThreshold t; _ ->
   * NoVotingThreshold} with {@code minSize = pp ^. ppCommitteeMinSizeL}. The bootstrap bypass is
   * {@link RatifyThresholds#committeeThreshold}'s.
   *
   * <p>While {@code committeeMinSize} is the value that entered the pass, the caller's verdict
   * stands ({@link CommitteeStatus#healthy}). Once an enacted {@code ParameterChange} has moved it,
   * health is {@code elected && activeSize >= committeeMinSize} at the new minimum. A moved minimum
   * that cannot be read leaves the committee <b>not</b> healthy: that keeps an action tabled, while
   * the other direction enacts one the network did not.
   *
   * @param entering the pparams the pass started from, which {@code committee.healthy()} is for
   * @param current the pparams as the enactments so far in this pass have left them
   */
  static boolean committeeHealthy(CommitteeStatus committee, byte[] entering, byte[] current) {
    if (current == entering) {
      return committee.healthy();
    }
    OptionalLong minSize = committeeMinSize(current);
    if (minSize.equals(committeeMinSize(entering))) {
      return committee.healthy();
    }
    // Unsigned: a uint past Long.MAX_VALUE reads negative, and no member count meets it.
    return minSize.isPresent()
        && committee.elected()
        && Long.compareUnsigned(committee.activeSize(), minSize.getAsLong()) >= 0;
  }

  /** {@code committeeMinSize} of a PParams positional array, or empty if it holds none. */
  private static OptionalLong committeeMinSize(byte[] pparams) {
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(pparams));
      r.readArrayHeader();
      for (int i = 0; i < COMMITTEE_MIN_SIZE_INDEX; i++) {
        r.skipValue();
      }
      return OptionalLong.of(r.readUInt());
    } catch (RuntimeException unreadable) {
      return OptionalLong.empty();
    }
  }

  /** The Conway PParams positional index of {@code committeeMaxTermLength} (update key 28). */
  static final int COMMITTEE_MAX_TERM_LENGTH_INDEX = 25;

  /** The largest {@code EpochInterval}: a {@code Word32} (cardano-slotting {@code Slot.hs:127}). */
  static final long MAX_EPOCH_INTERVAL = 0xFFFF_FFFFL;

  /**
   * L-TERM: upstream {@code validCommitteeTerm} (cardano-ledger {@code Conway/Rules/Ratify.hs}) —
   * every member an {@code UpdateCommittee} adds must expire no later than {@code currentEpoch +
   * committeeMaxTermLength}, inclusive, read from the <em>evolving</em> pparams ({@code
   * ensCurPParams}), so a same-epoch {@code ParameterChange} to the max term is honoured. True for
   * every other action and for an update that adds nobody ({@code all} over an empty map).
   *
   * <p>N7: a term is an {@code EpochNo}, a {@code Word64}, and {@link Governance.CommitteeMember}
   * carries its 64 bits in a {@code long}, so a term at or above 2<sup>63</sup> is a negative
   * {@code long} here. Upstream's {@code <=} is the derived {@code Ord} of that {@code Word64}
   * ({@code Ratify.hs:381}, cardano-slotting {@code Slot.hs:117}): the comparison is unsigned, and
   * such a term is past the bound.
   *
   * <p>If the max term cannot be read the update is <b>not</b> enacted: refusing it only delays a
   * committee change, while enacting it could seat a member the network never seated.
   *
   * <p>Q15: "read" means read as upstream types it. {@code committeeMaxTermLength} is an {@code
   * EpochInterval}, a {@code Word32} decoded with {@code decodeWord32} (cardano-ledger {@code
   * a8202cd7f3} {@code Conway/PParams.hs:235, :698}, {@code Binary/Decoding/DecCBOR.hs:669}), so no
   * parameter set of the Haskell node holds 2<sup>32</sup> or more. The served parameters are a
   * CBOR array here and can hold any unsigned integer; one past {@link #MAX_EPOCH_INTERVAL} is no
   * parameter and is refused like an unreadable one, where adding it would widen the bound.
   */
  static boolean validCommitteeTerm(GovAction action, byte[] pparams, long currentEpoch) {
    if (!(action instanceof GovAction.UpdateCommittee uc) || uc.added().isEmpty()) {
      return true;
    }
    long maxTerm;
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(pparams));
      r.readArrayHeader();
      for (int i = 0; i < COMMITTEE_MAX_TERM_LENGTH_INDEX; i++) {
        r.skipValue();
      }
      maxTerm = r.readUInt();
    } catch (RuntimeException unreadable) {
      return false;
    }
    if (maxTerm < 0 || maxTerm > MAX_EPOCH_INTERVAL) {
      return false; // no EpochInterval (Q15), up to a uint64 past Long.MAX_VALUE: refuse, not wrap
    }
    // addEpochInterval saturating at Long.MAX_VALUE: a bound past it admits every term a long
    // holds. Upstream's sum is a Word64 and its max term a Word32 (cardano-slotting
    // Slot.hs:127-140), so its bound stays below 2^63 at any epoch a chain can reach.
    long bound = currentEpoch > Long.MAX_VALUE - maxTerm ? Long.MAX_VALUE : currentEpoch + maxTerm;
    for (Governance.CommitteeMember m : uc.added()) {
      // N7: a term at or above 2^63 reads negative. It is past every bound above, so it is
      // refused before the signed comparison, which would otherwise find it below any bound.
      if (m.epoch() < 0 || m.epoch() > bound) {
        return false;
      }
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
