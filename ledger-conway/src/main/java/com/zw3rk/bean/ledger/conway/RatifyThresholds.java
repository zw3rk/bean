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
import com.zw3rk.bean.cbor.StrictCborReader;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.PParamGroups.DRepGroup;
import java.lang.foreign.MemorySegment;

/**
 * Per-governance-action voting-threshold selection + the accept rule — increment 4d of the
 * live-pparams enactment milestone ({@code lode/plan/conway-governance-pparam-enactment.md}).
 *
 * <p>Ported verbatim from upstream {@code votingDRepThresholdInternal}, {@code
 * votingStakePoolThresholdInternal}, {@code votingCommitteeThresholdInternal} (cardano-ledger
 * {@code Conway/Governance/Internal.hs}) and the {@code dRepAccepted}/{@code spoAccepted}/{@code
 * committeeAccepted} rule ({@code Conway/Rules/Ratify.hs}). Each body's threshold is one of three
 * cases: a concrete {@link VotingThreshold.WithThreshold} (accepted iff its accepted-ratio ≥ the
 * threshold); {@link VotingThreshold.NoVotingAllowed} (the body does not vote on this action — its
 * gate is automatically satisfied); or {@link VotingThreshold.NoVotingThreshold} (the action cannot
 * pass this body — e.g. {@code InfoAction}, which never ratifies, or a missing/too-small
 * committee).
 *
 * <p><b>Bootstrap phase (CIP-1694, protocol major 9):</b> while the chain is in the Conway
 * bootstrap phase the ratification rules differ, ported verbatim from upstream {@code
 * Conway/Governance/Internal.hs} ({@code hardforkConwayBootstrapPhase}): the DRep voting thresholds
 * reset to the all-zero default (so the DRep gate auto-passes — DReps are not yet active), and the
 * committee's minimum-size health gate is bypassed (the committee votes with its quorum regardless
 * of size). The stake-pool thresholds are unchanged. The {@code bootstrap} flag below selects this
 * behaviour; the from-genesis recurring-enactment driver derives it from the served pparams'
 * protocol version (idx 12 major == 9) so it ends automatically once an enacted {@code
 * HardForkInitiation} bumps the major to 10. (The snapshot-bootstrapped live path is post-bootstrap
 * and passes {@code bootstrap = false} via the legacy overloads.)
 */
public final class RatifyThresholds {

  private RatifyThresholds() {}

  /** The all-zero DRep voting thresholds ({@code def} upstream) — used during the bootstrap phase. */
  private static final DRepVotingThresholds BOOTSTRAP_DREP_THRESHOLDS =
      new DRepVotingThresholds(
          Ratio.ZERO, Ratio.ZERO, Ratio.ZERO, Ratio.ZERO, Ratio.ZERO, Ratio.ZERO, Ratio.ZERO,
          Ratio.ZERO, Ratio.ZERO, Ratio.ZERO);

  /** A voting body's threshold for one action (upstream {@code VotingThreshold}). */
  public sealed interface VotingThreshold {
    /** The body votes; accepted iff its accepted-ratio ≥ {@code threshold}. */
    record WithThreshold(Ratio threshold) implements VotingThreshold {}

    /** The body does not vote on this action; its gate is automatically satisfied (accept). */
    record NoVotingAllowed() implements VotingThreshold {}

    /** The action cannot pass this body (reject) — e.g. {@code InfoAction} or no committee. */
    record NoVotingThreshold() implements VotingThreshold {}
  }

  /** {@code drep_voting_thresholds} — ten unit-intervals, in CDDL order. */
  public record DRepVotingThresholds(
      Ratio motionNoConfidence,
      Ratio committeeNormal,
      Ratio committeeNoConfidence,
      Ratio updateConstitution,
      Ratio hardForkInitiation,
      Ratio ppNetworkGroup,
      Ratio ppEconomicGroup,
      Ratio ppTechnicalGroup,
      Ratio ppGovGroup,
      Ratio treasuryWithdrawal) {}

  /** {@code pool_voting_thresholds} — five unit-intervals, in CDDL order. */
  public record PoolVotingThresholds(
      Ratio motionNoConfidence,
      Ratio committeeNormal,
      Ratio committeeNoConfidence,
      Ratio hardForkInitiation,
      Ratio ppSecurityGroup) {}

  /** The current DRep + pool voting thresholds, as decoded from the served PParams. */
  public record VotingThresholdsView(DRepVotingThresholds dRep, PoolVotingThresholds pool) {}

  /**
   * Decode the voting thresholds from the served Conway {@code PParams} positional array — the
   * source of {@link RatifyLoop}'s {@code dvtOf}/{@code pvtOf} (so an enacted {@code
   * ParameterChange} touching the thresholds is reflected). The array order is the {@code
   * ConwayPParams} record order: idx 22 = {@code pool_voting_thresholds} (5 unit-intervals), idx 23
   * = {@code drep_voting_thresholds} (10), each a {@code #6.30([num, den])} rational in CDDL order.
   */
  public static VotingThresholdsView decode(byte[] pparamsArray) {
    CborReader r = new CborReader(MemorySegment.ofArray(pparamsArray));
    r.readArrayHeader();
    for (int i = 0; i < 22; i++) {
      r.skipValue(); // skip idx 0..21 up to pool_voting_thresholds
    }
    PoolVotingThresholds pool = readPoolThresholds(r); // idx 22
    DRepVotingThresholds dRep = readDRepThresholds(r); // idx 23
    return new VotingThresholdsView(dRep, pool);
  }

  /**
   * {@code pool_voting_thresholds}: a record of exactly five unit intervals, in either length form
   * (Q14). Upstream reads it with {@code decodeRecordNamed "PoolVotingThresholds" (const 5)}
   * (cardano-ledger {@code a8202cd7f3} {@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:367-375}), which is {@code
   * decodeListLikeT}: a definite length must be five ({@code matchSize}) and an indefinite array
   * must break right after the fifth field ({@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:644-658, :681-699}).
   * The same text at {@code cardano-ledger-conway-1.22.1.0} ({@code PParams.hs:365-373}, {@code
   * Decoder.hs:619-633, :656-674}).
   *
   * <p>The header used to be discarded. The break of an indefinite group, which an enacted update
   * leaves in the served array byte for byte ({@link Enact#applyParameterChange}), was then read as
   * the head of the next field, and a group of another size was read as if it had this one.
   */
  private static PoolVotingThresholds readPoolThresholds(CborReader r) {
    StrictCborReader record = new StrictCborReader(r);
    boolean indefinite = record.readRecordHeader(5);
    // Java evaluates constructor arguments left-to-right, so these read in CDDL order.
    PoolVotingThresholds pool =
        new PoolVotingThresholds(
            readUnitInterval(r),
            readUnitInterval(r),
            readUnitInterval(r),
            readUnitInterval(r),
            readUnitInterval(r));
    record.readRecordEnd(indefinite);
    return pool;
  }

  /**
   * {@code drep_voting_thresholds}: a record of exactly ten unit intervals, by the rule of {@link
   * #readPoolThresholds} ({@code decodeRecordNamed "DRepVotingThresholds" (const 10)}, {@code
   * PParams.hs:520-533} at {@code a8202cd7f3}; {@code :518-531} at {@code
   * cardano-ledger-conway-1.22.1.0}).
   */
  private static DRepVotingThresholds readDRepThresholds(CborReader r) {
    StrictCborReader record = new StrictCborReader(r);
    boolean indefinite = record.readRecordHeader(10);
    DRepVotingThresholds dRep =
        new DRepVotingThresholds(
            readUnitInterval(r),
            readUnitInterval(r),
            readUnitInterval(r),
            readUnitInterval(r),
            readUnitInterval(r),
            readUnitInterval(r),
            readUnitInterval(r),
            readUnitInterval(r),
            readUnitInterval(r),
            readUnitInterval(r));
    record.readRecordEnd(indefinite);
    return dRep;
  }

  /**
   * {@code unit_interval = #6.30([uint, uint])}.
   *
   * <p>Tag 30 is <b>optional</b>: cardano-ledger's {@code decodeRational} is {@code allowTag 30 >>
   * decodeRationalWithoutTag} at decoder version ≥ 9, which consumes the tag only when present.
   * Requiring it (an unconditional {@code readTag}) rejected a tag-less threshold the node accepts
   * — reachable here because these thresholds arrive in a {@code ParameterChange} proposal off the
   * wire, not only from bean's own snapshot bytes.
   *
   * <p>A term may be negative; the reduced value may not (Q3). An enacted update's group is in the
   * served array byte for byte ({@link Enact#applyParameterChange}), and below decoder version 12
   * the node reads {@code 30([-1, -2])} as the unit interval {@code 1 % 2} ({@link
   * ConwayCbor#readRationalOfSignedTerms}). Refusing the negative term failed the read of every
   * threshold from the boundary that enacted such an update on.
   */
  private static Ratio readUnitInterval(CborReader r) {
    return ConwayCbor.readRationalOfSignedTerms(r);
  }

  /** Whether a body with the given threshold accepts an action at the given accepted-ratio. */
  public static boolean accepts(VotingThreshold threshold, Ratio acceptedRatio) {
    return switch (threshold) {
      case VotingThreshold.WithThreshold w -> acceptedRatio.compareTo(w.threshold()) >= 0;
      case VotingThreshold.NoVotingAllowed a -> true;
      case VotingThreshold.NoVotingThreshold n -> false;
    };
  }

  /**
   * The DRep voting threshold for {@code action}. {@code committeeElected} is whether a
   * constitutional committee is currently elected (vs a state of no-confidence) — it selects the
   * committee-normal vs committee-no-confidence threshold for an {@code UpdateCommittee}.
   */
  public static VotingThreshold dRepThreshold(
      GovAction action, DRepVotingThresholds dvt, boolean committeeElected) {
    return dRepThreshold(action, dvt, committeeElected, false);
  }

  /**
   * The DRep voting threshold for {@code action}, honouring the bootstrap phase. During the
   * bootstrap phase the thresholds reset to the all-zero default (the DRep gate auto-passes), per
   * upstream {@code hardforkConwayBootstrapPhase}.
   */
  public static VotingThreshold dRepThreshold(
      GovAction action, DRepVotingThresholds dvt, boolean committeeElected, boolean bootstrap) {
    DRepVotingThresholds effective = bootstrap ? BOOTSTRAP_DREP_THRESHOLDS : dvt;
    return dRepThresholdInternal(action, effective, committeeElected);
  }

  private static VotingThreshold dRepThresholdInternal(
      GovAction action, DRepVotingThresholds dvt, boolean committeeElected) {
    return switch (action) {
      case GovAction.NoConfidence a -> with(dvt.motionNoConfidence());
      case GovAction.UpdateCommittee a ->
          with(committeeElected ? dvt.committeeNormal() : dvt.committeeNoConfidence());
      case GovAction.NewConstitution a -> with(dvt.updateConstitution());
      case GovAction.HardForkInitiation a -> with(dvt.hardForkInitiation());
      case GovAction.ParameterChange a ->
          with(pparamsUpdateThreshold(dvt, a.protocolParamUpdate()));
      case GovAction.TreasuryWithdrawals a -> with(dvt.treasuryWithdrawal());
      case GovAction.InfoAction a -> new VotingThreshold.NoVotingThreshold();
    };
  }

  /** The SPO voting threshold for {@code action}. */
  public static VotingThreshold spoThreshold(
      GovAction action, PoolVotingThresholds pvt, boolean committeeElected) {
    return switch (action) {
      case GovAction.NoConfidence a -> with(pvt.motionNoConfidence());
      case GovAction.UpdateCommittee a ->
          with(committeeElected ? pvt.committeeNormal() : pvt.committeeNoConfidence());
      case GovAction.NewConstitution a -> new VotingThreshold.NoVotingAllowed();
      case GovAction.HardForkInitiation a -> with(pvt.hardForkInitiation());
      case GovAction.ParameterChange a ->
          PParamGroups.modifiedGroups(a.protocolParamUpdate()).touchesSecurity()
              ? with(pvt.ppSecurityGroup())
              : new VotingThreshold.NoVotingAllowed();
      case GovAction.TreasuryWithdrawals a -> new VotingThreshold.NoVotingAllowed();
      case GovAction.InfoAction a -> new VotingThreshold.NoVotingThreshold();
    };
  }

  /**
   * The constitutional-committee voting threshold for {@code action}. {@code committeeThreshold} is
   * the current committee's quorum; {@code committeeHealthy} is whether a committee exists and is
   * at or above the minimum size (so it can act). The committee does not vote on actions that
   * concern itself ({@code NoConfidence}, {@code UpdateCommittee}); for the rest it votes with its
   * quorum when healthy, and the action cannot pass otherwise.
   */
  public static VotingThreshold committeeThreshold(
      GovAction action, Ratio committeeThreshold, boolean committeeHealthy) {
    return committeeThreshold(action, committeeThreshold, committeeHealthy, false);
  }

  /**
   * The constitutional-committee voting threshold for {@code action}, honouring the bootstrap
   * phase, for a committee that <b>exists</b>. During the bootstrap phase the committee's
   * minimum-size health gate is bypassed (it votes with its quorum regardless of size), per
   * upstream {@code hardforkConwayBootstrapPhase || activeCommitteeSize >= minSize}. A caller that
   * may have no committee uses {@link #committeeThreshold(GovAction, Ratio, boolean, boolean,
   * boolean)}.
   */
  public static VotingThreshold committeeThreshold(
      GovAction action, Ratio committeeThreshold, boolean committeeHealthy, boolean bootstrap) {
    return committeeThreshold(action, committeeThreshold, true, committeeHealthy, bootstrap);
  }

  /**
   * The constitutional-committee voting threshold for {@code action}, honouring the bootstrap
   * phase. Upstream ({@code votingCommitteeThresholdInternal}, cardano-ledger {@code a8202cd7f3}
   * {@code eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Internal.hs:461-470}; {@code
   * :469-478} at {@code cardano-ledger-conway-1.22.1.0}):
   *
   * <pre>{@code
   * case committeeThreshold <$> committee of
   *   SJust t | hardforkConwayBootstrapPhase (pp ^. ppProtocolVersionL)
   *               || activeCommitteeSize >= minSize -> VotingThreshold t
   *   _ -> NoVotingThreshold
   * }</pre>
   *
   * The bootstrap phase is a guard of the {@code SJust} case: it bypasses the minimum size of a
   * committee that exists and does not stand in for one (T2). With no committee the threshold is
   * {@code NoVotingThreshold} at every protocol version. Taking the phase alone as health gave an
   * absent committee, which is stored with a quorum of zero, a threshold an empty tally meets.
   *
   * @param committeeElected whether a committee exists (upstream's {@code SJust})
   * @param committeeHealthy whether a committee exists and is at or above the minimum size
   */
  public static VotingThreshold committeeThreshold(
      GovAction action,
      Ratio committeeThreshold,
      boolean committeeElected,
      boolean committeeHealthy,
      boolean bootstrap) {
    // Bootstrap bypasses the min-size gate, for a committee that exists.
    boolean healthy = committeeHealthy || (bootstrap && committeeElected);
    return switch (action) {
      case GovAction.NoConfidence a -> new VotingThreshold.NoVotingAllowed();
      case GovAction.UpdateCommittee a -> new VotingThreshold.NoVotingAllowed();
      case GovAction.InfoAction a -> new VotingThreshold.NoVotingThreshold();
      case GovAction.NewConstitution a -> committeeGate(committeeThreshold, healthy);
      case GovAction.HardForkInitiation a -> committeeGate(committeeThreshold, healthy);
      case GovAction.ParameterChange a -> committeeGate(committeeThreshold, healthy);
      case GovAction.TreasuryWithdrawals a -> committeeGate(committeeThreshold, healthy);
    };
  }

  private static VotingThreshold committeeGate(Ratio committeeThreshold, boolean healthy) {
    return healthy ? with(committeeThreshold) : new VotingThreshold.NoVotingThreshold();
  }

  /**
   * The DRep threshold for a {@code ParameterChange}: the <em>maximum</em> threshold over the DRep
   * groups the update touches ({@code pparamsUpdateThreshold}; an update touching no DRep group —
   * e.g. impossible in practice — folds to zero, i.e. auto-accept).
   */
  private static Ratio pparamsUpdateThreshold(
      DRepVotingThresholds dvt, byte[] rawProtocolParamUpdate) {
    Ratio max = Ratio.ZERO;
    for (DRepGroup g : PParamGroups.modifiedGroups(rawProtocolParamUpdate).dRepGroups()) {
      Ratio t =
          switch (g) {
            case NETWORK -> dvt.ppNetworkGroup();
            case ECONOMIC -> dvt.ppEconomicGroup();
            case TECHNICAL -> dvt.ppTechnicalGroup();
            case GOVERNANCE -> dvt.ppGovGroup();
          };
      if (t.compareTo(max) > 0) {
        max = t;
      }
    }
    return max;
  }

  private static VotingThreshold with(Ratio threshold) {
    return new VotingThreshold.WithThreshold(threshold);
  }
}
