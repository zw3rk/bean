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
package com.zw3rk.bean.node;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.diagnostics.checkpoint.PulserFreezeSidecarStore;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LiveRatifyInputs;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.Point;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongFunction;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

/**
 * Runs Conway RATIFY/ENACT <b>each epoch boundary</b> in <b>monitor mode</b> and logs the candidate
 * enacted protocol parameters — the recurring counterpart of the one-shot {@link GovernanceEnactor}
 * (HE-B1, {@code lode/plan/conway-governance-pparam-enactment.md}). The one-shot enactor can only
 * serve the first {@code E → E+1} boundary because the snapshot's pulser distributions are frozen;
 * this re-derives the <b>live</b> ratification distributions every boundary via {@link
 * LiveRatifyInputs} (the live DRep-stake distribution + per-pool stake), so it can ratify each
 * epoch.
 *
 * <p><b>Monitor-only — never applies.</b> It computes the candidate enacted pparams and logs them;
 * it does <em>not</em> write them to the served state or remove the {@code
 * ProposalDepositIncorrect} carve-out. That apply/flip is gated on a cross-check soak: a stock
 * cardano-node's {@code query protocol-parameters} at each boundary is the oracle, and the
 * candidate logged here must match it byte-for-byte before recurring enactment is trusted. Enacting
 * wrong pparams forks the node, so this <b>cannot</b> be flipped on an unverified computation — the
 * same monitor→enforce discipline as the phase-2 {@code is_valid} recompute (HE-C6). The live DRep
 * distribution + SPO stake are verified; the committee evolution / DRep-expiry / per-action expiry
 * are best-effort (snapshot-seeded) until tracked live — exactly the divergences this soak
 * surfaces.
 *
 * <p>It threads its own enacted-action {@link GovRelation} forward across boundaries (independent
 * of the served state, since nothing is applied). {@code synchronized}: the follow thread drives
 * it; a query thread may read the live state suppliers.
 */
public final class RatifyMonitor implements BlockSink {

  private static final System.Logger LOG = System.getLogger(RatifyMonitor.class.getName());

  private final EpochSchedule epochs;
  private final long firstEpoch; // bootstrapEpoch + 1: the first boundary we monitor
  private final Supplier<GovState> liveGovState;
  private final Supplier<VoteDelegationState> liveDelegation;
  private final ToLongFunction<Credential> stakeOf;
  private final Supplier<Map<Credential, Long>> livePoolStakes;
  private final Supplier<byte[]> currentPParams;
  // epoch → the snapshot-seeded best-effort inputs (committee/DRep-expiry/per-action expiry); their
  // distributions are replaced with the live ones by LiveRatifyInputs.
  private final LongFunction<Inputs> bestEffortInputs;
  // HE-B1 flip hook: applied each boundary with the candidate enacted pparams. The default is a
  // NO-OP — the monitor only logs (the safe, shipped behaviour). FullNodeMain supplies a real
  // consumer (enact into the served pparams + phase-1 validation + mempool) ONLY when the flip flag
  // is set, AFTER the recurring computation is soak-verified against a node oracle (enacting wrong
  // pparams forks the node). Default-off mirrors the phase-2 enforce flag.
  private final BiConsumer<Long, byte[]> enact;
  // L-GOVPRUNE: handed each boundary's outcome, at the boundary block, so the governance tracker
  // can remove the enacted / expired proposals (and upstream's siblings/descendants). A no-op on
  // the legacy constructors.
  private final BiConsumer<LedgerPoint, RatifyLoop.Outcome> onOutcome;

  private GovRelation relation;

  /**
   * Q10: the enacted chain with the protocol version it was enacted under, as one immutable value.
   * The monitor publishes it in a single volatile write wherever it writes {@link #relation}, so a
   * reader that does not hold this monitor's lock ({@link #enactedChain()}) never pairs the root of
   * one boundary with the version of another.
   *
   * @param relation the enacted-action relation (upstream {@code ensPrevGovActionIds}); its {@code
   *     hardFork} is the root GOV compares a {@code HardForkInitiation} with
   * @param version the protocol version of the parameter array {@code relation} was enacted or
   *     restored with; empty when that array is missing or unreadable, and while {@code asBuilt}
   * @param asBuilt {@code relation} is still the one the monitor was built with: it has not
   *     enacted, undone or restored a boundary, and the parameters it belongs to are the ones the
   *     node booted with
   * @param guardrails NDC-3/NDC-4: the guardrails script of the constitution this chain has
   *     enacted, or {@code null} when it is not known (see {@link Guardrails}). A TRUST resume
   *     restores it from the installed freeze's trailing constitution field when the sidecar names
   *     one, and otherwise does not know it until a boundary enacts a constitution or a fresh fold
   *     reads the snapshot.
   */
  /**
   * DEBUG-EPOCHSTATE (tag 8): the enacted chain the splice reads (relation, version, guardrails).
   * Public so the N2C query path can bind it; the monitor remains the only writer.
   */
  public record EnactedChain(
      GovRelation relation,
      Optional<Governance.ProtocolVersion> version,
      boolean asBuilt,
      Guardrails guardrails) {

    /** A chain whose constitution is not known. */
    EnactedChain(
        GovRelation relation, Optional<Governance.ProtocolVersion> version, boolean asBuilt) {
      this(relation, version, asBuilt, null);
    }

    /**
     * Whether a node that serves {@code served} as its enacted protocol version stands where this
     * chain stands. False from the moment the monitor enacts a boundary until that boundary's
     * version is served (for good, if it never is), and when the version here is not known.
     */
    boolean standsAt(Governance.ProtocolVersion served) {
      return asBuilt || version.filter(served::equals).isPresent();
    }
  }

  /**
   * The guardrails script of the constitution in force, as {@link EnactedChain#guardrails} carries
   * it. {@code script} empty is a constitution that names none; the script itself is a 28-byte
   * hash.
   */
  public record Guardrails(Optional<byte[]> script) {}

  private volatile EnactedChain enactedChain;

  /**
   * NDC-3/NDC-4: the guardrails of the constitution in force, or null when not known. Guarded by
   * this monitor's lock, like {@link #relation}, and published with it in {@link #enactedChain}.
   */
  private Guardrails guardrails;

  /**
   * TRUST-constitution: the verbatim CBOR bytes of the constitution's {@code Anchor = [url,
   * dataHash]} (cardano-ledger {@code a8202cd7f3}, {@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:1036-1053}), or null when
   * not known. Guarded by this monitor's lock and always assigned together with {@link
   * #guardrails}: a snapshot boot seeds both halves, a live-enacted constitution re-encodes its
   * proposal's anchor (byte-identical to upstream's canonical encoding), an installed freeze
   * carries its own bytes through, and an anchorless enactment leaves null. The sidecar exports
   * the pair only when both halves are known — never a hash with a guessed anchor.
   */
  private byte[] constitutionAnchor;

  /**
   * NDC-3/NDC-4: tell the monitor the guardrails script of the constitution it was built on (the
   * snapshot's {@code ConwayGovState} idx 2, {@code SnapshotGovStateLoader
   * .decodeConstitutionGuardrails}). Ignored once the monitor has enacted, undone or restored a
   * boundary: the constitution may have changed since, and it is then known from what enacted it or
   * not at all.
   */
  synchronized void bootGuardrails(Optional<byte[]> script) {
    bootGuardrails(script, null);
  }

  /**
   * TRUST-constitution: as {@link #bootGuardrails(Optional)}, with the constitution's verbatim
   * anchor ({@code SnapshotGovStateLoader.decodeConstitution}): the snapshot arm seeds both halves
   * so the first export already carries the constitution the chain enacted, and a TRUST resume of
   * it restores the fresh-fold value. A null anchor is an anchorless boot (the hash-only path) and
   * exports nothing, exactly as before.
   */
  synchronized void bootGuardrails(Optional<byte[]> script, byte[] anchor) {
    EnactedChain chain = enactedChain;
    if (chain == null || !chain.asBuilt()) {
      return;
    }
    guardrails = new Guardrails(script);
    constitutionAnchor = anchor == null ? null : anchor.clone();
    enactedChain = new EnactedChain(chain.relation(), chain.version(), true, guardrails);
  }

  /**
   * The guardrails after {@code outcome} enacted its actions on top of the current ones: the script
   * of the last {@code NewConstitution} it enacted, resolved in {@code gov}, the state it was
   * tallied in. An enacted action that cannot be resolved there might have been a constitution, so
   * the guardrails are not known from it on — unless a later action of the same outcome resolves
   * to a constitution, whose re-derive then takes precedence (enactment order decides).
   */
  static Guardrails guardrailsAfter(Guardrails current, GovState gov, RatifyLoop.Outcome outcome) {
    return constitutionAfter(current, null, gov, outcome).guardrails();
  }

  /**
   * TRUST-constitution: the constitution (guardrails plus verbatim anchor) after {@code outcome}
   * enacted its actions on top of the current ones, with the same precedence {@link
   * #guardrailsAfter} documents: the last resolved {@code NewConstitution} wins, and an
   * unresolvable enacted action clears both halves until a later constitution re-establishes
   * them. A constitution enacted without an archived anchor leaves the hash known and the anchor
   * null — never a guessed one.
   */
  private record ConstitutionAfter(Guardrails guardrails, byte[] anchor) {}

  private static ConstitutionAfter constitutionAfter(
      Guardrails current, byte[] anchor, GovState gov, RatifyLoop.Outcome outcome) {
    Guardrails after = current;
    byte[] anchorAfter = anchor;
    for (GovActionId id : outcome.enactedIds()) {
      Optional<Governance.ProposalProcedure> proposal =
          gov == null ? Optional.empty() : gov.proposal(id);
      if (proposal.isEmpty()) {
        after = null;
        anchorAfter = null;
        continue;
      }
      if (proposal.get().action() instanceof Governance.GovAction.NewConstitution constitution) {
        after = new Guardrails(constitution.scriptHash());
        anchorAfter = constitution.anchor().map(RatifyMonitor::encodeAnchorOrNull).orElse(null);
      }
    }
    return new ConstitutionAfter(after, anchorAfter);
  }

  /**
   * The canonical CBOR bytes of {@code anchor} (upstream's {@code Anchor = [url, dataHash]}), or
   * null when it cannot be written. A failure here must never cost the boundary its hash: the
   * caller keeps the re-derived guardrails and drops only the anchor.
   */
  private static byte[] encodeAnchorOrNull(Cert.Anchor anchor) {
    try {
      return new CborWriter()
          .writeArrayHeader(2)
          .writeText(anchor.url())
          .writeBytes(anchor.hash())
          .toByteArray();
    } catch (RuntimeException unencodable) {
      return null;
    }
  }

  /**
   * Write {@link #relation} and publish it with the version of {@code pparams}, the parameter array
   * it belongs to ({@code null} or unreadable: version unknown). Caller holds this monitor's lock.
   */
  private void threadRelation(GovRelation enacted, byte[] pparams) {
    Optional<Governance.ProtocolVersion> version = Optional.empty();
    try {
      if (pparams != null) {
        version = Optional.of(Enact.protocolVersionOf(pparams));
      }
    } catch (RuntimeException unreadable) {
      // unknown: a reader then answers nothing from this chain
    }
    relation = enacted;
    enactedChain = new EnactedChain(enacted, version, false, guardrails);
  }

  /**
   * L-GOVPARAM: receives, per entering epoch, the {@code protocol_param_update} maps of the
   * ParameterChange actions the candidate enacts there (in enactment order). Default: nobody.
   */
  private BiConsumer<Long, List<byte[]>> enactedParameterUpdates = (epoch, updates) -> {};

  /**
   * L-GOVPARAM: install the sink for enacted {@code ParameterChange} updates. It is fed from {@link
   * #enactedIdsForEpoch} — the call the ledger tracker makes while crossing INTO the epoch, before
   * that epoch is visible to anyone reading the tracker — so a consumer keyed by entering epoch is
   * up to date before the first slot of the epoch is acted on.
   */
  public synchronized void setEnactedParameterUpdatesSink(BiConsumer<Long, List<byte[]>> sink) {
    this.enactedParameterUpdates = java.util.Objects.requireNonNull(sink, "sink");
  }

  /**
   * PARAM-RESTORE: told, on a rollback, the epoch of the point rolled back to. The governed-
   * parameter schedules drop the entries above it (boundaries the rollback undid); a re-crossing
   * enacts again. Called under this monitor's lock, so it must only update those schedules.
   */
  private java.util.function.LongConsumer rolledBackToEpoch = epoch -> {};

  /** Install the {@link #rolledBackToEpoch} hook; {@code null} restores the no-op default. */
  public synchronized void setRolledBackToEpochSink(java.util.function.LongConsumer sink) {
    this.rolledBackToEpoch = sink == null ? epoch -> {} : sink;
  }

  /** Test seam: the installed rollback hook, so a boot harness can pin what the boot wired. */
  synchronized java.util.function.LongConsumer rolledBackToEpochSinkForTesting() {
    return rolledBackToEpoch;
  }

  /** Test seam: the installed enacted-updates sink, so a boot harness can pin the wiring. */
  synchronized BiConsumer<Long, List<byte[]>> enactedParameterUpdatesSinkForTesting() {
    return enactedParameterUpdates;
  }

  /**
   * B1 (shadow only): told the protocol version of each candidate the monitor delivers to its enact
   * consumer, with the same epoch that consumer receives (the ENTERING epoch). Nobody by default. A
   * throw is swallowed: the shadow must never cost the boundary its enactment.
   */
  private BiConsumer<Long, Governance.ProtocolVersion> enactedVersion = (epoch, version) -> {};

  /** Install the {@link #enactedVersion} tap; {@code null} restores the no-op default. */
  public synchronized void setEnactedVersionSink(
      BiConsumer<Long, Governance.ProtocolVersion> sink) {
    this.enactedVersion = sink == null ? (epoch, version) -> {} : sink;
  }

  /**
   * What one tallied boundary decided, for the RATIFY-enact shadow ({@link RatifyEnactShadow}). A
   * value of copies: nothing in it is shared with the monitor.
   *
   * @param epoch the entered epoch (the one {@code pparams} are in force for)
   * @param slot the slot of the block that crossed the boundary
   * @param pparams the full enacted parameter array, the one {@code -Dcardano.bean.ratify.enact}
   *     hands the served state, the validator and the mempool
   * @param enacted the action ids enacted at this boundary, in enactment order
   * @param expired the action ids that expired at this boundary
   * @param relation the enacted-action roots after this boundary
   * @param guardrails the constitution's guardrails after this boundary, null when not known
   * @param committee the committee in force after this boundary, null when nothing tracks one
   * @param treasury the treasury the freeze of this epoch holds (after the boundary's withdrawals),
   *     or {@link GovernanceEnactment#UNBOUNDED_TREASURY} when not known
   * @param served the served parameter array right after the enact sink ran, null when there is no
   *     served state (from-genesis)
   */
  record ShadowBoundary(
      long epoch,
      long slot,
      byte[] pparams,
      List<GovActionId> enacted,
      List<GovActionId> expired,
      GovRelation relation,
      Guardrails guardrails,
      CommitteeMembership committee,
      long treasury,
      byte[] served) {}

  /**
   * Taps for the RATIFY-enact shadow. Called with this monitor's lock held on the follow thread, so
   * an implementation must only copy and enqueue. A throw is swallowed.
   */
  interface ShadowTap {
    /** A boundary was tallied and its candidate delivered to the enact consumer. */
    void boundary(ShadowBoundary boundary);

    /** The boundary into {@code epoch} enacted nothing because its tally was skipped. */
    void skipped(long epoch, long slot);

    /** A rollback lowered the entered epoch to {@code epoch}. */
    void rolledBack(long epoch);

    /** Every block this monitor was handed, after it handled it. */
    void block(LedgerPoint point, byte[] rawBlock);
  }

  private ShadowTap shadowTap;

  /** Install the shadow tap; {@code null} removes it. */
  synchronized void setShadowTap(ShadowTap tap) {
    this.shadowTap = tap;
  }

  /** The served parameter array the shadow compares with; null when there is none. */
  private Supplier<byte[]> shadowServed = () -> null;

  /** Where {@link ShadowBoundary#served} is read from; {@code null} means none. */
  synchronized void setShadowServed(Supplier<byte[]> served) {
    this.shadowServed = served == null ? () -> null : served;
  }

  private void tapBoundary(long epoch, LedgerPoint point, RatifyLoop.Outcome outcome) {
    ShadowTap tap = shadowTap;
    if (tap == null) {
      return;
    }
    try {
      PulserFreeze stored = rememberedFreeze(epoch);
      long treasury =
          stored == null || stored.inputs() == null
              ? GovernanceEnactment.UNBOUNDED_TREASURY
              : stored.inputs().treasury();
      byte[] served = shadowServed.get();
      tap.boundary(
          new ShadowBoundary(
              epoch,
              point.slot(),
              outcome.pparams() == null ? null : outcome.pparams().clone(),
              List.copyOf(outcome.enactedIds()),
              List.copyOf(outcome.expiredIds()),
              outcome.enacted(),
              guardrails,
              stored == null ? null : stored.committee(),
              treasury,
              served == null ? null : served.clone()));
    } catch (VirtualMachineError fatal) {
      throw fatal;
    } catch (Throwable shadowOnly) {
      LOG.log(
          System.Logger.Level.DEBUG, "RATIFY-monitor: shadow boundary tap failed: " + shadowOnly);
    }
  }

  private void tapSkipped(long epoch, LedgerPoint point) {
    ShadowTap tap = shadowTap;
    if (tap != null) {
      try {
        tap.skipped(epoch, point.slot());
      } catch (VirtualMachineError fatal) {
        throw fatal;
      } catch (Throwable shadowOnly) {
        // shadow only
      }
    }
  }

  /** WS48: the committee each freeze records; {@code null} when nothing tracks one. */
  private Supplier<CommitteeMembership> committee = () -> null;

  /** WS48: where an installed sidecar's committee goes. */
  private Consumer<CommitteeMembership> restoreCommittee = restored -> {};

  /**
   * WS49: the committee hot keys as the live fold holds them right now. Read only at the pre-block
   * capture ({@link #captureGovernanceBeforeCrossingBlock}), never at {@link #postEnact} time — see
   * {@link #preBlockCommitteeHotKeys}.
   */
  private Supplier<Map<Credential, Optional<Credential>>> liveCommitteeHotKeys = Map::of;

  /** WS49: {@code committee_min_size}, for {@link GovernanceBoot#committeeStateFrom}. */
  private long committeeMinSize;

  /**
   * CON12-1: {@code committeeMinSize} (index 24 of the Conway {@code PParams} CBOR array, compared
   * as unsigned {@code Word64}) from the parameter array in force ({@code cardano-ledger} {@code
   * Conway/Governance/Internal.hs:439,467}). Falls back to {@code fallback} (the boot scalar) when
   * {@code pp} is null, empty, shorter than 25 elements, or not a CBOR array.
   */
  static long committeeMinSizeOf(byte[] pp, long fallback) {
    if (pp == null || pp.length == 0) {
      return fallback;
    }
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(pp));
      long arity = r.readArrayHeader();
      if (arity >= 0 && arity <= 24) {
        return fallback;
      }
      for (int i = 0; i < 24; i++) {
        r.skipValue();
      }
      return r.readUInt();
    } catch (RuntimeException unreadable) {
      return fallback;
    }
  }

  /**
   * CON12-1: {@code state} with its health re-derived against {@code effectiveMinSize} (the bound
   * in force, not the boot scalar): healthy iff elected and the active seat count meets the bound
   * as an unsigned {@code Word64} comparison.
   */
  private static GovernanceEnactment.CommitteeState healthyAgainst(
      GovernanceEnactment.CommitteeState state, long effectiveMinSize) {
    if (state == null) {
      return null;
    }
    long active = 0;
    for (GovernanceEnactment.CommitteeMember seat : state.members()) {
      if (seat.active()) {
        active++;
      }
    }
    boolean healthy = state.elected() && Long.compareUnsigned(active, effectiveMinSize) >= 0;
    return healthy == state.healthy()
        ? state
        : new GovernanceEnactment.CommitteeState(
            state.members(), state.quorum(), state.elected(), healthy);
  }

  /**
   * WS57 L1: the committee hot-key prune {@link #applyBlock} must still run on a boundary whose
   * {@code onOutcome} it skips (a missing prior pulser, or a tally throw) — upstream's committee
   * intersect (cardano-ledger {@code a8202cd7f3} {@code Conway/Rules/Epoch.hs:345-347}, {@code
   * updateCommitteeState} at {@code :423-427}) runs at EVERY boundary, not only one whose RATIFY
   * tally happens to succeed. It needs only the CURRENT committee (unaffected by a skipped tally,
   * since nothing enacted this boundary changes it), never the outcome {@code onOutcome}'s other
   * half ({@code pruneRatified}) needs — so it is safe to run independently. Default no-op.
   */
  private Consumer<LedgerPoint> pruneCommitteeHotKeysOnSkip = point -> {};

  /**
   * WS57 L1: install the hook {@link #applyBlock} calls on a boundary whose {@code onOutcome} it
   * skips, so the committee hot-key map stays in step with the live committee even when a boundary
   * enacts nothing. {@code null} restores the no-op default.
   */
  synchronized void setPruneCommitteeHotKeysOnSkip(Consumer<LedgerPoint> hook) {
    this.pruneCommitteeHotKeysOnSkip = hook != null ? hook : point -> {};
  }

  /**
   * #6379: the stake-pool key hashes Dijkstra POOLREAP retired at the boundary {@link #applyBlock}
   * is deciding — the ids {@link #freezePrunedProposals} must also drop from the stored freeze's
   * governance, matching {@code LedgerAccountingGovernanceState.complete} and the live tracker's
   * own drop. Read under this monitor's lock at the boundary (σ has ticked by then) and snapshotted
   * into the pending prune, so a retry on a later block prunes with the boundary's own ids. Default
   * empty (no generation retired a pool at this boundary). {@code null} restores the default.
   */
  private java.util.function.Supplier<java.util.Collection<byte[]>> retiredPoolIdsAtBoundary =
      java.util.List::of;

  synchronized void setRetiredPoolIdsAtBoundary(
      java.util.function.Supplier<java.util.Collection<byte[]>> source) {
    this.retiredPoolIdsAtBoundary = source != null ? source : java.util.List::of;
  }

  /** A deep-copied snapshot of {@link #retiredPoolIdsAtBoundary}'s current ids. */
  private java.util.List<byte[]> retiredPoolIdsAtBoundarySnapshot() {
    java.util.Collection<byte[]> ids;
    try {
      ids = retiredPoolIdsAtBoundary.get();
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "RATIFY-monitor: retired-pool ids at the boundary not read: " + e);
      return java.util.List.of();
    }
    if (ids == null || ids.isEmpty()) {
      return java.util.List.of();
    }
    java.util.List<byte[]> copy = new java.util.ArrayList<>(ids.size());
    for (byte[] id : ids) {
      if (id != null) {
        copy.add(id.clone());
      }
    }
    return java.util.List.copyOf(copy);
  }

  /**
   * NDC-B18 fix4: the sink told, lock-free for the reader, which epoch the monitor has entered. See
   * {@link #setEnteredEpochSink}.
   */
  private java.util.function.LongConsumer enteredEpochSink = epoch -> {};

  /**
   * NDC-B18 fix4: install the sink that learns the epoch this monitor has entered, i.e. whose
   * boundary work ({@code onOutcome}: adopt the enacted committee, prune the committee hot keys) is
   * done. The committee view of a ledger point past that epoch is not yet a committee state (see
   * {@code CommitteeStateSource}); the sink is called under this monitor's lock at the END of the
   * boundary work, and on a rollback that lowers the epoch. It must only publish (a volatile
   * write): it runs inside {@link #applyBlock}. {@code null} restores the no-op default.
   */
  synchronized void setEnteredEpochSink(java.util.function.LongConsumer sink) {
    this.enteredEpochSink = sink != null ? sink : epoch -> {};
  }

  /**
   * NDC fix5 (L2/R4): how the monitor entered an epoch, for the committee seam. A boundary that
   * skipped its tally (a missing prior pulser, or a tally that threw) did not apply that boundary's
   * enactments, so the committee, the proposal set and the roots may differ from the chain's from
   * that epoch on; the seam then answers FALLBACK for those points until a tallied boundary or a
   * sidecar. Called under this monitor's lock; it must only publish (volatile writes).
   */
  interface BoundarySink {
    /** The boundary into {@code epoch} skipped its tally. Called BEFORE the entered epoch. */
    void skipped(long epoch);

    /** The boundary into {@code epoch} was tallied (or restored from a sidecar). */
    void tallied(long epoch);

    /** A rollback lowered the entered epoch to {@code epoch}: the re-crossing re-decides. */
    void rolledBack(long epoch);
  }

  private BoundarySink boundarySink = null;

  /** NDC fix5 (L2/R4): install the sink that learns how each epoch was entered; null removes it. */
  synchronized void setBoundarySink(BoundarySink sink) {
    this.boundarySink = sink;
  }

  /**
   * G1 follow-up M1: the first epoch whose boundary this monitor skipped (a missing prior pulser, a
   * tally that threw) or whose enactment it abandoned, and no later tallied boundary (or sidecar),
   * nor a rollback below it, has repaired; {@code Long.MAX_VALUE} when none. From there the network
   * may have enacted what this chain does not show, and every consumer of its version is written by
   * this monitor alone (on a from-genesis boot the version holder, the chain and the mempool's
   * major), so their agreement proves nothing. The semantics of {@code LiveCommittee}'s stale mark.
   * Volatile: read lock-free under the mempool's monitor ({@link #enactedChainStale}).
   */
  private volatile long chainStaleFromEpoch = Long.MAX_VALUE;

  /**
   * M1: whether the enacted chain may be behind the network's: a boundary since was skipped or its
   * enactment abandoned, and none has repaired it. Lock-free.
   */
  boolean enactedChainStale() {
    return chainStaleFromEpoch != Long.MAX_VALUE;
  }

  /**
   * M1: the first stale epoch ({@link #chainStaleFromEpoch}), or -1 when the chain is not stale.
   */
  long enactedChainStaleFromEpoch() {
    long from = chainStaleFromEpoch;
    return from == Long.MAX_VALUE ? -1L : from;
  }

  /**
   * R2: the status line of this monitor's health, one per boundary it enters (and on an abandoned
   * enactment). While the chain is stale the node refuses, at admission and at the forge, every
   * HardForkInitiation (the hard-fork base is unknown) and every chained proposal whose parent it
   * does not hold tabled (the enacted roots are withheld); the line says so, and how to recover, so
   * an operator sees why governance transactions stop being carried.
   */
  String healthLine(long epoch, String entry) {
    long from = enactedChainStaleFromEpoch();
    return from < 0
        ? String.format(
            java.util.Locale.ROOT,
            "⚖️  RATIFY-monitor health epoch %d (%s): enacted chain current; missing-pulser epochs"
                + " %d, skipped enactments %d",
            epoch,
            entry,
            missingPulserEpochs,
            skippedEnactments)
        : String.format(
            java.util.Locale.ROOT,
            "⚖️  RATIFY-monitor health epoch %d (%s): enacted chain STALE since epoch %d — the"
                + " hard-fork base and the enacted roots are unknown, so the mempool and the forge"
                + " refuse every HardForkInitiation and every chained proposal whose parent they"
                + " do not hold tabled, until a tallied boundary, a rollback below it, a restart"
                + " from a sidecar checkpoint or a refold; missing-pulser epochs %d, skipped"
                + " enactments %d",
            epoch,
            entry,
            from,
            missingPulserEpochs,
            skippedEnactments);
  }

  private void logHealth(long epoch, String entry) {
    LOG.log(
        enactedChainStale() ? System.Logger.Level.WARNING : System.Logger.Level.INFO,
        healthLine(epoch, entry));
  }

  /**
   * R2: the Prometheus text of this monitor's health, read lock-free (volatile fields only), so a
   * scrape never waits on a boundary fold.
   */
  String healthPrometheus() {
    long from = enactedChainStaleFromEpoch();
    return "# HELP bean_ratify_monitor_chain_stale 1 while the RATIFY monitor's enacted chain may"
        + " be behind the network's (a skipped or abandoned boundary not yet repaired): the"
        + " hard-fork base and the enacted roots are unknown, and every HardForkInitiation and"
        + " every chained proposal whose parent is not tabled is refused at admission and at the"
        + " forge.\n"
        + "# TYPE bean_ratify_monitor_chain_stale gauge\n"
        + "bean_ratify_monitor_chain_stale "
        + (from < 0 ? 0 : 1)
        + "\n# HELP bean_ratify_monitor_chain_stale_from_epoch The first stale epoch, -1 when"
        + " the chain is current.\n"
        + "# TYPE bean_ratify_monitor_chain_stale_from_epoch gauge\n"
        + "bean_ratify_monitor_chain_stale_from_epoch "
        + from
        + "\n# HELP bean_ratify_monitor_missing_pulser_epochs_total Boundaries that enacted"
        + " nothing because no pulser was frozen for the epoch before (persists until a restart"
        + " from a sidecar checkpoint or a refold).\n"
        + "# TYPE bean_ratify_monitor_missing_pulser_epochs_total counter\n"
        + "bean_ratify_monitor_missing_pulser_epochs_total "
        + missingPulserEpochs
        + "\n# HELP bean_ratify_monitor_skipped_enactments_total Boundaries whose tally threw,"
        + " and enactments abandoned after every retry.\n"
        + "# TYPE bean_ratify_monitor_skipped_enactments_total counter\n"
        + "bean_ratify_monitor_skipped_enactments_total "
        + skippedEnactments
        + "\n";
  }

  /** R2: the previous registration, so a second boot in one JVM (a test) does not double it. */
  private static com.zw3rk.bean.node.perf.MetricsSections.Registration healthRegistration;

  /** R2: export {@link #healthPrometheus} of {@code monitor}; a no-op without one. */
  static synchronized void exportHealth(RatifyMonitor monitor) {
    if (monitor == null) {
      return;
    }
    if (healthRegistration != null) {
      healthRegistration.close();
    }
    healthRegistration =
        com.zw3rk.bean.node.perf.MetricsSections.shared()
            .register("ratify-monitor", monitor::healthPrometheus);
  }

  /** How {@link #enterEpoch(long, Entry)} was reached. */
  private enum Entry {
    TALLIED,
    SKIPPED,
    ROLLED_BACK
  }

  /**
   * The one writer of {@link #lastMonitoredEpoch}: records it and tells the sinks. The order is the
   * contract of the seam: a skip is announced BEFORE the epoch is published as entered, so no
   * reader sees the epoch entered without also seeing it stale; a tally or rollback clears the
   * stale mark before the epoch is published.
   */
  private void enterEpoch(long epoch, Entry how) {
    switch (how) {
      case SKIPPED -> chainStaleFromEpoch = Math.min(chainStaleFromEpoch, epoch);
      case TALLIED -> {
        if (epoch >= chainStaleFromEpoch) {
          chainStaleFromEpoch = Long.MAX_VALUE;
        }
      }
      case ROLLED_BACK -> {
        if (epoch < chainStaleFromEpoch) {
          chainStaleFromEpoch = Long.MAX_VALUE;
        }
      }
    }
    logHealth(epoch, how.name().toLowerCase(java.util.Locale.ROOT));
    lastMonitoredEpoch = epoch;
    BoundarySink sink = boundarySink;
    if (sink != null) {
      switch (how) {
        case SKIPPED -> sink.skipped(epoch);
        case TALLIED -> sink.tallied(epoch);
        case ROLLED_BACK -> sink.rolledBack(epoch);
      }
    }
    enteredEpochSink.accept(epoch);
  }

  /**
   * WS58: where the parameter array this monitor ratifies against ({@link #currentPParams}) is put
   * back when a rollback crosses a boundary. The from-genesis seed's holder; a no-op on a snapshot
   * boot, whose served pparams this monitor does not own.
   */
  private Consumer<byte[]> restorePParams = pp -> {};

  /**
   * WS58: what one boundary this monitor applied changed outside its freezes — the enacted
   * relation, the tracked committee and the parameter array — as they were before that boundary's
   * block, so a rollback to a point before the block restores them. Upstream they are fields of the
   * epoch state the boundary produced (cardano-ledger {@code a8202cd7f3}, {@code
   * Conway/Rules/Epoch.hs:322-329}: {@code cgsCommittee}, {@code cgsCurPParams}, and the enact
   * state's previous-action ids), and a rollback restores the whole state from before the boundary.
   */
  private record BoundaryUndo(
      long slot,
      GovRelation relation,
      CommitteeMembership committee,
      byte[] pparams,
      // WS59 item 2: currentGovActionLifetime as it was immediately before this boundary — always
      // captured (unlike pparams/committee, which may be unreadable). WS68: the pre-block capture
      // may already have adopted the boundary's lifetime; rememberBoundary then takes the value it
      // staged (stagedLifetime) instead of the current one.
      long priorGovActionLifetime,
      // currentDRepActivity as it was immediately before this boundary, kept like the lifetime.
      long priorDRepActivity,
      // NDC-3/NDC-4: the constitution's guardrails as they were before this boundary (null: not
      // known).
      Guardrails guardrails,
      // TRUST-constitution: the constitution's verbatim anchor as it was before this boundary
      // (null: not known), restored in lockstep with the guardrails.
      byte[] constitutionAnchor) {}

  /**
   * WS58: the newest boundaries first-applied, oldest first. A rollback of at most k blocks crosses
   * at most one boundary on every network bean follows (k = 108 against 21,600-slot epochs on
   * magic-164, 432 against 86,400 on preview, 2160 against 432,000 on preprod and mainnet), and the
   * freezes this monitor keeps cover only two epochs anyway, so a few entries suffice.
   */
  private final java.util.ArrayDeque<BoundaryUndo> boundaryUndos = new java.util.ArrayDeque<>();

  private static final int MAX_BOUNDARY_UNDOS = 4;

  /** WS58: the slot of the newest boundary evicted from {@link #boundaryUndos}. */
  private long evictedBoundarySlot = Long.MIN_VALUE;

  /**
   * WS58: hand this monitor the way to put its parameter array back ({@link #currentPParams}'s
   * holder) when a rollback crosses a boundary it applied.
   */
  synchronized void trackParameters(Consumer<byte[]> restore) {
    this.restorePParams = java.util.Objects.requireNonNull(restore, "restore");
  }

  /**
   * WS59 item 3: with {@code -Dcardano.bean.ratify.enact}, the served pparams (N2C {@code
   * GetCurrentPParams}), the block validator and the mempool are consensus-visible consumers of
   * {@code enact} (the forward sink {@link GovernanceBoot#buildRatifyMonitor} passes to {@link
   * #pointAware}) — but {@link #rollbackTo} only ever put back {@link #currentPParams}'s OWN holder
   * ({@link #trackParameters}), which on a snapshot boot is the from-genesis seed's holder, a no-op
   * (the comment there already says the served pparams are not the monitor's to restore). So a
   * rollback across a boundary those three consumers applied left them on the POST-boundary values:
   * a fork to a different branch was then validated/served/admitted under parameters the network
   * never put in force on it. Default no-op (e.g. a boot with no enact sink, or a unit test that
   * does not wire one).
   */
  private BiConsumer<Long, byte[]> restoreConsensusParams = (epoch, pp) -> {};

  /**
   * WS59 item 3: hand this monitor the SAME sink {@code enact} feeds forward (served pparams +
   * block validator + mempool, without the reward-parameter staging — see {@link
   * GovernanceBoot#buildRatifyMonitor}'s {@code consensusParamsSink}), so a rollback across a
   * boundary it applied re-delivers the PRE-boundary array to those consumers too.
   */
  synchronized void trackConsensusParams(BiConsumer<Long, byte[]> restore) {
    this.restoreConsensusParams = java.util.Objects.requireNonNull(restore, "restore");
  }

  /**
   * WS59 item 2: the govActionLifetime {@link GovernanceTracker} reads (via {@link
   * #currentGovActionLifetime}) — the governance twin of {@code LedgerState.govActionLifetime},
   * kept current by {@link #applyBlock} from the SAME candidate pparams array {@code enact} is
   * handed, independent of {@code -Dcardano.bean.ratify.enact} (like the deposit return, this
   * follows the monitor's enacted chain on every boot). {@code -1} until {@link
   * #seedGovActionLifetime} is called.
   */
  private long currentGovActionLifetime = -1;

  /**
   * WS59 item 2: seed the govActionLifetime {@link GovernanceTracker} starts from — the same base
   * value its own supplier would otherwise read (the served pparams, or the from-genesis holder;
   * see {@code GovernanceBoot#buildRatifyMonitor}). Call before any block.
   */
  public synchronized void seedGovActionLifetime(long lifetime) {
    this.currentGovActionLifetime = lifetime;
  }

  /**
   * WS59 item 2: the govActionLifetime this monitor's OWN enacted chain currently has in force —
   * read here, not from the served pparams, because those stay behind {@code
   * -Dcardano.bean.ratify.enact} on a snapshot boot (only the flag-gated enact sink writes them).
   */
  public synchronized long currentGovActionLifetime() {
    return currentGovActionLifetime;
  }

  /**
   * The {@code dRepActivity} parameter this monitor's own enacted chain has in force: what the
   * governance fold sets a DRep's expiry from at a registration, an update and a vote (cardano-
   * ledger {@code a8202cd7f3} {@code Conway/Rules/GovCert.hs:294-306}, {@code Conway/Rules/
   * Certs.hs:281-300}). Kept exactly like {@link #currentGovActionLifetime}: seeded from the same
   * base pparams, adopted before the governance fold of a boundary block ({@link
   * #adoptLifetimeBeforeFold}), independent of {@code -Dcardano.bean.ratify.enact}, and put back
   * when a rollback crosses the boundary. {@code -1} until {@link #seedDRepActivity} is called.
   */
  private long currentDRepActivity = -1;

  /** Seed the {@code dRepActivity} the governance fold starts from. Call before any block. */
  public synchronized void seedDRepActivity(long dRepActivity) {
    this.currentDRepActivity = dRepActivity;
  }

  /** The {@code dRepActivity} in force on this monitor's enacted chain, or -1 when unseeded. */
  public synchronized long currentDRepActivity() {
    return currentDRepActivity;
  }

  /**
   * Told when the boundary this monitor is about to cross counts a dormant epoch: it leaves no
   * proposal to vote on. The production wiring hands it to {@code
   * GovernanceTracker.countDormantEpoch}. Default: nobody.
   */
  private Runnable onDormantEpoch = () -> {};

  /** Install the receiver of {@link #onDormantEpoch}; {@code null} restores the no-op. */
  synchronized void setOnDormantEpoch(Runnable hook) {
    this.onDormantEpoch = hook != null ? hook : () -> {};
  }

  /**
   * What each pulser reads from the ledger beside the stake: the tabled proposals' deposits per
   * return account, each account's pool, each pool's reward account ({@link
   * LiveRatifyInputs.PulserLedger}). Read in {@link #assemble}, i.e. when the stake is: after σ's
   * epoch tick and before the block that opens the epoch ({@link #refreshFreezeStake}). {@link
   * LiveRatifyInputs.PulserLedger#NONE} until {@link #trackLedger} installs σ's view; a monitor
   * without one counts no deposit as stake and every silent pool as No.
   */
  private LiveRatifyInputs.PulserLedger ledger = LiveRatifyInputs.PulserLedger.NONE;

  /** Install the ledger view the pulser freezes with its stake. Call before any block. */
  synchronized void trackLedger(LiveRatifyInputs.PulserLedger view) {
    this.ledger = java.util.Objects.requireNonNull(view, "view");
  }

  /**
   * WS68: the lifetime in force before the boundary into {@code epoch}, staged when {@link
   * #adoptLifetimeBeforeFold} adopted that boundary's lifetime ahead of its block. {@link
   * #rememberBoundary} records it in the boundary's undo (the current value is already the adopted
   * one by then); {@link #rollbackTo} restores it when no {@link #applyBlock} consumed it.
   */
  private record StagedLifetime(long epoch, long prior, long priorDRepActivity) {}

  private StagedLifetime stagedLifetime;

  /**
   * WS68: put the lifetime the boundary into {@code epoch} installs in force BEFORE governance
   * folds that boundary's block. Upstream applies a block to the ticked state: TICK, whose EPOCH
   * installs {@code nextEpochPParams}, runs before BBODY, and GOV reads {@code govActionLifetime}
   * from the ticked pparams (cardano-ledger {@code a8202cd7f3} {@code Shelley/Rules/Chain.hs:343,
   * 348,371-372}; {@code Conway/Rules/Epoch.hs:327}, {@code Dijkstra/Rules/Epoch.hs:187}; {@code
   * Conway/Rules/Gov.hs:416-417,562-563}). The follow composite folds governance before σ and
   * before this monitor's {@link #applyBlock}, so without this a proposal in the crossing block got
   * the previous epoch's lifetime.
   *
   * <p>The array comes from {@link #decidedPParamsForEpoch}, which reads the snapshot outcome or
   * tallies {@code freeze(epoch - 1)} and stores nothing — never from {@link #candidateForEpoch},
   * whose first ask stores {@code freeze(epoch)} from inputs that are only right after σ's tick
   * (WS59's reverted attempt). With {@code freeze(epoch - 1)} present, {@link #candidateForEpoch}
   * tallies the same freeze with the same call, and nothing writes that freeze before σ's tick
   * asks, so the value equals the one {@link #applyBlock} adopts later. Without a prediction (no
   * prior freeze) nothing is adopted here and {@link #applyBlock} stays the only adopter.
   *
   * <p>Only for a block {@link #applyBlock} will treat as a boundary (its own test; nothing between
   * the capture and it changes {@link #lastMonitoredEpoch}).
   */
  private void adoptLifetimeBeforeFold(long epoch, Optional<RatifyLoop.Outcome> decided) {
    if (epoch < firstEpoch || epoch <= lastMonitoredEpoch) {
      return;
    }
    stagedLifetime = new StagedLifetime(epoch, currentGovActionLifetime, currentDRepActivity);
    decided
        .map(RatifyLoop.Outcome::pparams)
        .ifPresent(
            pp -> {
              lifetimeOf(pp).ifPresent(lifetime -> currentGovActionLifetime = lifetime);
              // dRepActivity is in force for the boundary block's transactions the same way.
              dRepActivityOf(pp).ifPresent(activity -> currentDRepActivity = activity);
            });
  }

  /**
   * Count the dormant epoch of the boundary into {@code epoch}, before governance folds that
   * boundary's block. Upstream EPOCH adds one to {@code vsNumDormantEpochs} when the proposals it
   * keeps hold none with {@code eNo <= gasExpiresAfter} (cardano-ledger {@code a8202cd7f3} {@code
   * Conway/Rules/Epoch.hs:199-205}, at {@code :345}, on the proposals {@code
   * proposalsApplyEnactment} returns at {@code :318-319}), and EPOCH runs before the block's
   * transactions: a proposal in that block adds the counter, this boundary included, to every
   * DRep's expiry ({@code Conway/Rules/Certs.hs:317-338}).
   *
   * <p>{@code gov} is the governance captured before the block; {@code decided} is what the
   * boundary enacts and expires, the same answer {@link #applyBlock} prunes with later ({@link
   * #decidedOutcomeForEpoch}). With no answer (no pulser frozen for {@code epoch - 1}, or a tally
   * that throws) the boundary removes nothing, as {@link #applyBlock} then prunes nothing.
   *
   * <p>Only for a block {@link #applyBlock} will treat as a boundary, like {@link
   * #adoptLifetimeBeforeFold}.
   */
  private void countDormantEpochBeforeFold(
      long epoch, GovState gov, Inputs base, Optional<RatifyLoop.Outcome> decided) {
    if (epoch < firstEpoch || epoch <= lastMonitoredEpoch || gov == null) {
      return;
    }
    try {
      Set<GovActionId> removed =
          decided.isPresent()
              ? gov.idsRemovedByEnactment(
                  decided.orElseThrow().enactedIds(), decided.orElseThrow().expiredIds())
              : Set.of();
      List<Long> kept = new ArrayList<>();
      for (GovActionId id : gov.tabledProposals().keySet()) {
        if (!removed.contains(id)) {
          kept.add(
              gov.proposalMeta(id)
                  .map(GovState.ProposalMeta::expiresAfter)
                  .orElseGet(() -> base.expiresAfter().applyAsLong(id)));
        }
      }
      if (com.zw3rk.bean.ledger.conway.DRepActivity.boundaryIsDormant(epoch, kept)) {
        onDormantEpoch.run();
      }
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "RATIFY-monitor: dormant-epoch count for epoch " + epoch + " skipped: " + e);
    }
  }

  /** The {@code dRepActivity} of a full pparams array, or empty when it is unreadable. */
  private static OptionalLong dRepActivityOf(byte[] pparams) {
    try {
      if (pparams == null || pparams.length == 0) {
        return OptionalLong.empty();
      }
      Long activity =
          com.zw3rk.bean.ledger.conway.PParamsScalars.decode(pparams)
              .scalars()
              .get("dRepActivity");
      return activity == null || activity < 0 ? OptionalLong.empty() : OptionalLong.of(activity);
    } catch (RuntimeException unreadable) {
      return OptionalLong.empty();
    }
  }

  /** The govActionLifetime of a full pparams array, or empty when it is unreadable. */
  private static OptionalLong lifetimeOf(byte[] pparams) {
    try {
      long lifetime = SnapshotLoader.loadGovActionLifetime(pparams);
      return lifetime >= 0 ? OptionalLong.of(lifetime) : OptionalLong.empty();
    } catch (RuntimeException unreadable) {
      return OptionalLong.empty();
    }
  }

  /**
   * WS59 item 2: adopt {@code pparams}' OWN govActionLifetime field (key 26) — the boundary's
   * resulting array, already computed by {@link #candidateForEpoch} for this SAME {@link
   * #applyBlock} call, so this reads it rather than asking again (a second, avoidable ask that
   * {@link #candidateForEpoch}'s own retargeted freeze would answer differently — see the class
   * that broke on WS59's first attempt). Unreadable pparams (e.g. the monitor-only floor, {@code
   * new byte[0]}, before anything is enacted) leaves the tracker unchanged. WS68: usually {@link
   * #adoptLifetimeBeforeFold} has already adopted the same value before governance's fold.
   */
  private void adoptGovActionLifetime(long epoch, byte[] pparams) {
    dRepActivityOf(pparams).ifPresent(activity -> currentDRepActivity = activity);
    try {
      long lifetime = SnapshotLoader.loadGovActionLifetime(pparams);
      if (lifetime >= 0) {
        currentGovActionLifetime = lifetime;
      }
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "RATIFY-monitor: candidate pparams for epoch "
              + epoch
              + " carry no readable govActionLifetime; governance keeps its lifetime: "
              + e);
    }
  }

  /**
   * N21: the parameter array as it stood before the block that opens {@code epoch} was handed to
   * any sink, read at the pre-block capture ({@link #captureGovernanceBeforeCrossingBlock}). {@link
   * #rememberBoundary} records this one. This monitor is the last sink of the follow composite, and
   * on a snapshot boot the one-shot {@code GovernanceEnactor} ahead of it writes the first
   * boundary's array into the served pparams this monitor reads, so a read at {@link #applyBlock}
   * returned the array the boundary puts in force, and the undo re-delivered that.
   */
  private record PreBlockPParams(long epoch, byte[] pparams) {}

  private PreBlockPParams preBlockPParams;

  /** N21: read {@link #preBlockPParams} for {@code epoch}; an unreadable array records none. */
  private void capturePParamsBeforeBlock(long epoch) {
    byte[] pp;
    try {
      pp = currentPParams.get();
    } catch (RuntimeException e) {
      pp = null;
    }
    preBlockPParams = pp == null ? null : new PreBlockPParams(epoch, pp.clone());
  }

  /** WS58: remember the state a boundary block is about to change. */
  private void rememberBoundary(LedgerPoint point) {
    byte[] pp;
    PreBlockPParams captured = preBlockPParams;
    preBlockPParams = null;
    if (captured != null && captured.epoch() == epochs.epochOf(point.slot())) {
      pp = captured.pparams(); // N21: from before any sink saw this block
    } else {
      // No pre-block capture for this block (a caller that drives this monitor directly).
      try {
        pp = currentPParams.get();
      } catch (RuntimeException e) {
        pp = null;
      }
    }
    // WS68: the pre-block capture may already have adopted this boundary's lifetime; record the
    // one from before it.
    long priorLifetime = currentGovActionLifetime;
    long priorDRepActivity = currentDRepActivity;
    if (stagedLifetime != null && stagedLifetime.epoch() == epochs.epochOf(point.slot())) {
      priorLifetime = stagedLifetime.prior();
      priorDRepActivity = stagedLifetime.priorDRepActivity();
    }
    stagedLifetime = null;
    boundaryUndos.addLast(
        new BoundaryUndo(
            point.slot(),
            relation,
            currentCommittee(),
            pp == null ? null : pp.clone(),
            priorLifetime,
            priorDRepActivity,
            guardrails,
            constitutionAnchor == null ? null : constitutionAnchor.clone()));
    while (boundaryUndos.size() > MAX_BOUNDARY_UNDOS) {
      evictedBoundarySlot = boundaryUndos.removeFirst().slot();
    }
  }

  /**
   * AD30 / SEC-F-2: fail closed BEFORE mutating any state — including the governed-schedule rollback
   * hook, which {@link #rollbackTo} used to fire first. A rollback older than the oldest remembered
   * boundary cannot be undone correctly: popping the undos first (or discarding the schedules'
   * epochs) and only complaining after would leave the monitor half-reverted while the caller
   * believes the rollback completed.
   */
  private void requireRollbackWithinMemory(LedgerPoint point) {
    if (point.slot() < evictedBoundarySlot) {
      LOG.log(
          System.Logger.Level.ERROR,
          "RATIFY-monitor: rollback to slot "
              + point.slot()
              + " is older than the oldest boundary it remembers; the committee, the parameters and"
              + " the enacted relation keep later values");
      throw new IllegalStateException(
          "RATIFY-monitor: rollback to slot "
              + point.slot()
              + " precedes the oldest remembered boundary (slot "
              + evictedBoundarySlot
              + ") — refusing a partial undo");
    }
  }

  /** WS58: undo every remembered boundary whose block is newer than {@code point}, newest first. */
  private void undoBoundariesAfter(LedgerPoint point) {
    requireRollbackWithinMemory(point);
    while (!boundaryUndos.isEmpty() && boundaryUndos.peekLast().slot() > point.slot()) {
      BoundaryUndo u = boundaryUndos.removeLast();
      guardrails = u.guardrails();
      constitutionAnchor = u.constitutionAnchor();
      threadRelation(u.relation(), u.pparams());
      if (u.committee() != null) {
        restoreCommittee.accept(u.committee());
      }
      if (u.pparams() != null) {
        restorePParams.accept(u.pparams().clone());
        // WS59 item 3: re-deliver the pre-boundary array to the served/validator/mempool consumers
        // too, keyed by the epoch THIS boundary entered — the same key the forward sink used.
        restoreConsensusParams.accept(epochs.epochOf(u.slot()), u.pparams().clone());
      }
      currentGovActionLifetime = u.priorGovActionLifetime();
      currentDRepActivity = u.priorDRepActivity();
    }
  }

  /**
   * WS48: record {@code current} in every freeze (taken, like the freeze's committee seats, when
   * the freeze is stored and again after the boundary's enactment) and hand a TRUST resume's
   * installed committee to {@code restore}. The committee is monitor-local ({@code
   * FullNodeMain.LiveCommittee}) and the gov checkpoint does not carry it, so without this a TRUST
   * resume tallied the first freeze it takes against the snapshot's committee.
   *
   * @param hotKeys WS49: the live committee cold → hot map, captured pre-block so {@link
   *     #postEnact}'s fresh (post-enactment) membership is not crossed with a hot-key read that
   *     already includes the crossing block's own certificate
   * @param committeeMinSize WS49: {@code committee_min_size}, constant for the boot
   */
  synchronized void trackCommittee(
      Supplier<CommitteeMembership> current,
      Consumer<CommitteeMembership> restore,
      Supplier<Map<Credential, Optional<Credential>>> hotKeys,
      long committeeMinSize) {
    this.committee = java.util.Objects.requireNonNull(current, "current");
    this.restoreCommittee = java.util.Objects.requireNonNull(restore, "restore");
    this.liveCommitteeHotKeys = java.util.Objects.requireNonNull(hotKeys, "hotKeys");
    this.committeeMinSize = committeeMinSize;
  }

  /** The tracked committee now, or {@code null} (untracked, or unreadable). */
  private CommitteeMembership currentCommittee() {
    try {
      return committee.get();
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "RATIFY-monitor: committee not read: " + e);
      return null;
    }
  }

  /**
   * WS49: the committee hot keys as of {@code epoch}'s pre-block capture, or a live read when none
   * was taken (a caller that skips {@link #captureGovernanceBeforeCrossingBlock}, e.g. a unit test)
   * — the same fallback shape {@link #basisFor} uses for the rest of the frozen gov.
   */
  private Map<Credential, Optional<Credential>> preBlockCommitteeHotKeys(long epoch) {
    if (pendingEpoch == epoch && pendingCommitteeHotKeys != null) {
      return pendingCommitteeHotKeys;
    }
    try {
      return liveCommitteeHotKeys.get();
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "RATIFY-monitor: committee hot keys not read: " + e);
      return Map.of();
    }
  }

  /**
   * The snapshot's forced answer for one entering epoch ({@code bootstrapEpoch + 1}). Returned as
   * is: no re-tally. Null on a from-genesis boot.
   */
  private Long snapshotOutcomeEpoch;

  private RatifyLoop.Outcome snapshotOutcome;

  /**
   * Install the snapshot {@code RatifyState} as the outcome of {@code enteringEpoch}. Call before
   * any block.
   */
  public synchronized void seedSnapshotOutcome(long enteringEpoch, RatifyLoop.Outcome outcome) {
    this.snapshotOutcomeEpoch = enteringEpoch;
    this.snapshotOutcome = java.util.Objects.requireNonNull(outcome, "outcome");
  }

  /**
   * Conway entry installs an empty completed pulser ({@code setCompleteDRepPulsingState def
   * ratifyState}, cardano-ledger {@code a8202cd7f3} {@code Conway/Translation.hs:71-83}): nothing
   * enacted, nothing expired. The boundary into {@code entryEpoch + 1} consumes it and enacts
   * nothing. Proposals of {@code entryEpoch} are frozen when this monitor enters {@code entryEpoch
   * + 1} and enact at {@code entryEpoch + 2}.
   */
  public synchronized void seedEmptyEraEntryPulser(
      long entryEpoch, byte[] pparams, GovRelation relation) {
    Inputs none =
        new Inputs(
            new DRepStakeDistribution(Map.of()),
            cred -> false,
            List.of(),
            0L,
            new CommitteeState(List.of(), Ratio.ZERO, false, false),
            id -> 0L,
            0L);
    byte[] pp = pparams == null ? new byte[0] : pparams.clone();
    rememberFreeze(
        entryEpoch,
        new PulserFreeze(
            GovState.EMPTY,
            none,
            pp,
            java.util.Objects.requireNonNull(relation, "relation"),
            currentCommittee(),
            guardrails,
            constitutionAnchor));
  }

  /**
   * Whether {@code dbDir} holds a pulser-freeze sidecar whose point is {@code settledPoint} and
   * whose payload decodes. The gov checkpoint codec does not store the freeze (WS29 owns that
   * bump). A checkpoint without a matching sidecar must not be TRUST-resumed.
   *
   * <p>WS38 L2: this decode-only check is weaker than {@link #installPulserSidecar}, which also
   * requires the payload's own encoded epoch to match {@code epochOf(settledPoint)}. A caller that
   * can supply an {@link EpochSchedule} must use the {@link #checkpointCarriesPulserFreeze(Path,
   * Point, EpochSchedule)} overload instead — production TRUST-resume does — so the gate and the
   * install never disagree (a gate that passes a sidecar the install then refuses engages TRUST
   * with no freeze, and H1's missing-pulser cascade starts at the very next boundary).
   */
  public static boolean checkpointCarriesPulserFreeze(Path dbDir, Point settledPoint) {
    if (dbDir == null || settledPoint == null) {
      return false;
    }
    try {
      return PulserFreezeSidecarStore.load(dbDir, settledPoint)
          .filter(PulserFreezeSidecarCodec::decodable)
          .isPresent();
    } catch (RuntimeException ignored) {
      return false;
    }
  }

  /**
   * As above, additionally requiring the payload's own encoded epoch to equal {@code
   * epochs.epochOf(settledPoint)} — the same check {@link #installPulserSidecar} applies (WS38 L2).
   * This is the check a TRUST-resume decision must use.
   */
  public static boolean checkpointCarriesPulserFreeze(
      Path dbDir, Point settledPoint, EpochSchedule epochs) {
    if (dbDir == null || settledPoint == null || epochs == null) {
      return false;
    }
    try {
      long epoch = epochs.epochOf(settledPoint.slotNo());
      return PulserFreezeSidecarStore.load(dbDir, settledPoint)
          .map(PulserFreezeSidecarCodec::decode)
          .filter(decoded -> decoded != null && decoded.epoch() == epoch)
          .isPresent();
    } catch (RuntimeException ignored) {
      return false;
    }
  }

  /**
   * WS48: whether the freeze in {@code dbDir}'s sidecar at {@code settledPoint} determines the
   * committee it seats ({@link PulserFreezeSidecarCodec.Decoded#knownCommittee}). A TRUST resume
   * restores the monitor's committee from it; without it the resume would tally against the
   * snapshot's committee.
   */
  public static boolean checkpointCarriesCommittee(Path dbDir, Point settledPoint) {
    if (dbDir == null || settledPoint == null) {
      return false;
    }
    try {
      return PulserFreezeSidecarStore.load(dbDir, settledPoint)
          .map(PulserFreezeSidecarCodec::decode)
          .filter(decoded -> decoded != null && decoded.knownCommittee().isPresent())
          .isPresent();
    } catch (RuntimeException ignored) {
      return false;
    }
  }

  /**
   * Bytes to write beside the checkpoint for the freeze taken at the boundary into {@code point}'s
   * epoch. Empty when this monitor has no such freeze. TRUST-constitution: the freeze's trailing
   * constitution field names the enacted constitution (verbatim anchor plus guardrails hash) when
   * both halves are known, and is absent otherwise — a hash with no anchor is exported unknown,
   * never guessed, exactly as before.
   */
  public synchronized Optional<byte[]> exportPulserSidecar(Point point) {
    if (point == null) {
      return Optional.empty();
    }
    try {
      long epoch = epochs.epochOf(point.slotNo());
      PulserFreeze stored = rememberedFreeze(epoch);
      if (stored == null || stored.gov() == null || stored.inputs() == null) {
        return Optional.empty();
      }
      // C1: the freeze's own pair, captured when it was taken — never the live fields, which
      // may already hold the next boundary's constitution while this settled point is still in
      // the freeze's epoch.
      PulserFreezeSidecarCodec.EnactedConstitution constitution = null;
      if (stored.constitution() != null && stored.constitutionAnchor() != null) {
        constitution =
            new PulserFreezeSidecarCodec.EnactedConstitution(
                stored.constitutionAnchor(),
                stored.constitution().script().map(hash -> hash.clone()));
      }
      return Optional.of(
          PulserFreezeSidecarCodec.encode(
              epoch,
              stored.gov(),
              stored.inputs(),
              stored.pparams(),
              stored.relation(),
              stored.committee(),
              constitution));
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "RATIFY-monitor: pulser sidecar for slot " + point.slotNo() + " not written: " + e);
      return Optional.empty();
    }
  }

  /**
   * Install a sidecar payload whose epoch is {@code point}'s epoch. Later blocks in that epoch do
   * not arm. The next boundary consumes this freeze, not the live gov. WS48: the committee the
   * freeze seats, when the payload determines it, replaces the tracked one ({@link
   * #trackCommittee}).
   *
   * <p>WS57 L1: {@link #relation} — the monitor's OWN enacted chain, threaded forward by {@link
   * #applyBlock} ({@code relation = outcome.enacted()}) and otherwise left at the constructor's
   * {@code initialRelation} (always {@link GovRelation#ROOT} on a TRUST resume) — is restored here
   * too, from the SAME decoded freeze whose {@link PulserFreeze#relation} already carries it.
   * Before this fix, the freeze this method stores was correct, but the field stayed {@code ROOT}
   * until the first boundary's {@code applyBlock} completed successfully. Two paths never reach
   * that: a tally throw at the very next boundary (the freeze it stores captures {@code basisFor},
   * which reads THIS field), and a missing-pulser boundary's later self-heal capture ({@link
   * #candidateForEpoch}'s {@code basisFor} path via {@link #enactedIdsForEpoch}) — both bake the
   * stale {@code ROOT} into a freeze that is then carried forward forever, so every chained
   * governance action never ratifies again while a never-restarted node keeps enacting normally.
   *
   * <p>TRUST-constitution: the constitution is restored the same way, from the payload's trailing
   * field ({@link PulserFreezeSidecarCodec.Decoded#knownConstitution}). A payload that predates
   * that field restores it as unknown — the same wipe as before, never a guess — and a corrupt
   * payload is refused outright (this method returns false and changes nothing).
   */
  public synchronized boolean installPulserSidecar(Point point, byte[] payload) {
    if (point == null || payload == null) {
      return false;
    }
    PulserFreezeSidecarCodec.Decoded decoded = PulserFreezeSidecarCodec.decode(payload);
    if (decoded == null) {
      return false;
    }
    long epoch = epochs.epochOf(point.slotNo());
    if (decoded.epoch() != epoch || decoded.gov() == null || decoded.inputs() == null) {
      return false;
    }
    byte[] pp = decoded.pparams() == null ? new byte[0] : decoded.pparams();
    GovRelation rel = decoded.relation() == null ? GovRelation.ROOT : decoded.relation();
    CommitteeMembership seated = decoded.knownCommittee().orElse(null);
    // C1: the freeze carries the constitution it was exported with, so a later export for this
    // epoch names it even after the live fields move on. Unknown stays unknown (null, null).
    Optional<PulserFreezeSidecarCodec.EnactedConstitution> installedConstitution =
        decoded.knownConstitution();
    Guardrails frozenGuardrails =
        installedConstitution
            .map(named -> new Guardrails(named.guardrailsHash().map(hash -> hash.clone())))
            .orElse(null);
    byte[] frozenAnchor =
        installedConstitution.map(named -> named.anchor().clone()).orElse(null);
    rememberFreeze(
        epoch,
        new PulserFreeze(
            decoded.gov(), decoded.inputs(), pp, rel, seated, frozenGuardrails, frozenAnchor));
    if (seated != null) {
      restoreCommittee.accept(seated);
    }
    if (lastMonitoredEpoch < epoch) {
      // WS57 L1: this install is forward progress for the monitor (the only production call —
      // ValidationStage's TRUST resume — always satisfies this on a fresh monitor); thread the
      // restored root into the field a capture taken later reads, not just the freeze.
      // TRUST-constitution: the sidecar's trailing field restores the constitution the freeze
      // was exported with. A payload that predates it names none: unknown (never guessed), as
      // before — even when the boot knew the snapshot's hash, which the freeze's era superseded.
      Optional<PulserFreezeSidecarCodec.EnactedConstitution> constitution =
          decoded.knownConstitution();
      if (constitution.isPresent()) {
        PulserFreezeSidecarCodec.EnactedConstitution named = constitution.orElseThrow();
        guardrails = new Guardrails(named.guardrailsHash().map(hash -> hash.clone()));
        constitutionAnchor = named.anchor().clone();
      } else {
        guardrails = null;
        constitutionAnchor = null;
      }
      threadRelation(rel, pp);
      enterEpoch(epoch, Entry.TALLIED);
      // The freeze's parameter array is this monitor's enacted chain at that epoch, so its
      // dRepActivity is the one in force at the resume point; the boot seeded the snapshot's.
      dRepActivityOf(pp).ifPresent(activity -> currentDRepActivity = activity);
      // AD28: likewise the govActionLifetime, which new proposals' expiries are computed from.
      lifetimeOf(pp).ifPresent(lifetime -> currentGovActionLifetime = lifetime);
    }
    if (capturedThroughEpoch < epoch) {
      capturedThroughEpoch = epoch;
    }
    return true;
  }

  private long lastMonitoredEpoch = Long.MIN_VALUE;
  private volatile long skippedEnactments; // R2: written under the lock, read by the metrics

  /**
   * Epochs that enacted nothing because the pulser for the previous epoch was never frozen. One per
   * such epoch, not per block. The skipped boundary itself is {@link #skippedEnactments}.
   */
  private volatile long missingPulserEpochs; // R2: as skippedEnactments

  /**
   * Pulser inputs frozen when this monitor entered an epoch, consumed at the next boundary.
   * Proposals and votes, the assembled DRep and stake-pool distributions, committee, treasury,
   * expiry, the enact-state pparams and the prev-gov-action relation. Two slots: the one being
   * consumed and the one just taken.
   *
   * <p>A from-genesis Conway chain seeds an empty pulser for epoch 0, matching era entry. A later
   * Conway entry epoch is not known on this boot, so it is not invented.
   */
  private long freezeEpochA = Long.MIN_VALUE;

  private long freezeEpochB = Long.MIN_VALUE;
  private PulserFreeze freezeA;
  private PulserFreeze freezeB;

  /**
   * Governance, delegation, and the best-effort inputs (committee, expiry, Yes-proof) as they were
   * before the first block of {@code pendingEpoch} was folded. Stake is not stored here: the UTxO
   * sink has already folded that block, so the stake is read later from the ledger snapshots.
   */
  private long capturedThroughEpoch = Long.MIN_VALUE;

  private long pendingEpoch = Long.MIN_VALUE;
  private GovState pendingGov;
  private VoteDelegationState pendingDelegation;
  private Inputs pendingBase;

  /**
   * WS49: the committee hot keys as of the pre-block capture; see {@link
   * #preBlockCommitteeHotKeys}.
   */
  private Map<Credential, Optional<Credential>> pendingCommitteeHotKeys;

  /**
   * {@code committee}: WS48, the committee in force when the freeze was stored (after the
   * boundary's enactment), or null when nothing tracks one.
   *
   * <p>{@code constitution} and {@code constitutionAnchor}: C1 (review round 1), the enacted
   * constitution (guardrails plus verbatim anchor) as of the moment this freeze was taken —
   * captured in lockstep with the committee, never re-read from the live fields. A null {@code
   * constitution} (and a null anchor) is "unknown"; the sidecar export then names none, exactly as
   * before.
   */
  private record PulserFreeze(
      GovState gov,
      Inputs inputs,
      byte[] pparams,
      GovRelation relation,
      CommitteeMembership committee,
      boolean treasuryNetOfWithdrawals,
      Guardrails constitution,
      byte[] constitutionAnchor) {

    PulserFreeze {
      constitutionAnchor = constitutionAnchor == null ? null : constitutionAnchor.clone();
      constitution =
          constitution == null
              ? null
              : new Guardrails(constitution.script().map(hash -> hash.clone()));
    }

    /**
     * {@code treasuryNetOfWithdrawals}: WS58, whether {@code inputs.treasury()} was read after σ
     * applied this boundary's enacted treasury withdrawals ({@link #refreshFreezeStake}), so {@link
     * #postEnact} must not subtract them a second time.
     */
    PulserFreeze(
        GovState gov,
        Inputs inputs,
        byte[] pparams,
        GovRelation relation,
        CommitteeMembership committee,
        Guardrails constitution,
        byte[] constitutionAnchor) {
      this(gov, inputs, pparams, relation, committee, false, constitution, constitutionAnchor);
    }
  }

  /**
   * WS58: the epoch whose enacted treasury withdrawals this monitor last handed to the σ tracker
   * ({@link #enactedTreasuryWithdrawalsForEpoch}). σ applies them before {@link
   * #refreshFreezeStake} runs for that epoch, so a treasury read there is already net of them.
   */
  private long withdrawalsAnsweredEpoch = Long.MIN_VALUE;

  /**
   * L-ENACT2: how many blocks a failed enact fan-out is re-delivered before it is abandoned — the
   * same bound, and the same reasoning, as {@code GovernanceEnactor}'s boundary retry.
   */
  private static final int MAX_ENACT_ATTEMPTS = 8;

  /**
   * L-ENACT2: a candidate whose {@link #enact} fan-out threw, held for re-delivery. The relation
   * and the proposal prune have already advanced for its epoch, so a retry must re-deliver THIS
   * candidate, never recompute one. {@code null} when nothing is pending.
   */
  private PendingEnact pendingEnact;

  private record PendingEnact(long epoch, byte[] pparams, int attempts) {}

  /**
   * AD29: a boundary's proposal prune ({@code onOutcome}, then the stored freeze's prune) that has
   * not both completed. {@code relation}/{@code guardrails} have already advanced for its epoch, so
   * an action the chain counts as enacted must also leave the live proposal set and the stored
   * freeze, or a parent-less TreasuryWithdrawals/InfoAction is tabled again and ratifies (and pays)
   * a second time. The two halves are retried independently, each exactly once to completion, on
   * the following blocks. {@code null} when nothing is pending.
   */
  private PendingPrune pendingPrune;

  private static final class PendingPrune {
    final LedgerPoint point;
    final long epoch;
    final RatifyLoop.Outcome outcome;
    /** #6379: the boundary's reaped pool ids, snapshotted when the boundary was decided. */
    final java.util.List<byte[]> reapedPoolIds;

    boolean outcomeDone;
    boolean freezeDone;

    PendingPrune(
        LedgerPoint point,
        long epoch,
        RatifyLoop.Outcome outcome,
        java.util.List<byte[]> reapedPoolIds) {
      this.point = point;
      this.epoch = epoch;
      this.outcome = outcome;
      this.reapedPoolIds = reapedPoolIds;
    }
  }

  /**
   * AD29: run (or resume) a boundary's prune. Each half runs until it has succeeded once; a half
   * that succeeded is never repeated (the freeze prune subtracts enacted treasury withdrawals).
   *
   * @return {@code true} once both halves are done; the pending record is cleared then
   */
  private boolean runPendingPrune() {
    PendingPrune p = pendingPrune;
    if (p == null) {
      return true;
    }
    try {
      if (!p.outcomeDone) {
        onOutcome.accept(p.point, p.outcome);
        p.outcomeDone = true;
      }
      if (!p.freezeDone) {
        freezePrunedProposals(p.epoch, p.outcome, p.reapedPoolIds);
        p.freezeDone = true;
      }
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.ERROR,
          "RATIFY-monitor epoch "
              + p.epoch
              + ": the boundary's proposal prune is incomplete; retrying on the next block: "
              + e);
      return false;
    }
    pendingPrune = null;
    return true;
  }

  /**
   * The enacted-action relation this monitor has threaded forward (the {@code ensPrevGovActionIds}
   * of its last boundary). Package-visible for the WS56 regression.
   */
  synchronized GovRelation relation() {
    return relation;
  }

  /**
   * Q10: {@link #relation()} with the protocol version it belongs to, read <b>without</b> this
   * monitor's lock (one volatile read of an immutable value).
   *
   * <p>Unlocked because the mempool reads it under its own monitor, and {@link #applyBlock} holds
   * this lock while the enact sink calls into the mempool: a locked read from there would be a
   * lock-order inversion.
   *
   * <p>DEBUG-EPOCHSTATE (tag 8): also the splice's enacted-chain source (relation, version,
   * guardrails); the N2C query path binds this method reference.
   */
  public EnactedChain enactedChain() {
    return enactedChain;
  }

  /**
   * DEBUG-EPOCHSTATE (tag 8): the pulser inputs frozen for {@code epoch} (the distributions the
   * pulsing snapshot re-emits), or empty when no pulser is stored there. Mirrors {@link
   * #pulserProposals(long)}.
   */
  public synchronized java.util.Optional<GovernanceEnactment.Inputs> pulsingInputsForEpoch(
      long epoch) {
    PulserFreeze stored = rememberedFreeze(epoch);
    return stored == null ? java.util.Optional.empty() : java.util.Optional.ofNullable(stored.inputs());
  }

  /**
   * DEBUG-EPOCHSTATE (tag 8): the constitution in force — the verbatim anchor item plus the
   * 28-byte guardrails script hash, or empty when not known. The anchor half is the monitor's
   * TRUST-constitution bytes (byte-identical to upstream's canonical encoding); the hash half is
   * the enacted chain's guardrails. Both halves are assigned together, so the splice never pairs
   * a hash with a guessed anchor.
   */
  public synchronized java.util.Optional<ConstitutionInForce> constitutionInForce() {
    EnactedChain chain = enactedChain;
    if (chain == null || chain.guardrails() == null || constitutionAnchor == null) {
      return java.util.Optional.empty();
    }
    byte[] hashOrNull = chain.guardrails().script().map(h -> h.clone()).orElse(null);
    return java.util.Optional.of(new ConstitutionInForce(constitutionAnchor.clone(), hashOrNull));
  }

  /** The two halves of {@link #constitutionInForce}. */
  public record ConstitutionInForce(byte[] anchorCbor, byte[] scriptHashOrNull) {
    public ConstitutionInForce {
      anchorCbor = anchorCbor.clone();
      scriptHashOrNull = scriptHashOrNull == null ? null : scriptHashOrNull.clone();
    }
  }

  public synchronized long skippedEnactments() {
    return skippedEnactments;
  }

  /**
   * How many later epochs enacted nothing because a boundary never stored its pulser. Exposed the
   * same way as {@link #skippedEnactments()}. One per epoch.
   */
  public synchronized long missingPulserEpochs() {
    return missingPulserEpochs;
  }

  /**
   * The epoch this monitor has entered, or empty before the first monitored boundary. A resume
   * whose tip is already past the bootstrap epoch stays empty until a block in that tip's epoch is
   * applied, so a caller must not treat the bootstrap epoch as the tip.
   */
  public synchronized OptionalLong observedTipEpoch() {
    if (lastMonitoredEpoch == Long.MIN_VALUE) {
      return OptionalLong.empty();
    }
    return OptionalLong.of(lastMonitoredEpoch);
  }

  /**
   * The protocol-parameter array the boundary into {@code epoch} puts in force, from the pulser
   * frozen when {@code epoch - 1} was entered. This is upstream {@code nextEpochPParams} after
   * {@code solidifyNextEpochPParams} has forced the thunk {@code predictFuturePParams} stored at
   * that earlier boundary (Conway {@code Rules/Epoch.hs} sets {@code cgsCurPParamsL .~
   * nextEpochPParams govState0}; Dijkstra has the same order). A candidate block in {@code epoch}
   * while the tip is still in {@code epoch - 1} is judged under this array, because ticking the
   * anchored state across the boundary runs EPOCH and installs it.
   *
   * <p>Empty when that freeze is not stored. Does not read the live governance state and does not
   * store a freeze: {@link #candidateForEpoch} would, and a caller judging a fork must not.
   */
  public synchronized Optional<byte[]> decidedPParamsForEpoch(long epoch) {
    return decidedOutcomeForEpoch(epoch).map(RatifyLoop.Outcome::pparams).map(pp -> pp.clone());
  }

  /**
   * What the boundary into {@code epoch} enacts and expires, from the pulser frozen when {@code
   * epoch - 1} was entered (or the snapshot's own answer for the boundary after the snapshot): the
   * outcome {@link #candidateForEpoch} returns for a boundary it tallies, computed without reading
   * the live governance state and without storing a freeze. Empty when that pulser is not stored,
   * has no parameter array, or its tally throws.
   */
  private Optional<RatifyLoop.Outcome> decidedOutcomeForEpoch(long epoch) {
    try {
      if (snapshotOutcome != null
          && snapshotOutcomeEpoch != null
          && snapshotOutcomeEpoch == epoch) {
        return snapshotOutcome.pparams() == null ? Optional.empty() : Optional.of(snapshotOutcome);
      }
      PulserFreeze signal = rememberedFreeze(epoch - 1);
      if (signal == null
          || signal.gov() == null
          || signal.pparams() == null
          || signal.inputs() == null) {
        return Optional.empty();
      }
      RatifyLoop.Outcome outcome =
          GovernanceEnactment.enactForEpoch(
              signal.gov(), signal.pparams(), signal.relation(), epoch, signal.inputs());
      return outcome.pparams() == null ? Optional.empty() : Optional.of(outcome);
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "RATIFY-monitor: decided outcome for epoch " + epoch + " unavailable: " + e);
      return Optional.empty();
    }
  }

  /**
   * WS49: the enacted protocol-parameter array the freeze stored for {@code epoch} carries —
   * whatever boundary at or before {@code epoch} put in force, exactly as {@link
   * #freezePrunedProposals} recorded it. Unlike {@link #decidedPParamsForEpoch}, which PREDICTS an
   * uncrossed boundary's outcome from the previous freeze, this reads a freeze already taken: the
   * "latest enacted pparams" a TRUST resume installs from the checkpoint's sidecar (a never-
   * restarted node's served state advances the same way, one boundary at a time).
   *
   * <p>Empty when no freeze is stored for {@code epoch}, or it never recorded an enacted array.
   */
  public synchronized Optional<byte[]> installedPParams(long epoch) {
    PulserFreeze stored = rememberedFreeze(epoch);
    if (stored == null || stored.pparams() == null || stored.pparams().length == 0) {
      return Optional.empty();
    }
    return Optional.of(stored.pparams().clone());
  }

  /** Monitor-only (the shipped default): computes + logs candidate pparams, applies nothing. */
  public RatifyMonitor(
      EpochSchedule epochs,
      long bootstrapEpoch,
      GovRelation initialRelation,
      Supplier<GovState> liveGovState,
      Supplier<VoteDelegationState> liveDelegation,
      ToLongFunction<Credential> stakeOf,
      Supplier<Map<Credential, Long>> livePoolStakes,
      Supplier<byte[]> currentPParams,
      LongFunction<Inputs> bestEffortInputs) {
    this(
        epochs,
        bootstrapEpoch,
        initialRelation,
        liveGovState,
        liveDelegation,
        stakeOf,
        livePoolStakes,
        currentPParams,
        bestEffortInputs,
        (epoch, pparams) -> {
          /* monitor-only: apply nothing */
        });
  }

  /**
   * As above, additionally <b>applying</b> each boundary's candidate enacted pparams via {@code
   * enact} (HE-B1 flip). Used only when the recurring enactment has been soak-verified and the
   * operator has enabled it; a no-op {@code enact} is the monitor-only default.
   */
  public RatifyMonitor(
      EpochSchedule epochs,
      long bootstrapEpoch,
      GovRelation initialRelation,
      Supplier<GovState> liveGovState,
      Supplier<VoteDelegationState> liveDelegation,
      ToLongFunction<Credential> stakeOf,
      Supplier<Map<Credential, Long>> livePoolStakes,
      Supplier<byte[]> currentPParams,
      LongFunction<Inputs> bestEffortInputs,
      Consumer<byte[]> enact) {
    this(
        epochs,
        bootstrapEpoch,
        initialRelation,
        liveGovState,
        liveDelegation,
        stakeOf,
        livePoolStakes,
        currentPParams,
        bestEffortInputs,
        (epoch, pparams) -> enact.accept(pparams));
  }

  /** Point-aware enactment callback used by production validation history. */
  public static RatifyMonitor pointAware(
      EpochSchedule epochs,
      long bootstrapEpoch,
      GovRelation initialRelation,
      Supplier<GovState> liveGovState,
      Supplier<VoteDelegationState> liveDelegation,
      ToLongFunction<Credential> stakeOf,
      Supplier<Map<Credential, Long>> livePoolStakes,
      Supplier<byte[]> currentPParams,
      LongFunction<Inputs> bestEffortInputs,
      BiConsumer<Long, byte[]> enact) {
    return pointAware(
        epochs,
        bootstrapEpoch,
        initialRelation,
        liveGovState,
        liveDelegation,
        stakeOf,
        livePoolStakes,
        currentPParams,
        bestEffortInputs,
        enact,
        (point, outcome) -> {
          /* no proposal pruning */
        });
  }

  /**
   * As {@link #pointAware(EpochSchedule, long, GovRelation, Supplier, Supplier, ToLongFunction,
   * Supplier, Supplier, LongFunction, BiConsumer)}, additionally handing each boundary's outcome to
   * {@code onOutcome} at the boundary block (L-GOVPRUNE: the production wiring prunes the live
   * governance state with it).
   */
  public static RatifyMonitor pointAware(
      EpochSchedule epochs,
      long bootstrapEpoch,
      GovRelation initialRelation,
      Supplier<GovState> liveGovState,
      Supplier<VoteDelegationState> liveDelegation,
      ToLongFunction<Credential> stakeOf,
      Supplier<Map<Credential, Long>> livePoolStakes,
      Supplier<byte[]> currentPParams,
      LongFunction<Inputs> bestEffortInputs,
      BiConsumer<Long, byte[]> enact,
      BiConsumer<LedgerPoint, RatifyLoop.Outcome> onOutcome) {
    return new RatifyMonitor(
        epochs,
        bootstrapEpoch,
        initialRelation,
        liveGovState,
        liveDelegation,
        stakeOf,
        livePoolStakes,
        currentPParams,
        bestEffortInputs,
        enact,
        onOutcome);
  }

  private RatifyMonitor(
      EpochSchedule epochs,
      long bootstrapEpoch,
      GovRelation initialRelation,
      Supplier<GovState> liveGovState,
      Supplier<VoteDelegationState> liveDelegation,
      ToLongFunction<Credential> stakeOf,
      Supplier<Map<Credential, Long>> livePoolStakes,
      Supplier<byte[]> currentPParams,
      LongFunction<Inputs> bestEffortInputs,
      BiConsumer<Long, byte[]> enact) {
    this(
        epochs,
        bootstrapEpoch,
        initialRelation,
        liveGovState,
        liveDelegation,
        stakeOf,
        livePoolStakes,
        currentPParams,
        bestEffortInputs,
        enact,
        (point, outcome) -> {
          /* no proposal pruning */
        });
  }

  private RatifyMonitor(
      EpochSchedule epochs,
      long bootstrapEpoch,
      GovRelation initialRelation,
      Supplier<GovState> liveGovState,
      Supplier<VoteDelegationState> liveDelegation,
      ToLongFunction<Credential> stakeOf,
      Supplier<Map<Credential, Long>> livePoolStakes,
      Supplier<byte[]> currentPParams,
      LongFunction<Inputs> bestEffortInputs,
      BiConsumer<Long, byte[]> enact,
      BiConsumer<LedgerPoint, RatifyLoop.Outcome> onOutcome) {
    this.onOutcome = onOutcome;
    this.epochs = epochs;
    this.firstEpoch = bootstrapEpoch + 1;
    this.relation = initialRelation;
    this.enactedChain = new EnactedChain(initialRelation, Optional.empty(), true);
    this.liveGovState = liveGovState;
    this.liveDelegation = liveDelegation;
    this.stakeOf = stakeOf;
    this.livePoolStakes = livePoolStakes;
    this.currentPParams = currentPParams;
    this.bestEffortInputs = bestEffortInputs;
    this.enact = enact;
  }

  /**
   * Snapshot governance before {@code point}'s block is folded. The follow sink calls this ahead of
   * the governance tracker: TICK has not applied the block body, so this is the end of the previous
   * epoch. A later block in the same epoch does not overwrite it.
   */
  public synchronized void captureGovernanceBeforeCrossingBlock(LedgerPoint point) {
    if (point == null) {
      return;
    }
    captureGovernanceBeforeCrossingBlock(epochs.epochOf(point.slot()));
  }

  /**
   * As {@link #captureGovernanceBeforeCrossingBlock(LedgerPoint)} for a caller that already knows
   * the epoch. Does not overwrite a freeze already stored for {@code epoch} (the era-entry empty
   * pulser, or a snapshot already taken).
   */
  public synchronized void captureGovernanceBeforeCrossingBlock(long epoch) {
    if (epoch <= capturedThroughEpoch) {
      return;
    }
    // N21: with the governance, the parameter array from before this block (see the field). Ahead
    // of the freeze test below: the array is this block's, whether or not a freeze is stored.
    capturePParamsBeforeBlock(epoch);
    if (rememberedFreeze(epoch) != null) {
      capturedThroughEpoch = epoch;
      return;
    }
    GovState gov = liveGovState.get();
    VoteDelegationState delegation = liveDelegation.get();
    Inputs base = bestEffortInputs.apply(epoch + 1);
    pendingEpoch = epoch;
    pendingGov = gov;
    pendingDelegation = delegation;
    pendingBase = base;
    // WS49: the committee hot keys, captured HERE — before this block's own auth_committee_hot /
    // resign_committee_cold certificates fold (NodeBootstrap.composeFollowSink runs governance
    // before this monitor) — like the rest of the frozen gov above.
    try {
      pendingCommitteeHotKeys = liveCommitteeHotKeys.get();
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "RATIFY-monitor: committee hot keys not captured pre-block for epoch "
              + epoch
              + ": "
              + e);
      pendingCommitteeHotKeys = null;
    }
    capturedThroughEpoch = epoch;
    // WS68: before governance folds this block (PreFoldGovernanceSink calls this first). One tally
    // of the previous pulser answers both: the parameters the boundary puts in force, and whether
    // it leaves a proposal to vote on.
    Optional<RatifyLoop.Outcome> decided =
        epoch < firstEpoch || epoch <= lastMonitoredEpoch
            ? Optional.empty()
            : decidedOutcomeForEpoch(epoch);
    adoptLifetimeBeforeFold(epoch, decided);
    adoptDecidedBeforeFold(decided);
    countDormantEpochBeforeFold(epoch, gov, base, decided);
  }

  /**
   * CN18: told the pparams array the boundary puts in force, at the pre-block capture, before
   * governance folds the crossing block. Upstream's EPOCH installs it (HARDFORK included) before
   * BBODY (cardano-ledger {@code Conway/Rules/Epoch.hs:371-375}), so the block's own certificates
   * fold under that major. Default: nobody (the post-fold {@code enact} sink stays the adopter).
   */
  private java.util.function.Consumer<byte[]> onDecidedBeforeFold = pp -> {};

  /** CN18: install the receiver of {@link #onDecidedBeforeFold}; {@code null} restores the no-op. */
  synchronized void setOnDecidedBeforeFold(java.util.function.Consumer<byte[]> hook) {
    this.onDecidedBeforeFold = hook != null ? hook : pp -> {};
  }

  private void adoptDecidedBeforeFold(Optional<RatifyLoop.Outcome> decided) {
    decided
        .map(RatifyLoop.Outcome::pparams)
        .filter(pp -> pp.length > 0)
        .ifPresent(
            pp -> {
              try {
                onDecidedBeforeFold.accept(pp.clone());
              } catch (RuntimeException e) {
                // The post-fold sink adopts the same array; nothing is lost but the earlier fold.
                LOG.log(
                    System.Logger.Level.WARNING,
                    "RATIFY-monitor: pre-fold adoption of the decided parameters failed: " + e);
              }
            });
  }

  /**
   * HC17: undo what {@link #captureGovernanceBeforeCrossingBlock} recorded for a block after {@code
   * point} — the capture gate, the pre-block governance, the pre-block parameter array and the
   * staged lifetime — so the same block, folded again, captures again. The capture runs inside the
   * governance sink's fold ({@link PreFoldGovernanceSink}), whose undo window also holds the
   * dormant epoch it counted; when a sink after it throws, the follow composite rewinds only the
   * sinks that saw the block, which never include this monitor (the last one). The governance sink
   * calls this from its own {@code rollbackTo}, or the retried block would find the gate closed and
   * lose its dormant epoch for good. The same resets {@link #rollbackTo} makes, and only those:
   * idempotent, and a no-op for a point in the captured epoch.
   */
  public synchronized void rewindPreBlockCapture(LedgerPoint point) {
    if (point == null) {
      return;
    }
    long epoch = epochs.epochOf(point.slot());
    if (stagedLifetime != null && stagedLifetime.epoch() > epoch) {
      currentGovActionLifetime = stagedLifetime.prior();
      currentDRepActivity = stagedLifetime.priorDRepActivity();
      stagedLifetime = null;
    }
    if (capturedThroughEpoch > epoch) {
      capturedThroughEpoch = epoch;
    }
    if (pendingEpoch > epoch) {
      pendingEpoch = Long.MIN_VALUE;
      pendingGov = null;
      pendingDelegation = null;
      pendingBase = null;
      pendingCommitteeHotKeys = null;
    }
    if (preBlockPParams != null && preBlockPParams.epoch() > epoch) {
      preBlockPParams = null;
    }
  }

  /**
   * Dijkstra SNAP runs after the deposit returns, and the enacted-id query runs before that tick.
   * Re-read stake into the freeze already stored for {@code epoch} without replacing its pre-block
   * governance. No-op when that freeze was not taken from a pre-block snapshot.
   */
  public synchronized void refreshFreezeStake(long epoch) {
    try {
      PulserFreeze stored = rememberedFreeze(epoch);
      if (stored == null
          || pendingEpoch != epoch
          || pendingGov == null
          || pendingDelegation == null) {
        return;
      }
      PulserFreeze rebuilt = assemble(pendingGov, pendingDelegation, epoch, pendingBase);
      // WS58: the treasury just read is σ's after this boundary's enacted withdrawals when σ took
      // them from this monitor — upstream's pulser treasury (Governance.hs:507-509, taken after
      // Epoch.hs:303-304). postEnact then leaves it as it is.
      rememberFreeze(
          epoch,
          new PulserFreeze(
              rebuilt.gov(),
              rebuilt.inputs(),
              rebuilt.pparams(),
              stored.relation(),
              rebuilt.committee(),
              withdrawalsAnsweredEpoch == epoch,
              stored.constitution(),
              stored.constitutionAnchor()));
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "RATIFY-monitor: freeze stake for epoch " + epoch + " not refreshed: " + e);
    }
  }

  /**
   * True when {@code epoch} is past the first monitored boundary and this monitor has no pulser
   * frozen at the boundary into {@code epoch - 1}. The first monitored epoch may use the snapshot
   * outcome or the live capture. A later epoch must not.
   */
  private boolean missingPriorPulser(long epoch) {
    if (epoch <= firstEpoch) {
      return false;
    }
    if (snapshotOutcome != null && snapshotOutcomeEpoch != null && snapshotOutcomeEpoch == epoch) {
      return false;
    }
    return rememberedFreeze(epoch - 1) == null;
  }

  /** No actions enacted, and the monitor's relation left where it is. Does not store a freeze. */
  private RatifyLoop.Outcome noEnactment() {
    byte[] pp = currentPParams.get();
    if (pp == null) {
      pp = new byte[0];
    } else {
      pp = pp.clone();
    }
    return new RatifyLoop.Outcome(pp, relation, List.of(), List.of());
  }

  /**
   * Compute the candidate RATIFY outcome for {@code epoch} from the pulser frozen when the epoch
   * was entered. Pure w.r.t. the served state (applies nothing); package-visible so a test can
   * drive it without a block. Does <em>not</em> advance {@link #relation} — {@link #applyBlock}
   * does that once per boundary.
   *
   * <p>When a freeze for {@code epoch - 1} exists, the outcome is that pulser, as before. A later
   * epoch with no such freeze enacts nothing and does not store the live capture.
   *
   * <p>WS38 H1: {@code epoch}'s own pre-block capture ({@code basis}) is stored as {@code
   * freeze(epoch)} <b>before</b> the tally below runs, not after. Before this, a throw from {@code
   * GovernanceEnactment.enactForEpoch} (tallying {@code freeze(epoch - 1)}) left {@code
   * freeze(epoch)} unset, so {@link #missingPriorPulser} was permanently true from {@code epoch +
   * 1} on — one bad boundary turned RATIFY off forever. Storing the capture first bounds a tally
   * exception to at most {@code epoch}'s own enactment (the same as before WS30): the freeze
   * carried forward is unpruned (this epoch's candidate enactment is lost, so its proposals stay
   * tabled), but {@code epoch + 1} finds a freeze and tallies normally. {@link #missingPriorPulser}
   * now fires only when a capture was genuinely never taken (e.g. the pre-block snapshot itself
   * throws, or a rollback drops both freeze slots).
   */
  synchronized RatifyLoop.Outcome candidateForEpoch(long epoch) {
    // Upstream consumes the pulser created by setFreshDRepPulsingState at the boundary INTO
    // epoch-1 (Conway and Dijkstra Epoch.hs, a8202cd7f3): the ledger at the end of epoch-2, before
    // the first block of epoch-1. The freeze stored for `epoch` is the same kind of snapshot for
    // the end of epoch-1, taken before the first block of `epoch` is folded.
    PulserFreeze previous = rememberedFreeze(epoch - 1);
    PulserFreeze stored = rememberedFreeze(epoch);
    boolean freshCapture = stored == null;
    if (freshCapture) {
      // Store the raw, unpruned capture NOW — before anything below can throw. This is the H1
      // fix: whatever happens to the tally, freeze(epoch) is no longer allowed to end up missing.
      stored = basisFor(epoch);
      rememberFreeze(epoch, stored);
    }
    if (snapshotOutcome != null && snapshotOutcomeEpoch != null && snapshotOutcomeEpoch == epoch) {
      // The decoded RatifyState is the answer. Do not tally, and do not replace a pre-block
      // snapshot's governance with the post-fold live state.
      if (freshCapture) {
        rememberFreeze(epoch, retarget(stored, snapshotOutcome.enacted()));
      }
      return snapshotOutcome;
    }
    if (missingPriorPulser(epoch)) {
      // No pulser was frozen at the boundary into epoch-1. Tallying the live capture would
      // ratify this epoch's own votes (WS25 High 3). Enact nothing. freeze(epoch) — this
      // epoch's own capture, stored above — is left as is for the boundary after this one.
      return noEnactment();
    }
    PulserFreeze signal = talliedPulser(previous, stored);
    RatifyLoop.Outcome outcome =
        GovernanceEnactment.enactForEpoch(
            signal.gov(), signal.pparams(), signal.relation(), epoch, signal.inputs());
    if (freshCapture) {
      // Pre-prune. applyBlock replaces this gov after onOutcome. A caller that never
      // applies the boundary is not a live path.
      rememberFreeze(epoch, retarget(stored, outcome.enacted()));
    }
    return outcome;
  }

  /**
   * The pulser a boundary tallies: the one frozen entering the epoch before, or, where this monitor
   * has none (its first boundary), the entered epoch's own capture.
   */
  private static PulserFreeze talliedPulser(PulserFreeze previous, PulserFreeze own) {
    return previous != null ? previous : own;
  }

  /**
   * One line per tallied boundary: which DRep tally decided the boundary into {@code epoch}.
   *
   * <p>RATIFY leaves a DRep out of both sides of the ratio when {@code reCurrentEpoch > drepExpiry}
   * (cardano-ledger {@code a8202cd7f3} {@code Conway/Rules/Ratify.hs:264-267}; the same lines in
   * {@code cardano-ledger-conway-1.22.1.0}), with the expiries frozen in the pulser ({@code
   * Governance.hs:504-505}). {@link #assemble} does that when the pulser's governance state holds
   * the expiries. A state that holds none (a fold that could not read a transaction, a checkpoint
   * written by one, a from-genesis fold over earlier eras) keeps the conservative pair: nobody is
   * expired and each Yes needs its proof. That pair under-ratifies; on mainnet it enacted 2 of the
   * network's 6 actions entering epoch 645. It is tolerable as a resting state only when every
   * boundary it decides says so, hence the WARNING. The four answers:
   *
   * <ul>
   *   <li>{@code snapshot}: the outcome is the snapshot's own {@code RatifyState}, not a tally;
   *   <li>{@code none}: the tallied pulser tables no proposal, so no tally decides anything (the
   *       empty pulser of the Conway entry, a boundary of an earlier era, a quiet epoch);
   *   <li>{@code exact}: the tallied pulser holds the DRep expiries;
   *   <li>{@code FALLBACK}, a WARNING: it holds none and there are proposals to decide.
   * </ul>
   *
   * <p>Call after {@link #candidateForEpoch} (which stores {@code epoch}'s own capture) and before
   * {@link #freezePrunedProposals} (which removes proposals from it). Reads the stored freezes
   * only, never the live suppliers, and does not throw.
   */
  private void nameDRepTally(long epoch) {
    if (snapshotOutcome != null && snapshotOutcomeEpoch != null && snapshotOutcomeEpoch == epoch) {
      LOG.log(
          System.Logger.Level.INFO,
          "RATIFY-monitor epoch "
              + epoch
              + ": DRep tally snapshot (the outcome is the snapshot's own RatifyState; nothing is"
              + " tallied here)");
      return;
    }
    PulserFreeze previous = rememberedFreeze(epoch - 1);
    PulserFreeze tallied = talliedPulser(previous, rememberedFreeze(epoch));
    long frozenEntering = previous != null ? epoch - 1 : epoch;
    GovState gov = tallied == null ? null : tallied.gov();
    int proposals = gov == null ? 0 : gov.tabledProposals().size();
    if (proposals == 0) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "RATIFY-monitor epoch %d: DRep tally none (the pulser frozen entering epoch %d tables"
                  + " no proposal)",
              epoch, frozenEntering));
      return;
    }
    com.zw3rk.bean.ledger.conway.DRepActivity activity = gov.drepActivity();
    if (activity.tracked()) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "RATIFY-monitor epoch %d: DRep tally exact (%d proposal(s); the pulser frozen"
                  + " entering epoch %d holds %d DRep expiries, %d dormant epoch(s))",
              epoch,
              proposals,
              frozenEntering,
              activity.expiries().size(),
              activity.numDormantEpochs()));
      return;
    }
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "RATIFY-monitor epoch %d: DRep tally FALLBACK (%d proposal(s); the pulser frozen"
                + " entering epoch %d holds no DRep expiry): no DRep counts as expired and each"
                + " Yes needs its proof, so this node can UNDER-RATIFY (late deposit returns,"
                + " uncredited treasury withdrawals); only a fresh fold from a snapshot can track"
                + " the expiries again",
            epoch, proposals, frozenEntering));
  }

  /**
   * The freeze consumed at the next boundary. Upstream {@code setFreshDRepPulsingState} sees {@code
   * epochState2}, which is the state after enactment: pruned proposals, enacted pparams, the
   * enacted committee, the treasury after withdrawals, and {@code ensPrevGovActionIds}.
   *
   * <p>{@code outcome.enacted()} is that relation. {@code outcome.pparams()} is the enacted
   * parameter array ({@code RatifyLoop.enactInto}). The treasury on the stored inputs is the
   * post-tick pot (donations and unclaimed deposits already moved by the ledger tick). WS58: when σ
   * applied this boundary's enacted {@code TreasuryWithdrawals} before {@link #refreshFreezeStake}
   * re-read it, it already excludes them; otherwise {@link #postEnact} subtracts them. The
   * committee membership ({@code FullNodeMain.LiveCommittee}, via {@link #currentCommittee}) has
   * been advanced by {@code onOutcome} ({@code LiveCommittee.adopt}) and is re-read here; the
   * snapshot taken before the boundary still has the old seats.
   *
   * <p>WS49: its HOT KEYS are not re-read here, though — see {@link #postEnact}.
   */
  private void freezePrunedProposals(
      long epoch, RatifyLoop.Outcome outcome, java.util.List<byte[]> reapedPoolIds) {
    PulserFreeze stored = rememberedFreeze(epoch);
    if (stored == null || stored.gov() == null) {
      return;
    }
    java.util.Set<GovActionId> removed = idsRemovedByThisOutcome(epoch, outcome);
    GovState gov = removed.isEmpty() ? stored.gov() : stored.gov().removeProposals(removed);
    // #6379: the pre-block capture predates σ's POOLREAP tick, so the freeze still carries the
    // retiring pools' votes. POOLREAP drops them from the pulser upstream
    // (LedgerAccountingGovernanceState.complete does the same to the live state); without this,
    // rememberedFreeze(epoch).gov() — what GetProposals/debug/sidecars serve all epoch — diverges.
    if (reapedPoolIds != null && !reapedPoolIds.isEmpty()) {
      gov = gov.withoutStakePoolVotes(reapedPoolIds);
    }
    byte[] pp = outcome.pparams() != null ? outcome.pparams() : stored.pparams();
    rememberFreeze(epoch, postEnact(epoch, stored, outcome, gov, pp));
  }

  /**
   * #6379, skipped-boundary twin of {@link #freezePrunedProposals}: drop the boundary's reaped
   * pools' votes from the freeze stored for {@code epoch} (when one was stored — a tally that
   * threw leaves its capture behind; a missing-pulser boundary may have none, and then there is
   * nothing to prune). The live tracker's drop runs through the on-skip hook beside this.
   */
  private void pruneRetiredPoolVotesFromFreeze(long epoch) {
    PulserFreeze stored = rememberedFreeze(epoch);
    if (stored == null || stored.gov() == null) {
      return;
    }
    java.util.List<byte[]> reaped = retiredPoolIdsAtBoundarySnapshot();
    if (reaped.isEmpty()) {
      return;
    }
    GovState gov = stored.gov().withoutStakePoolVotes(reaped);
    if (gov == stored.gov()) {
      return;
    }
    rememberFreeze(
        epoch,
        new PulserFreeze(
            gov,
            stored.inputs(),
            stored.pparams(),
            stored.relation(),
            stored.committee(),
            stored.treasuryNetOfWithdrawals(),
            stored.constitution(),
            stored.constitutionAnchor()));
  }

  /**
   * WS49: the committee's SEATS are read fresh (membership after this boundary's enactment, like
   * before); its HOT KEYS come from the pre-block capture ({@link #preBlockCommitteeHotKeys}), not
   * a live re-read here. Upstream's {@code setFreshDRepPulsingState} snapshots {@code epochState2}
   * — after EPOCH's own committee prune/enactment, but before the crossing block's certificates are
   * folded (cardano-ledger {@code a8202cd7f3} {@code Conway/Rules/Epoch.hs}). This monitor's {@code
   * applyBlock} runs after the governance tracker has already folded that SAME block ({@code
   * NodeBootstrap.composeFollowSink} folds governance before this monitor), so a live re-read here
   * would count that block's own {@code auth_committee_hot} one boundary early — reaching the NEXT
   * freeze instead of waiting for the one after it, as a hot-key authorization made any other time
   * does.
   */
  private PulserFreeze postEnact(
      long epoch, PulserFreeze stored, RatifyLoop.Outcome outcome, GovState gov, byte[] pp) {
    Inputs in = stored.inputs();
    long treasury = in.treasury();
    // WS58: a treasury read after σ applied the enacted withdrawals already excludes them.
    if (treasury != GovernanceEnactment.UNBOUNDED_TREASURY && !stored.treasuryNetOfWithdrawals()) {
      for (GovActionId id : outcome.enactedIds()) {
        var action = stored.gov().proposal(id).map(p -> p.action()).orElse(null);
        if (action instanceof Governance.GovAction.TreasuryWithdrawals tw) {
          var total = tw.totalWithdrawal();
          if (total.signum() > 0 && total.bitLength() <= 63) {
            long coin = total.longValueExact();
            treasury = treasury > coin ? treasury - coin : 0L;
          }
        }
      }
    }
    CommitteeState committee = in.committee();
    CommitteeMembership membership = stored.committee();
    CommitteeMembership fresh = currentCommittee(); // WS48: post this boundary's enactment
    if (fresh != null) {
      // CON12-1: the bound in force is the enacted array's, not the boot scalar's.
      long effectiveMinSize = committeeMinSizeOf(pp, committeeMinSize);
      committee =
          healthyAgainst(
              GovernanceBoot.committeeStateFrom(
                  fresh, preBlockCommitteeHotKeys(epoch), effectiveMinSize, epoch + 1),
              effectiveMinSize);
      membership = fresh;
    }
    Inputs inputs =
        new Inputs(
            in.dRepDistribution(),
            in.dRepExpired(),
            in.spoStakes(),
            in.totalActiveStake(),
            committee,
            in.expiresAfter(),
            treasury,
            in.dRepYesProof());
    // C1: the post-enactment freeze names the constitution this boundary put in force (the live
    // pair the caller just updated), so the export for this epoch survives the next boundary.
    return new PulserFreeze(
        gov, inputs, pp, outcome.enacted(), membership, guardrails, constitutionAnchor);
  }

  /**
   * The freeze to store for {@code epoch}: the pre-block governance snapshot when the follow sink
   * took one, otherwise the suppliers as they stand now.
   */
  private PulserFreeze basisFor(long epoch) {
    if (pendingEpoch == epoch && pendingGov != null && pendingDelegation != null) {
      return assemble(pendingGov, pendingDelegation, epoch, pendingBase);
    }
    return captureLive(epoch);
  }

  /**
   * Live pulser inputs as of this call. Committee terms and the DRep yes-proof are read for {@code
   * reCurrentEpoch = enteringEpoch} ({@code bestEffortInputs} subtracts one, so it is asked for
   * {@code enteringEpoch + 1}). Stored and reused one boundary later, so a delegation or a vote
   * that lands during this epoch is not in the next boundary's tally.
   */
  private PulserFreeze captureLive(long enteringEpoch) {
    return assemble(liveGovState.get(), liveDelegation.get(), enteringEpoch, null);
  }

  private static PulserFreeze retarget(PulserFreeze src, GovRelation relation) {
    return new PulserFreeze(
        src.gov(),
        src.inputs(),
        src.pparams(),
        relation,
        src.committee(),
        src.treasuryNetOfWithdrawals(),
        src.constitution(),
        src.constitutionAnchor());
  }

  /** Keep the pre-block committee and expiry; the treasury is the post-tick pot. */
  private static Inputs withTreasury(Inputs base, long treasury) {
    return new Inputs(
        base.dRepDistribution(),
        base.dRepExpired(),
        base.spoStakes(),
        base.totalActiveStake(),
        base.committee(),
        base.expiresAfter(),
        treasury,
        base.dRepYesProof());
  }

  private PulserFreeze assemble(
      GovState gov, VoteDelegationState delegation, long enteringEpoch, Inputs frozenBase) {
    Inputs fresh = bestEffortInputs.apply(enteringEpoch + 1);
    // WS48: the committee is only changed by onOutcome, which runs after every assemble of this
    // epoch, so reading it now gives the one the pre-block capture's seats were read from.
    CommitteeMembership membership = currentCommittee();
    Inputs base = frozenBase == null ? fresh : withTreasury(frozenBase, fresh.treasury());
    Inputs live =
        LiveRatifyInputs.assemble(
            delegation,
            stakeOf,
            livePoolStakes.get(),
            // Upstream's pulser: proposal deposits are stake of the return account's DRep and
            // pool (DRepPulser.hs:216-232), and a pool that did not vote counts by its reward
            // account's DRep delegation (Governance.hs:560-577). `delegation` is the state
            // captured before the block that opens the epoch, like the expiries below.
            ledger,
            base.dRepExpired(),
            base.committee(),
            id ->
                gov.proposalMeta(id)
                    .map(GovState.ProposalMeta::expiresAfter)
                    .orElseGet(() -> base.expiresAfter().applyAsLong(id)),
            base.treasury());
    // The DRep expiries are the pulser's: dpDRepState = vsDReps and dpCurrentEpoch = the entered
    // epoch, frozen at this boundary (Governance.hs:504-505), read by RATIFY one boundary later as
    // reCurrentEpoch > drepExpiry (Ratify.hs:267). `gov` is the state captured before the block
    // that opens the epoch, so its expiries are the boundary's. A state that tracks none keeps the
    // caller's conservative pair (nobody expired, each Yes proven); the boundary that tallies this
    // freeze says which of the two it was (nameDRepTally).
    com.zw3rk.bean.ledger.conway.DRepActivity activity = gov.drepActivity();
    boolean exact = activity.tracked();
    live =
        new Inputs(
            live.dRepDistribution(),
            exact ? cred -> activity.expiredAt(cred, enteringEpoch) : live.dRepExpired(),
            live.spoStakes(),
            live.totalActiveStake(),
            live.committee(),
            live.expiresAfter(),
            live.treasury(),
            exact ? GovernanceEnactment.DRepYesProof.ALWAYS : base.dRepYesProof());
    byte[] pp = currentPParams.get();
    // CON12-1: the freeze stored here is re-judged in freezePrunedProposals/postEnact against the
    // enacted array before any boundary tallies it, so the best-effort committee verdict above is
    // left untouched (its synthetic healthy-while-unelected shapes must survive verbatim).
    // C1: the capture names the constitution in force now; the boundary's postEnact replaces it
    // with what the outcome enacts.
    return new PulserFreeze(
        gov, live, pp == null ? null : pp.clone(), relation, membership, guardrails, constitutionAnchor);
  }

  /**
   * DRep stake in the pulser stored for {@code epoch}. Zero when that freeze is absent. The stake
   * is the distribution {@link #assemble} wrote, not the governance snapshot.
   */
  synchronized long frozenDRepStake(long epoch, DRep drep) {
    PulserFreeze stored = rememberedFreeze(epoch);
    if (stored == null || stored.inputs() == null || stored.inputs().dRepDistribution() == null) {
      return 0L;
    }
    return stored.inputs().dRepDistribution().stakeOf(drep);
  }

  /**
   * Proposals in the pulser stored for {@code epoch}. The next boundary ratifies the pulser stored
   * for the epoch before it. Package-visible so a regression can see a pruned sibling.
   */
  synchronized Set<GovActionId> frozenProposalIds(long epoch) {
    PulserFreeze stored = rememberedFreeze(epoch);
    if (stored == null || stored.gov() == null) {
      return Set.of();
    }
    return Set.copyOf(stored.gov().tabledProposals().keySet());
  }

  /**
   * WS80: the proposals, votes and meta of the pulser frozen at the boundary into {@code epoch},
   * after that boundary's removals — what a stock node's {@code GetProposals} serves during {@code
   * epoch} (cardano-ledger {@code a8202cd7f3} {@code
   * libs/cardano-ledger-api/src/Cardano/Ledger/Api/State/Query.hs:417-432}: the DRep pulser's
   * proposals, set by {@code setFreshDRepPulsingState}, {@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/Governance.hs:487}, {@code :510}). Empty when no
   * freeze is stored for {@code epoch}.
   */
  public synchronized Optional<GovState> pulserProposals(long epoch) {
    PulserFreeze stored = rememberedFreeze(epoch);
    return stored == null ? Optional.empty() : Optional.ofNullable(stored.gov());
  }

  private PulserFreeze rememberedFreeze(long epoch) {
    if (freezeEpochA == epoch) {
      return freezeA;
    }
    if (freezeEpochB == epoch) {
      return freezeB;
    }
    return null;
  }

  /**
   * Keep the freeze for {@code epoch - 1} (this boundary still reads it) and store {@code epoch}.
   */
  private void rememberFreeze(long epoch, PulserFreeze state) {
    if (freezeEpochA == epoch) {
      freezeA = state;
      return;
    }
    if (freezeEpochB == epoch) {
      freezeB = state;
      return;
    }
    if (freezeEpochA != epoch - 1) {
      freezeEpochA = epoch;
      freezeA = state;
    } else {
      freezeEpochB = epoch;
      freezeB = state;
    }
  }

  /** Boundaries whose enacted-set candidate threw in {@link #enactedIdsForEpoch}. */
  private final java.util.Set<Long> enactCandidateFailedEpochs =
      java.util.concurrent.ConcurrentHashMap.newKeySet();

  /**
   * How many boundaries (distinct entering epochs) {@link #enactedIdsForEpoch} or {@link
   * #enactedParameterUpdatesForEpoch} could not compute their candidate for, and answered empty, so
   * the enacted parameter updates of that boundary did not reach the governed schedules. Counted
   * per boundary (C4): a reorg or the boot refold that re-crosses a failed epoch, and the σ path
   * asking for the same epoch, do not count it again. The count never decreases: a failure on a
   * rolled-back fork stays counted until restart (one extra fresh fold).
   */
  public long enactCandidateFailures() {
    return enactCandidateFailedEpochs.size();
  }

  private void countCandidateFailure(long epoch) {
    enactCandidateFailedEpochs.add(epoch);
  }

  /**
   * #31: the actions the candidate RATIFY enacts entering {@code epoch} — the source {@link
   * LedgerStateTracker} uses (only under the gated recurring enact) to return their deposits at the
   * boundary. Computed from the same pre-advance {@link #relation} the monitor uses, so the
   * returned deposits match the enacted set; called by the tracker <em>before</em> this monitor's
   * {@link #applyBlock} advances {@code relation} for the epoch (the tracker's sink runs first), so
   * both see the same entering-epoch relation. Best-effort: empty if the candidate computation
   * throws, so it never stalls the boundary (mirrors {@link #applyBlock}'s monitor-only guard).
   */
  public synchronized List<GovActionId> enactedIdsForEpoch(long epoch) {
    List<GovActionId> ids;
    try {
      ids = candidateForEpoch(epoch).enactedIds();
    } catch (RuntimeException e) {
      // PARAM-RESTORE: the schedules fed by the sink below keep their previous entry for this
      // epoch, and until now nothing said so. Count and log it; the answer stays empty.
      countCandidateFailure(epoch);
      LOG.log(
          System.Logger.Level.WARNING,
          "RATIFY-monitor: enacted-set candidate for epoch "
              + epoch
              + " failed; the enacted parameter updates for it are NOT delivered to the governed"
              + " parameter schedules (they keep the entry they had): "
              + e);
      return List.of();
    }
    // L-GOVPARAM: the same enacted set, as parameter updates. Isolated from the ids: a consumer
    // failure must not cost the deposit return its enacted set, but it does leave the governed
    // parameter schedules missing this boundary's update, so count it with enactCandidateFailures.
    try {
      enactedParameterUpdates.accept(epoch, parameterUpdatesOf(ids));
    } catch (RuntimeException e) {
      countCandidateFailure(epoch);
      LOG.log(
          System.Logger.Level.WARNING,
          "RATIFY-monitor: enacted parameter updates for epoch " + epoch + " not delivered: " + e);
    }
    return ids;
  }

  /**
   * WS58: the {@code protocol_param_update} maps of the ParameterChange actions the candidate
   * enacts entering {@code epoch}, in enactment order — the list the L-GOVPARAM sink receives,
   * answered to the σ tracker, which applies them to the parameters it keeps itself ({@code
   * LedgerState.applyEnactedParameterUpdates}). Empty when the candidate cannot be computed, like
   * {@link #enactedIdsForEpoch}, so a throw never stalls the boundary.
   */
  public synchronized List<byte[]> enactedParameterUpdatesForEpoch(long epoch) {
    List<GovActionId> ids;
    try {
      ids = candidateForEpoch(epoch).enactedIds();
    } catch (RuntimeException e) {
      // C4: σ's path used to swallow this silently. Same boundary, same count (once per epoch).
      countCandidateFailure(epoch);
      LOG.log(
          System.Logger.Level.WARNING,
          "RATIFY-monitor: enacted-set candidate for epoch "
              + epoch
              + " failed (σ's enacted parameter updates read): "
              + e);
      return List.of();
    }
    try {
      return parameterUpdatesOf(ids);
    } catch (RuntimeException e) {
      countCandidateFailure(epoch);
      LOG.log(
          System.Logger.Level.WARNING,
          "RATIFY-monitor: enacted parameter updates for epoch " + epoch + " not read: " + e);
      return List.of();
    }
  }

  /**
   * WS58: the treasury withdrawals the candidate enacts entering {@code epoch}, per credential —
   * upstream's {@code ensWithdrawals} after ENACT ({@code Conway/Rules/Enact.hs:97-103},
   * cardano-ledger {@code a8202cd7f3}: keyed by the account's credential with the network id
   * stripped, amounts summed with {@code unionWith (<>)}). The σ tracker applies them at that
   * boundary ({@code LedgerState.applyEnactedWithdrawals}). Empty when the candidate cannot be
   * computed, like {@link #enactedIdsForEpoch}, so a throw never stalls the boundary; the freeze
   * this boundary stores then keeps subtracting them itself ({@link #postEnact}).
   */
  public synchronized Map<Credential, Long> enactedTreasuryWithdrawalsForEpoch(long epoch) {
    List<GovActionId> ids;
    try {
      ids = candidateForEpoch(epoch).enactedIds();
    } catch (RuntimeException e) {
      return Map.of();
    }
    Map<Credential, Long> withdrawals = new java.util.LinkedHashMap<>();
    try {
      GovState gov = liveGovState.get();
      for (GovActionId id : ids) {
        if (gov.proposal(id).map(p -> p.action()).orElse(null)
            instanceof Governance.GovAction.TreasuryWithdrawals tw) {
          int n = Math.min(tw.rewardAccounts().size(), tw.coins().size());
          for (int i = 0; i < n; i++) {
            Credential c =
                com.zw3rk.bean.ledger.conway.Addresses.rewardAccountCredential(
                    tw.rewardAccounts().get(i));
            Long coin = tw.coins().get(i);
            if (c != null && coin != null && coin > 0) {
              withdrawals.merge(c, coin, Math::addExact);
            } else if (c == null) {
              warnMalformedWithdrawalAccount(id, tw.rewardAccounts().get(i));
            }
          }
        }
      }
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "RATIFY-monitor: enacted treasury withdrawals for epoch " + epoch + " not read: " + e);
      return Map.of();
    }
    withdrawalsAnsweredEpoch = epoch;
    return java.util.Collections.unmodifiableMap(withdrawals);
  }

  /**
   * HC43: an enacted withdrawal to a reward account that names no credential. Upstream's keys are
   * decoded RewardAccounts and cannot be malformed ({@code Enact.hs:97-103}), so this state is not
   * the chain's; the coin stays in σ's treasury, and this says so instead of staying silent.
   */
  private static void warnMalformedWithdrawalAccount(GovActionId id, byte[] account) {
    LOG.log(
        System.Logger.Level.WARNING,
        "RATIFY-monitor: enacted treasury withdrawal of "
            + id
            + " names a malformed reward account "
            + (account == null ? "null" : java.util.HexFormat.of().formatHex(account))
            + "; the coin stays in the treasury — governance state diverged from the chain");
  }

  /** The update maps of the ParameterChange actions among {@code ids}, read from the live gov. */
  private List<byte[]> parameterUpdatesOf(List<GovActionId> ids) {
    GovState gov = liveGovState.get();
    List<byte[]> updates = new ArrayList<>();
    for (GovActionId id : ids) {
      if (gov.proposal(id).map(p -> p.action()).orElse(null)
          instanceof Governance.GovAction.ParameterChange pc) {
        updates.add(pc.protocolParamUpdate());
      }
    }
    return List.copyOf(updates);
  }

  /**
   * The ids {@link #freezePrunedProposals} drops from the pulser stored for {@code epoch}: {@code
   * GovState.idsRemovedByEnactment} on that pulser and this outcome, not on the live gov. The live
   * gov may already contain the crossing block. A sibling folded after the pre-block capture is not
   * in this set, and must not have its deposit returned here.
   */
  private java.util.Set<GovActionId> idsRemovedByThisOutcome(
      long epoch, RatifyLoop.Outcome outcome) {
    PulserFreeze stored = rememberedFreeze(epoch);
    GovState gov = stored != null && stored.gov() != null ? stored.gov() : liveGovState.get();
    if (gov == null || outcome == null) {
      return java.util.Set.of();
    }
    return gov.idsRemovedByEnactment(outcome.enactedIds(), outcome.expiredIds());
  }

  /**
   * Every other proposal {@code proposalsApplyEnactment} drops at {@code epoch}'s boundary: the
   * descendants of each expired action, and the siblings of each enacted action with their
   * descendants. Not the enacted ids (those are {@link #enactedIdsForEpoch}) and not the expired
   * ids themselves (the ledger returns those from each action's own lifetime, {@code
   * LedgerState.refundExpiredProposalDeposits}).
   *
   * <p>cardano-ledger {@code a8202cd7f3}, {@code Conway/Governance/Proposals.hs:503-555}: {@code
   * proposalsRemoveWithDescendants expiredGais} runs first ({@code :465-481}), then each enacted id
   * contributes {@code removedDueToEnactment}; {@code Conway/Rules/Epoch.hs:318-333} returns the
   * deposits of all of them at once. A descendant of an expired action keeps its own, later
   * lifetime, so without this answer its deposit would return epochs late (WS45: preprod {@code
   * 9b3fc0fa…#0} and {@code 4f2b214e…#0}, children of {@code 78a9aafe…#0}, removed entering 313).
   * The set is {@link #idsRemovedByThisOutcome}, the same call {@link #freezePrunedProposals} uses,
   * minus the enacted and expired ids. Called at the same instant as {@link #enactedIdsForEpoch},
   * before {@link #applyBlock} prunes. Best-effort empty on failure, so a throw cannot stall the
   * boundary or drop the enacted return.
   */
  public synchronized List<GovActionId> removedDueToEnactmentForEpoch(long epoch) {
    RatifyLoop.Outcome outcome;
    try {
      outcome = candidateForEpoch(epoch);
    } catch (RuntimeException e) {
      return List.of();
    }
    try {
      HashSet<GovActionId> enacted = new HashSet<>(outcome.enactedIds());
      HashSet<GovActionId> expired = new HashSet<>(outcome.expiredIds());
      List<GovActionId> due = new ArrayList<>();
      for (GovActionId id : idsRemovedByThisOutcome(epoch, outcome)) {
        if (!enacted.contains(id) && !expired.contains(id)) {
          due.add(id);
        }
      }
      return List.copyOf(due);
    } catch (RuntimeException e) {
      return List.of();
    }
  }

  /**
   * A14: what the boundary into {@code epoch} takes from this monitor — the answers {@link
   * #enactedIdsForEpoch}, {@link #removedDueToEnactmentForEpoch}, {@link
   * #enactedTreasuryWithdrawalsForEpoch} and {@link #enactedParameterUpdatesForEpoch} give the σ
   * fold of that boundary's first block — asked before that block is folded and WITHOUT changing
   * this monitor: no freeze is stored, the parameter-update sink is not called, and {@link
   * #withdrawalsAnsweredEpoch} is not set. The judge of that block needs it: the treasury it
   * compares a declared {@code current_treasury_value} with is the one after the boundary's EPOCH
   * rule, which pays the enacted treasury withdrawals and moves the deposits of the removed
   * proposals whose return account is not registered into the treasury (cardano-ledger {@code
   * a8202cd7f3} {@code Conway/Rules/Epoch.hs:213-246,303-304,331-354}).
   *
   * <p><b>Why it is the fold's answer.</b> Each of the four asks tallies what {@link
   * #candidateForEpoch} tallies: the snapshot's own outcome for its boundary, nothing when no
   * pulser was frozen entering {@code epoch - 1}, otherwise that pulser (or a freeze already stored
   * for {@code epoch}, when there is no earlier one). Those are stored before the block and nothing
   * the block's fold does before σ asks changes them. The ids the boundary removes besides the
   * enacted and expired ones are read off the governance state from before the block: the freeze
   * {@link #candidateForEpoch} stores for {@code epoch} is taken from that same state ({@link
   * #captureGovernanceBeforeCrossingBlock}), and until then the live state is it. The withdrawals
   * and the parameter updates are read off the live governance state, as the fold reads them; the
   * block cannot change the action of a proposal tabled before it.
   *
   * <p>Empty when the fold tallies a capture it takes itself (this monitor's first boundary, with
   * no snapshot outcome and no pulser frozen entering {@code epoch - 1}): that capture is read at
   * the fold's own instant. A tally that throws answers {@link
   * LedgerStateTracker.BoundaryGovernance#NONE}, as each of the fold's asks then does.
   *
   * <p><b>Locks.</b> This monitor's lock is held only to read its stored pulsers; the tally and the
   * governance reads run without it, so a judge on another thread never holds it while it waits for
   * the governance tracker.
   */
  public Optional<LedgerStateTracker.BoundaryGovernance> boundaryGovernanceForEpoch(long epoch) {
    RatifyLoop.Outcome decided;
    PulserFreeze signal;
    GovState removalBase;
    synchronized (this) {
      if (snapshotOutcome != null
          && snapshotOutcomeEpoch != null
          && snapshotOutcomeEpoch == epoch) {
        decided = snapshotOutcome;
        signal = null;
      } else if (missingPriorPulser(epoch)) {
        return Optional.of(LedgerStateTracker.BoundaryGovernance.NONE);
      } else {
        PulserFreeze previous = rememberedFreeze(epoch - 1);
        PulserFreeze own = rememberedFreeze(epoch);
        if (previous == null && own == null) {
          return Optional.empty();
        }
        decided = null;
        signal = talliedPulser(previous, own);
      }
      PulserFreeze stored = rememberedFreeze(epoch);
      removalBase = stored != null && stored.gov() != null ? stored.gov() : null;
    }
    RatifyLoop.Outcome outcome;
    try {
      outcome =
          decided != null
              ? decided
              : GovernanceEnactment.enactForEpoch(
                  signal.gov(), signal.pparams(), signal.relation(), epoch, signal.inputs());
    } catch (RuntimeException e) {
      return Optional.of(LedgerStateTracker.BoundaryGovernance.NONE);
    }
    List<GovActionId> ids = outcome.enactedIds();
    // removedDueToEnactmentForEpoch
    List<GovActionId> removed;
    try {
      GovState base = removalBase != null ? removalBase : liveGovState.get();
      HashSet<GovActionId> enacted = new HashSet<>(ids);
      HashSet<GovActionId> expired = new HashSet<>(outcome.expiredIds());
      removed = new ArrayList<>();
      if (base != null) {
        for (GovActionId id : base.idsRemovedByEnactment(ids, outcome.expiredIds())) {
          if (!enacted.contains(id) && !expired.contains(id)) {
            removed.add(id);
          }
        }
      }
    } catch (RuntimeException e) {
      removed = List.of();
    }
    // enactedTreasuryWithdrawalsForEpoch
    Map<Credential, Long> withdrawals = new java.util.LinkedHashMap<>();
    try {
      GovState gov = liveGovState.get();
      for (GovActionId id : ids) {
        if (gov.proposal(id).map(p -> p.action()).orElse(null)
            instanceof Governance.GovAction.TreasuryWithdrawals tw) {
          int n = Math.min(tw.rewardAccounts().size(), tw.coins().size());
          for (int i = 0; i < n; i++) {
            Credential c =
                com.zw3rk.bean.ledger.conway.Addresses.rewardAccountCredential(
                    tw.rewardAccounts().get(i));
            Long coin = tw.coins().get(i);
            if (c != null && coin != null && coin > 0) {
              withdrawals.merge(c, coin, Math::addExact);
            } else if (c == null) {
              warnMalformedWithdrawalAccount(id, tw.rewardAccounts().get(i));
            }
          }
        }
      }
    } catch (RuntimeException e) {
      withdrawals = Map.of();
    }
    // enactedParameterUpdatesForEpoch
    List<byte[]> updates;
    try {
      updates = parameterUpdatesOf(ids);
    } catch (RuntimeException e) {
      updates = List.of();
    }
    return Optional.of(
        new LedgerStateTracker.BoundaryGovernance(ids, removed, withdrawals, updates));
  }

  @Override
  public synchronized void applyBlock(LedgerPoint point, byte[] rawBlock) {
    try {
      applyBlockMonitored(point, rawBlock);
    } finally {
      ShadowTap tap = shadowTap;
      if (tap != null) {
        try {
          tap.block(point, rawBlock);
        } catch (VirtualMachineError fatal) {
          throw fatal;
        } catch (Throwable shadowOnly) {
          // shadow only: it never costs the follow loop a block
        }
      }
    }
  }

  private void applyBlockMonitored(LedgerPoint point, byte[] rawBlock) {
    long epoch = epochs.epochOf(point.slot());
    boolean boundary = epoch >= firstEpoch && epoch > lastMonitoredEpoch;
    if (boundary) {
      // WS58: before anything this block changes, the pending re-delivery below included.
      rememberBoundary(point);
    }
    retryPendingEnact();
    runPendingPrune(); // AD29: finish an interrupted prune before anything tables again
    if (!boundary) {
      // Before the first monitored boundary, or this epoch was already handled. A block that is
      // not a new boundary must not arm, prune, or freeze.
      return;
    }
    if (missingPriorPulser(epoch)) {
      // A skipped boundary never stored freeze(epoch-1). Fail closed, but do not go quiet:
      // missed enactments miss deposit returns. One WARNING and one count per epoch.
      missingPulserEpochs++;
      LOG.log(
          System.Logger.Level.WARNING,
          "RATIFY-monitor epoch "
              + epoch
              + ": no pulser frozen for "
              + (epoch - 1)
              + "; enacting nothing; restart from a checkpoint with a sidecar or refold to"
              + " recover");
      // WS57 L1: onOutcome is skipped (there is no outcome), but the committee-hot-key prune does
      // not need one — run it anyway so a member dropped from the committee some other way is not
      // carried in the hot-key map until the next boundary that DOES tally.
      // #6379: the stored freeze (if any) gets the same retired-pool vote drop, beside the live
      // tracker's drop in the on-skip hook.
      pruneRetiredPoolVotesFromFreeze(epoch);
      runPruneCommitteeHotKeysOnSkip(point);
      enterEpoch(epoch, Entry.SKIPPED);
      tapSkipped(epoch, point);
      return;
    }
    RatifyLoop.Outcome computed;
    RatifyLoop.Outcome outcome = null;
    String suspect = null;
    try {
      outcome = candidateForEpoch(epoch);
      // Which DRep tally that was, before the prune below rewrites this epoch's own capture.
      nameDRepTally(epoch);
      suspect = suspectTallyOrUncheckable(epoch); // C5-PP N1: same pulser, before the prune

      // thread the monitor's own enacted chain forward (and the constitution with it)
      PulserFreeze tallied = talliedPulser(rememberedFreeze(epoch - 1), rememberedFreeze(epoch));
      ConstitutionAfter constitution =
          constitutionAfter(
              guardrails,
              constitutionAnchor,
              tallied == null ? null : tallied.gov(),
              outcome);
      guardrails = constitution.guardrails();
      constitutionAnchor = constitution.anchor();
      threadRelation(outcome.enacted(), outcome.pparams());
      // L-GOVPRUNE: and remove from the live proposal set exactly what this outcome removes — in
      // step with `relation`, so an action the chain now counts as enacted cannot be ratified
      // again (a TreasuryWithdrawals or InfoAction has no prev-action chain to stop it).
      // AD29: relation/guardrails have advanced above; a throw from onOutcome or from the freeze
      // prune must not leave the enacted action tabled, so the prune is retried (see PendingPrune)
      // and the epoch is skipped meanwhile, never half-applied.
      // Upstream setFreshDRepPulsingState runs AFTER proposalsApplyEnactment. The gov
      // remembered above is still the pre-prune snapshot; drop enacted, expired, and
      // removedDueToEnactment from it now, or the next boundary ratifies them again.
      // The crossing block is not in this snapshot.
      pendingPrune =
          new PendingPrune(point, epoch, outcome, retiredPoolIdsAtBoundarySnapshot());
      if (!runPendingPrune()) {
        throw new IllegalStateException("boundary proposal prune incomplete (retrying)");
      }
      var pv = Enact.protocolVersionOf(outcome.pparams());
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🔬 RATIFY-monitor epoch %d (HE-B1): candidate enacts %d"
                  + " action(s), candidate protocol version %d.%d, candidate pparams %s",
              epoch,
              outcome.enactedIds().size(),
              pv.major(),
              pv.minor(),
              HexFormat.of().formatHex(outcome.pparams())));
      adoptGovActionLifetime(epoch, outcome.pparams());
      computed = outcome;
    } catch (RuntimeException e) {
      // Monitor-only: never stall the follow loop. Log and move on.
      skippedEnactments++;
      LOG.log(System.Logger.Level.WARNING, "RATIFY-monitor skipped epoch " + epoch + ": " + e);
      if (outcome == null) {
        // WS68: the tally itself threw, as it did for σ's asks (which then applied nothing), so
        // the lifetime the pre-block capture adopted goes back to the one before this boundary.
        currentGovActionLifetime = boundaryUndos.peekLast().priorGovActionLifetime();
        currentDRepActivity = boundaryUndos.peekLast().priorDRepActivity();
      }
      // WS57 L1: same reasoning as the missing-pulser branch above — the tally threw, so there is
      // no outcome for pruneRatified, but the committee-hot-key prune is independent of it.
      // #6379: the freeze this boundary's capture stored gets the retired-pool vote drop too.
      pruneRetiredPoolVotesFromFreeze(epoch);
      runPruneCommitteeHotKeysOnSkip(point);
      enterEpoch(epoch, Entry.SKIPPED);
      tapSkipped(epoch, point);
      return;
    }
    if (suspect != null) {
      try {
        suspectDecisionSink.accept(suspect, epoch); // C5-PP N1: before the epoch is entered
      } catch (RuntimeException sinkFailed) {
        LOG.log(
            System.Logger.Level.WARNING,
            "RATIFY-monitor: suspect-decision sink for epoch " + epoch + " failed: " + sinkFailed);
      }
    }
    enterEpoch(epoch, Entry.TALLIED);
    // HE-B1 flip hook (default no-op = monitor-only): when the operator has enabled the
    // soak-verified recurring enactment, apply the candidate pparams to the served state.
    // L-ENACT2: a throw here is a PARTIAL fan-out — some consumers may already hold the candidate —
    // so the candidate is kept and re-delivered on the next blocks rather than dropped for the
    // epoch.
    pendingEnact = new PendingEnact(epoch, computed.pparams(), 0);
    retryPendingEnact();
    // The RATIFY-enact shadow: after the enact sink, so `served` is what the consumers now hold.
    tapBoundary(epoch, point, computed);
  }

  /**
   * WS57 L1: run {@link #pruneCommitteeHotKeysOnSkip} for a boundary that skips {@code onOutcome}.
   * Best-effort, like every other hook {@link #applyBlock} calls: a throw here must not turn a
   * skipped-tally boundary into a stalled follow loop.
   */
  private void runPruneCommitteeHotKeysOnSkip(LedgerPoint point) {
    try {
      pruneCommitteeHotKeysOnSkip.accept(point);
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "RATIFY-monitor: committee hot-key prune at slot " + point.slot() + " skipped: " + e);
    }
  }

  /** L-ENACT2: (re-)deliver a pending candidate to every enact consumer; bounded. */
  private void retryPendingEnact() {
    PendingEnact p = pendingEnact;
    if (p == null) {
      return;
    }
    try {
      enactedVersion.accept(p.epoch(), Enact.protocolVersionOf(p.pparams()));
    } catch (RuntimeException shadowOnly) {
      // B1 is shadow only: an unreadable version or a failing tap changes nothing here.
    }
    try {
      enact.accept(p.epoch(), p.pparams());
      pendingEnact = null; // every consumer took it
    } catch (RuntimeException e) {
      int attempts = p.attempts() + 1;
      if (attempts < MAX_ENACT_ATTEMPTS) {
        pendingEnact = new PendingEnact(p.epoch(), p.pparams(), attempts);
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "RATIFY-monitor enact for epoch %d failed (attempt %d of %d); retrying on the next"
                    + " block: %s",
                p.epoch(), attempts, MAX_ENACT_ATTEMPTS, e));
        return;
      }
      pendingEnact = null;
      skippedEnactments++;
      chainStaleFromEpoch = Math.min(chainStaleFromEpoch, p.epoch()); // M1: consumers disagree
      logHealth(p.epoch(), "enactment abandoned");
      LOG.log(
          System.Logger.Level.ERROR,
          String.format(
              "RATIFY-monitor enact for epoch %d ABANDONED after %d attempts — the served pparams,"
                  + " validator and mempool may now DISAGREE: %s",
              p.epoch(), attempts, e));
      try {
        enactAbandonedSink.accept(p.epoch()); // C5-PP B2: those parameters are now unknown
      } catch (RuntimeException sinkFailed) {
        LOG.log(
            System.Logger.Level.WARNING,
            "RATIFY-monitor: abandoned-enact sink for epoch "
                + p.epoch()
                + " failed: "
                + sinkFailed);
      }
    }
  }

  /**
   * C5-PP N1: why the tally of the boundary into {@code epoch} may decide the protocol parameters
   * wrongly, or {@code null}. Only a boundary whose pulser tables a {@code ParameterChange} or a
   * {@code HardForkInitiation} can change them; for one that does, the inputs known to mislead the
   * tally are: a DRep tally FALLBACK (no DRep expiry tracked, so expired DReps count and a Yes
   * needs its proof — recorded under-ratifying on mainnet epoch 645, and an under-ratified action
   * can free a sibling or stop delaying another), an empty SPO stake distribution (every SPO
   * threshold then fails), a committee none of whose members has a hot key (no committee vote
   * can pass), and a partial σ (review-4 G2: the SPO and DRep stake are read from it).
   * The snapshot's own outcome is the ledger's and is never suspect. Reads the stored pulsers only;
   * computes no tally. Package-visible for the regression test.
   */
  synchronized String suspectTally(long epoch) {
    java.util.function.LongFunction<String> override = suspectDetectorForTesting;
    if (override != null) {
      return override.apply(epoch);
    }
    if (snapshotOutcome != null && snapshotOutcomeEpoch != null && snapshotOutcomeEpoch == epoch) {
      return null;
    }
    PulserFreeze tallied = talliedPulser(rememberedFreeze(epoch - 1), rememberedFreeze(epoch));
    if (tallied == null || tallied.gov() == null) {
      return null;
    }
    boolean parametersAtStake = false;
    for (Governance.ProposalProcedure p : tallied.gov().tabledProposals().values()) {
      if (p.action() instanceof Governance.GovAction.ParameterChange
          || p.action() instanceof Governance.GovAction.HardForkInitiation) {
        parametersAtStake = true;
        break;
      }
    }
    if (!parametersAtStake) {
      return null;
    }
    List<String> why = new ArrayList<>();
    if (!sigmaReady()) {
      why.add("the σ stake state is partial (the σ-fold census is not clean), and the SPO and DRep"
          + " stake are read from it");
    }
    if (!tallied.gov().drepActivity().tracked()) {
      why.add("the DRep tally is a FALLBACK (no DRep expiry tracked)");
    }
    Inputs in = tallied.inputs();
    if (in != null) {
      if (in.spoStakes() == null || in.spoStakes().isEmpty()) {
        why.add("the SPO stake distribution is empty");
      }
      CommitteeState c = in.committee();
      if (c != null
          && !c.members().isEmpty()
          && c.members().stream().noneMatch(m -> m.hotCredential().isPresent())) {
        why.add("no committee member has a hot key");
      }
    }
    return why.isEmpty()
        ? null
        : "the RATIFY monitor decided the boundary into epoch "
            + epoch
            + " (which tables a parameter change or hard fork) on inputs that can mislead it: "
            + String.join(", ", why);
  }

  /**
   * C5-PP review-3 F2: {@link #suspectTally} for the boundary path, never throwing: a diagnostic
   * must not turn a tallied boundary into a skip (which would discard its enactment). A detector
   * that throws leaves the decision unchecked, so the epoch is marked unknown instead.
   */
  private String suspectTallyOrUncheckable(long epoch) {
    try {
      return suspectTally(epoch);
    } catch (VirtualMachineError fatal) {
      throw fatal;
    } catch (RuntimeException detectorFailed) {
      LOG.log(
          System.Logger.Level.WARNING,
          "RATIFY-monitor: suspect-input check for epoch " + epoch + " failed: " + detectorFailed);
      return "the RATIFY monitor's inputs for the boundary into epoch "
          + epoch
          + " could not be checked ("
          + detectorFailed
          + ")";
    }
  }

  /**
   * C5-PP review-4 G2: whether σ, which the SPO and DRep stake of the tally are read from, is whole
   * (LedgerStateTracker#sigmaDependentStateReady: a clean σ-fold census). Wired by GovernanceBoot;
   * true when unwired.
   */
  private java.util.function.BooleanSupplier sigmaReadiness = () -> true;

  /** C5-PP review-4 G2: install {@link #sigmaReadiness}; {@code null} restores "ready". */
  synchronized void setSigmaReadiness(java.util.function.BooleanSupplier ready) {
    this.sigmaReadiness = ready == null ? () -> true : ready;
  }

  private boolean sigmaReady() {
    try {
      return sigmaReadiness.getAsBoolean();
    } catch (RuntimeException unreadable) {
      return false;
    }
  }

  /** C5-PP review-3 F2: a test hook replacing {@link #suspectTally}; null restores it. */
  private java.util.function.LongFunction<String> suspectDetectorForTesting;

  synchronized void setSuspectDetectorForTesting(java.util.function.LongFunction<String> d) {
    this.suspectDetectorForTesting = d;
  }

  /**
   * C5-PP N1: told (why, entering epoch) when {@link #suspectTally} names a tallied boundary.
   * Called under this monitor's lock. Default no-op.
   */
  private java.util.function.ObjLongConsumer<String> suspectDecisionSink = (why, epoch) -> {};

  /** C5-PP N1: install {@link #suspectDecisionSink}; {@code null} restores the no-op. */
  synchronized void setSuspectDecisionSink(java.util.function.ObjLongConsumer<String> sink) {
    this.suspectDecisionSink = sink == null ? (why, epoch) -> {} : sink;
  }

  /**
   * C5-PP B2: told the entering epoch of an enactment {@link #retryPendingEnact} gave up on, so a
   * consumer that judges under those parameters knows they may not be the chain's. Called under
   * this monitor's lock. Default no-op.
   */
  private java.util.function.LongConsumer enactAbandonedSink = epoch -> {};

  /** C5-PP B2: install {@link #enactAbandonedSink}; {@code null} restores the no-op. */
  synchronized void setEnactAbandonedSink(java.util.function.LongConsumer sink) {
    this.enactAbandonedSink = sink == null ? epoch -> {} : sink;
  }

  @Override
  public synchronized void rollbackTo(LedgerPoint point) {
    // WS58: a rollback that crosses a boundary puts back the relation, the committee and the
    // parameter array from before it, as the rest of the state is put back by its own journal.
    if (point != null) {
      requireRollbackWithinMemory(point); // AD30: refuse before any hook mutates a schedule
      try {
        rolledBackToEpoch.accept(epochs.epochOf(point.slot()));
      } catch (RuntimeException e) {
        LOG.log(
            System.Logger.Level.WARNING,
            "RATIFY-monitor: governed-parameter rollback hook failed at slot "
                + point.slot()
                + ": "
                + e);
      }
    }
    if (point != null) {
      // WS68: a capture whose block never reached applyBlock left its adoption unrecorded. It is
      // newer than every remembered boundary, so it is undone first.
      if (stagedLifetime != null && stagedLifetime.epoch() > epochs.epochOf(point.slot())) {
        currentGovActionLifetime = stagedLifetime.prior();
        currentDRepActivity = stagedLifetime.priorDRepActivity();
        stagedLifetime = null;
      }
      undoBoundariesAfter(point);
    }
    if (point != null && withdrawalsAnsweredEpoch > epochs.epochOf(point.slot())) {
      withdrawalsAnsweredEpoch = Long.MIN_VALUE; // WS58: the re-crossed boundary answers again
    }
    // Re-arm so a re-crossed boundary is re-monitored.
    if (point != null && epochs.epochOf(point.slot()) < lastMonitoredEpoch) {
      enterEpoch(epochs.epochOf(point.slot()), Entry.ROLLED_BACK);
      ShadowTap tap = shadowTap;
      if (tap != null) {
        try {
          tap.rolledBack(epochs.epochOf(point.slot()));
        } catch (VirtualMachineError fatal) {
          throw fatal;
        } catch (Throwable shadowOnly) {
          // shadow only
        }
      }
    }
    if (point != null) {
      long epoch = epochs.epochOf(point.slot());
      if (freezeEpochA > epoch) {
        freezeEpochA = Long.MIN_VALUE;
        freezeA = null;
      }
      if (freezeEpochB > epoch) {
        freezeEpochB = Long.MIN_VALUE;
        freezeB = null;
      }
      // A reorg across the boundary drops the pre-block snapshot so the replacement first block
      // freezes the restored end of the previous epoch. A point still inside the epoch keeps both.
      if (capturedThroughEpoch > epoch) {
        capturedThroughEpoch = epoch;
      }
      if (pendingEpoch > epoch) {
        pendingEpoch = Long.MIN_VALUE;
        pendingGov = null;
        pendingDelegation = null;
        pendingBase = null;
        pendingCommitteeHotKeys = null;
      }
      if (preBlockPParams != null && preBlockPParams.epoch() > epoch) {
        preBlockPParams = null; // N21: the replacement first block captures its own
      }
    }
    // L-ENACT2: a pending candidate for an epoch the rollback re-opened is recomputed when the
    // boundary is re-crossed, not re-delivered.
    if (pendingEnact != null && pendingEnact.epoch() > lastMonitoredEpoch) {
      pendingEnact = null;
    }
    if (pendingPrune != null && pendingPrune.epoch > lastMonitoredEpoch) {
      pendingPrune = null; // AD29: the boundary it belongs to was rolled back
    }
  }
}
