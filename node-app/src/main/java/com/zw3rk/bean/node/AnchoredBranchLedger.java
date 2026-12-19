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

import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.UtxoBlockDiff;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.CertStateSource;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.storage.LedgerHandle;
import java.util.AbstractMap;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongUnaryOperator;

/**
 * Judge an ordered candidate branch against the ledger state at its <b>exact</b> common ancestor,
 * reconstructed read-only from the retained history of the live trackers: the UTxO handle at that
 * point ({@link MultiForkUtxoSink#handleAt}), reward accounts and certificate state ({@link
 * LedgerStateTracker#lookupAt}, {@link LedgerStateTracker#certStateAt}), governance ({@link
 * GovernanceTracker#govStateAt}) and the protocol parameters effective for each block's epoch
 * ({@link BlockValidator#protocolParamsForEpoch}). Nothing live is mutated; the candidate state is
 * discarded when the call returns.
 *
 * <p>Fail-closed: when any state the branch needs is not retained at exactly that point, the answer
 * is {@link Outcome#STATE_UNAVAILABLE}, never a judgement against the live tip.
 *
 * <p>Shared by the single-peer {@link SinglePeerValidationWindow} (where it was written) and the
 * multi-peer {@link MultiPeerBranchLedgerGate} (L-A1). Header validation is deliberately not part
 * of this: the single-peer window runs its own {@link HeaderMonitor} candidate, and on {@code
 * --peers} each candidate header has already passed its peer's {@code PeerHeaderValidator}.
 *
 * <p><b>Protocol major.</b> Each block's validator is a {@link BlockValidator#forkForEpoch} fork,
 * armed with the parameters and the protocol major in force for that block's epoch (L-A4r). A block
 * in an epoch the live tip has not entered yet gets what that boundary enacts when it is already
 * decided: the snapshot's {@code futurePParams} for {@code bootstrapEpoch + 1} ({@link
 * BlockValidator#scheduleProtocolParams}), and the frozen pulser's decided parameters and major for
 * every later boundary ({@link BlockValidator#followFrozenPulser}, L-A4r-AHEAD). If that result is
 * not stored, the branch is {@link Outcome#STATE_UNAVAILABLE}. It is never judged under the latest
 * known parameters. ENFORCE then refuses and MONITOR counts, which is the gate's existing answer
 * for this outcome.
 *
 * <p><b>Endorser Block closures</b> (P10). On a node that folds certified closures when it adopts a
 * block, a branch block that certifies an Endorser Block is judged and folded with that closure:
 * the closure's transactions first, at the announce slot, then the block on the state after them. A
 * closure the node does not hold is {@link Outcome#CLOSURE_NOT_HELD}: the branch is not judged and
 * must not be adopted yet. There is no cardano-ledger rule to follow here; {@link BranchClosures}
 * says what the rule is and where it comes from.
 */
public final class AnchoredBranchLedger {

  private static final System.Logger LOG = System.getLogger(AnchoredBranchLedger.class.getName());

  /** The ledger's answer for the whole branch. */
  public enum Outcome {
    VALID,
    INVALID,
    STATE_UNAVAILABLE,
    /**
     * A block of the branch certifies an Endorser Block whose closure is not held, so the branch
     * could not be judged in full and was not judged at all. Not a verdict on the branch: a fetch
     * of the closure has been started, and the same branch is judged when it is next a candidate.
     * Until then it must not be adopted.
     */
    CLOSURE_NOT_HELD,
    /**
     * ZD8: the walk reached a block past the epoch boundary after the anchor. The state it needs
     * (reward payout, snapshot rotation, enactment, the committee) exists only once the epoch
     * transition has run, and the transition is not run on a candidate. The leading blocks, those
     * in the anchor's epoch, were judged (the {@link BlockJudge} saw each of them); the block and
     * everything after it were not. Not a verdict and not a divergence.
     *
     * <p>CN44: the one exception is the FIRST block of the branch when it starts the epoch right
     * after the anchor and the tracker holds a handle on its own transition at that anchor: it is
     * judged on that (see {@link #BOUNDARY_JUDGE_ENFORCE_PROPERTY}). Everything after it stays
     * unjudged: a candidate branch needs a copy of the full ledger state to be ticked past its own
     * leading blocks, and none exists (the live state is only ever rolled back by journal).
     *
     * <p>BF7: the multi-peer gate marks a fork held for this outcome (its judged blocks agreeing),
     * and the executor judges it block by block on the live state inside the switch, where the
     * transition is run ({@link ReorgCoordinator#reorgJudgedGuarded}). Without that a fork from a
     * pre-boundary ancestor is never adopted, however long it grows.
     */
    BOUNDARY_UNJUDGED
  }

  /** Judges one block with a validator forked onto the candidate state entering that block. */
  @FunctionalInterface
  public interface BlockJudge {
    /**
     * {@code false} stops the walk with {@link Outcome#INVALID}, or with {@link
     * Outcome#STATE_UNAVAILABLE} when the fork's parameters may not be the chain's (C5-PP, {@link
     * BlockValidator#protocolParamsUncertainty}).
     */
    boolean accept(BlockValidator fork, BlockValidator.BranchBlock block);

    /**
     * CN44: judge {@code block}, the first block past the epoch boundary, on {@code fork} pinned on
     * the tracker's transition, WITHOUT recording anything or deciding anything: {@code false}
     * means the judge would have refused it. The default has nothing to judge with and says it
     * would not refuse.
     */
    default boolean wouldAccept(BlockValidator fork, BlockValidator.BranchBlock block) {
      return true;
    }
  }

  /** CN44: {@code -Dcardano.bean.anchored.boundary.judge.enforce}, default false. */
  public static final String BOUNDARY_JUDGE_ENFORCE_PROPERTY =
      "cardano.bean.anchored.boundary.judge.enforce";

  /** CN44: first blocks past the boundary judged on the tracker's transition (either mode). */
  private final LongAdder boundaryLegsJudged = new LongAdder();

  /** CN44: of those, the ones the judge would refuse while the gate is off (admitted, counted). */
  private final LongAdder boundaryLegDisagreements = new LongAdder();

  /** CN44: first blocks past the boundary with no handle on the transition (left unjudged). */
  private final LongAdder boundaryLegsNoHandle = new LongAdder();

  /** CN44: whether a first block past the boundary is judged for real (default off). */
  private volatile boolean boundaryJudgeEnforce = Boolean.getBoolean(BOUNDARY_JUDGE_ENFORCE_PROPERTY);

  /** CN44 test and wiring seam: the gate, overriding the system property. */
  public AnchoredBranchLedger withBoundaryJudgeEnforce(boolean enforce) {
    this.boundaryJudgeEnforce = enforce;
    return this;
  }

  /** CN44: see {@link #boundaryLegsJudged}. */
  public long boundaryLegsJudged() {
    return boundaryLegsJudged.sum();
  }

  /** CN44: see {@link #boundaryLegDisagreements}. */
  public long boundaryLegDisagreements() {
    return boundaryLegDisagreements.sum();
  }

  /** CN44: see {@link #boundaryLegsNoHandle}. */
  public long boundaryLegsNoHandle() {
    return boundaryLegsNoHandle.sum();
  }

  private final MultiForkUtxoSink utxo;
  private final BlockValidator blocks;
  private final LedgerStateTracker accounts;
  private final GovernanceTracker governance;

  /**
   * The certified closures of a candidate branch. Null on a node whose adoption folds no closure
   * (every non-Leios composition): a branch is then judged on its ranking blocks alone, as that
   * node applies it.
   */
  private volatile BranchClosures closures;

  /**
   * ZD8: stop the walk at the first block past the anchor's epoch ({@link
   * Outcome#BOUNDARY_UNJUDGED}) instead of judging it against the anchor's pre-transition state
   * with only the committee masked. Off by default so a caller that has not been wired for the
   * outcome (the single-peer window) keeps its behaviour; the multi-peer gate switches it on.
   */
  private volatile boolean boundaryCut;

  /**
   * @param utxo the selected-fork UTxO sink whose retained handles supply the ancestor UTxO
   * @param blocks the configured validator every per-block fork copies its posture from
   * @param accounts reward-account and certificate history; null ⇒ any branch touching them is
   *     unavailable
   * @param governance governance history; null ⇒ any branch carrying governance is unavailable
   */
  public AnchoredBranchLedger(
      MultiForkUtxoSink utxo,
      BlockValidator blocks,
      LedgerStateTracker accounts,
      GovernanceTracker governance) {
    this.utxo = utxo;
    this.blocks = blocks;
    this.accounts = accounts;
    this.governance = governance;
  }

  /**
   * Judge certified Endorser Block closures with the branch (P10). Set once at wiring time, and
   * only where the node's UTxO fold applies closures; null keeps the ranking-block-only judge.
   */
  public AnchoredBranchLedger withClosures(BranchClosures branchClosures) {
    this.closures = branchClosures;
    return this;
  }

  /** Cut the walk at the epoch boundary after the anchor (ZD8). Set once at wiring time. */
  public AnchoredBranchLedger withBoundaryCut() {
    this.boundaryCut = true;
    return this;
  }

  /**
   * The closures this judge folds, or null. X20: the gate's forward judge folds the same ones, so a
   * chunk is judged on the same state whether it extends our tip or forks below it.
   */
  BranchClosures closures() {
    return closures;
  }

  /** The point the UTxO sink is currently applied at — the anchor of a bootstrap branch. */
  Optional<LedgerPoint> appliedPoint() {
    return utxo == null ? Optional.empty() : utxo.appliedPoint();
  }

  /**
   * Whether the live UTxO has applied this exact parent.
   * ChainDb publishes before derived sinks finish, so its tip alone cannot establish this.
   */
  boolean liveStateAt(LedgerPoint parent) {
    return parent != null && appliedPoint().filter(parent::equals).isPresent();
  }

  /**
   * Walk {@code branch} (oldest first) from {@code anchor}, forking a validator onto the candidate
   * state entering each block and asking {@code judge} about it, then folding the block into the
   * candidate UTxO, accounts, governance and certificate state.
   *
   * @param epochOfSlot maps each block's slot to the epoch whose parameters apply to it
   */
  public Outcome judge(
      LedgerPoint anchor,
      List<BlockValidator.BranchBlock> branch,
      LongUnaryOperator epochOfSlot,
      BlockJudge judge) {
    return judge(anchor, branch, epochOfSlot, judge, null);
  }

  /**
   * As {@link #judge(LedgerPoint, List, LongUnaryOperator, BlockJudge)}. A null {@code timing}
   * skips the clock. Otherwise the time in this method that is not phase-1 or phase-2 (those are
   * recorded by {@code judge} when it calls the timed branch judge) is state reconstruction.
   */
  Outcome judge(
      LedgerPoint anchor,
      List<BlockValidator.BranchBlock> branch,
      LongUnaryOperator epochOfSlot,
      BlockJudge judge,
      MultiPeerGateTiming timing) {
    return judge(anchor, branch, epochOfSlot, judge, timing, null);
  }

  /**
   * As {@link #judge(LedgerPoint, List, LongUnaryOperator, BlockJudge, MultiPeerGateTiming)}. A
   * null {@code diag} judges exactly as before. Otherwise every {@link Outcome#STATE_UNAVAILABLE}
   * return records the failing lookup and every store's retained range at that moment; nothing
   * else records anything.
   */
  Outcome judge(
      LedgerPoint anchor,
      List<BlockValidator.BranchBlock> branch,
      LongUnaryOperator epochOfSlot,
      BlockJudge judge,
      MultiPeerGateTiming timing,
      AncestorDiag diag) {
    if (timing == null) {
      return judgeUntimed(anchor, branch, epochOfSlot, judge, diag);
    }
    long phaseBefore = timing.phaseNanos();
    long started = System.nanoTime();
    try {
      return judgeUntimed(anchor, branch, epochOfSlot, judge, diag);
    } finally {
      long wall = System.nanoTime() - started;
      long phase = timing.phaseNanos() - phaseBefore;
      timing.addReconstruct(Math.max(0L, wall - phase));
    }
  }

  private Outcome judgeUntimed(
      LedgerPoint anchor,
      List<BlockValidator.BranchBlock> branch,
      LongUnaryOperator epochOfSlot,
      BlockJudge judge) {
    return judgeUntimed(anchor, branch, epochOfSlot, judge, null);
  }

  private Outcome judgeUntimed(
      LedgerPoint anchor,
      List<BlockValidator.BranchBlock> branch,
      LongUnaryOperator epochOfSlot,
      BlockJudge judge,
      AncestorDiag diag) {
    if (utxo == null || blocks == null || anchor == null || epochOfSlot == null) {
      noteUnavailable(diag, "wiring", anchor, branch, epochOfSlot);
      if (diag != null) {
        diag.range(
            "detail",
            "utxo="
                + (utxo == null ? "null" : "wired")
                + " blocks="
                + (blocks == null ? "null" : "wired")
                + " schedule="
                + (epochOfSlot == null ? "null" : "wired"));
      }
      return Outcome.STATE_UNAVAILABLE;
    }
    // P10: each block is one leg, and a block certifying an Endorser Block is two: the closure,
    // then the block. Everything below reads the transactions of the legs, so the state looked up
    // at the anchor covers what the closures touch.
    BranchClosures leios = closures;
    List<BranchClosures.Certified> certified = null;
    if (leios != null) {
      BranchClosures.Resolved resolved = leios.resolve(anchor, branch);
      if (resolved.refusal() != null) {
        return resolved.refusal();
      }
      certified = resolved.byBlock();
    }
    List<Leg> legs = legsOf(branch, certified);
    List<ConwayBlockBody> bodies = legs.stream().map(leg -> leg.judged().body()).toList();
    // ZD9: a raw-parts Dijkstra hierarchy is judged and folded, so the state its levels read is
    // collected too (BlockHierarchyJudge#judgedTransactions names the levels of such a tx).
    TxLevelProjection levels = TxLevelProjection.active();
    LeiosPrototype generation = blocks.judgedGeneration();
    Set<Credential> touchedAccounts = collectAccounts(bodies, levels, generation);
    Set<String> touchedPools = collectPools(bodies, levels, generation);
    Optional<RewardAccountView.Accounts> accountBase =
        touchedAccounts.isEmpty()
            ? Optional.of(new RewardAccountView.Accounts(Set.of(), Map.of(), 0L))
            : accounts == null ? Optional.empty() : accounts.lookupAt(anchor, touchedAccounts);
    if (accountBase.isEmpty()
        || !accountBase.orElseThrow().queried().containsAll(touchedAccounts)) {
      // ZD9: a credential the branch reads that the anchor view did not resolve is unavailable
      // state, never "not registered".
      noteUnavailable(diag, "accounts.lookupAt", anchor, branch, epochOfSlot);
      return Outcome.STATE_UNAVAILABLE;
    }

    boolean touchesGovernance =
        bodies.stream()
            .flatMap(body -> body.transactions().stream())
            .filter(ConwayBlockBody.BlockTransaction::valid)
            .flatMap(bt -> BlockHierarchyJudge.judgedTransactions(bt, levels, generation).stream())
            .anyMatch(tx -> !tx.governance().isEmpty());
    Optional<GovState> candidateGov =
        governance == null ? Optional.empty() : governance.govStateAt(anchor);
    if (touchesGovernance && candidateGov.isEmpty()) {
      noteUnavailable(diag, "governance.govStateAt", anchor, branch, epochOfSlot);
      return Outcome.STATE_UNAVAILABLE;
    }

    // P9: every fork below reads its certificate state from this ONE snapshot (BlockValidator
    // wires it as CertStateSource.fixed, which answers every request with the same value), so it
    // must already hold what a block asks a live source for. That is more than the reward
    // accounts: it is also the DRep of each reg_drep and unreg_drep, whose recorded deposit an
    // unreg_drep must refund exactly (Conway GovCert.hs:234-242).
    Set<Credential> certCredentials =
        collectCertCredentials(bodies, touchedAccounts, levels, generation);
    boolean touchesCertState = !touchedPools.isEmpty() || !certCredentials.isEmpty();
    CertState certState0 = null;
    Optional<CertState> candidateCerts =
        accounts == null
            ? Optional.empty()
            : accounts.certStateAt(anchor, certCredentials, touchedPools);
    if (touchesCertState && candidateCerts.isEmpty()) {
      noteUnavailable(diag, "certs.certStateAt", anchor, branch, epochOfSlot);
      return Outcome.STATE_UNAVAILABLE;
    }

    // NDC-B18: the committee rules judge the committee of the branch's ANCHOR, not the live tip's:
    // it
    // rides in the candidate's certificate state, where the tag-14/15 certificates of the branch's
    // blocks fold into it like every other certificate effect.
    if (blocks.committeeWired() && readsCommitteeState(bodies, levels, generation)) {
      // NDC-B18 fix4 (m3): only on top of a candidate certificate state. Without one (no account
      // source: test and boot shapes) the leg carries none, every certificate rule abstains, and a
      // hand-made empty state is not invented for the committee to ride in.
      certState0 =
          candidateCerts.map(c -> c.withCommittee(blocks.committeeAt(anchor))).orElse(null);
    }
    Optional<LedgerHandle> exactAnchor = utxo.handleAt(anchor);
    if (exactAnchor.isEmpty()) {
      noteUnavailable(diag, "utxo.handleAt", anchor, branch, epochOfSlot);
      return Outcome.STATE_UNAVAILABLE;
    }
    LedgerHandle handle = exactAnchor.orElseThrow();
    CandidateAccounts candidateAccounts = new CandidateAccounts(accountBase.orElseThrow());
    GovState gov = candidateGov.orElse(null);
    CertState certState = certState0 != null ? certState0 : candidateCerts.orElse(null);
    long anchorEpoch = epochOfSlot.applyAsLong(anchor.slot());
    // The UTxO a leg is judged on. It is the candidate handle, except for a certifying block,
    // which is judged on the handle with its closure applied.
    LedgerHandle view = handle;
    int legIndex = -1;
    for (Leg leg : legs) {
      legIndex++;
      BlockValidator.BranchBlock block = leg.judged();
      ConwayBlockBody body = block.body();
      long epoch = epochOfSlot.applyAsLong(block.slot());
      Optional<ProtocolParams> effectiveParams = blocks.protocolParamsForEpoch(epoch);
      // L-A4r: the fork carries the parameters AND the protocol major in force for this block's
      // epoch, not the ones enacted on the live tip now.
      // CN44: the one block past the boundary that can be judged on the tracker's own transition is
      // the first of the branch, whose parent is the anchor, in the epoch right after it (the
      // transition is a function of the chain up to that parent).
      boolean boundaryLeg =
          boundaryCut
              && epoch > anchorEpoch
              && legIndex == 0
              && !leg.closureOnly()
              && leg.closure().isEmpty()
              && epoch == anchorEpoch + 1;
      if (boundaryCut && epoch > anchorEpoch && !boundaryLeg) {
        // ZD8: the epoch transition is not run on a candidate, so a block past the anchor's epoch
        // would meet accounts, governance, certificate state and a committee from before the
        // boundary. Judging it would report false divergences, so the walk stops here; the legs
        // before it were judged. Upstream always ticks the ledger through the boundary before it
        // applies the first block of the new epoch (applyChainTick).
        return Outcome.BOUNDARY_UNJUDGED;
      }
      // NDC-B18: without the cut the epoch transition is not run on a candidate, so a block past
      // the anchor's epoch meets a committee the boundary may have changed: it is judged against
      // none.
      boolean pastAnchorEpoch = certState != null && epoch > anchorEpoch;
      CertState forkCerts =
          pastAnchorEpoch
              ? certState.withCommittee(ConstitutionalCommitteeState.UNKNOWN)
              : certState;
      Optional<BlockValidator> fork =
          blocks.forkForEpoch(epoch, new HandleUtxoMap(view), candidateAccounts, gov, forkCerts);
      if (effectiveParams.isEmpty()) {
        noteUnavailable(
            diag,
            "params.protocolParamsForEpoch(epoch=" + epoch + ")",
            anchor,
            branch,
            epochOfSlot);
        return Outcome.STATE_UNAVAILABLE;
      }
      if (fork.isEmpty()) {
        noteUnavailable(
            diag, "validator.forkForEpoch(epoch=" + epoch + ")", anchor, branch, epochOfSlot);
        return Outcome.STATE_UNAVAILABLE;
      }
      ProtocolParams params = effectiveParams.orElseThrow();
      BlockValidator validator = fork.orElseThrow();
      if (boundaryLeg) {
        // CN44. Read-only: the fork reads the handle on the transition the tracker already ran
        // (BlockValidator#pinBoundaryParent); nothing is ticked, and nothing live is touched.
        if (!blocks.pinBoundaryParent(validator, anchor, anchorEpoch)) {
          boundaryLegsNoHandle.increment();
          return Outcome.BOUNDARY_UNJUDGED;
        }
        boundaryLegsJudged.increment();
        if (!boundaryJudgeEnforce) {
          // Count first: admit as before (the walk stops here, unjudged), and say what the judge
          // would have done.
          if (!judge.wouldAccept(validator, block)) {
            boundaryLegDisagreements.increment();
            LOG.log(
                System.Logger.Level.WARNING,
                "CN44 anchored-branch boundary judge DISAGREES (gate off, branch admitted as"
                    + " before): the block at slot "
                    + block.slot()
                    + " starting epoch "
                    + epoch
                    + " would be refused on the state after the epoch transition; disagreements="
                    + boundaryLegDisagreements.sum()
                    + " judged="
                    + boundaryLegsJudged.sum());
          }
          return Outcome.BOUNDARY_UNJUDGED;
        }
      }
      if (!judge.accept(validator, block)) {
        // C5-PP: refused under parameters that may not be the chain's is not a verdict.
        String uncertainty = validator.protocolParamsUncertainty(epoch);
        if (uncertainty != null) {
          noteUnavailable(
              diag, "params.uncertain(epoch=" + epoch + ")", anchor, branch, epochOfSlot);
          if (diag != null) {
            diag.range("detail", uncertainty);
          }
          return Outcome.STATE_UNAVAILABLE;
        }
        countBoundaryAbstention(blocks, body, levels, generation, pastAnchorEpoch);
        return Outcome.INVALID;
      }
      countBoundaryAbstention(blocks, body, levels, generation, pastAnchorEpoch);
      for (ConwayBlockBody.BlockTransaction transaction : body.transactions()) {
        if (!transaction.valid()) {
          continue;
        }
        // A transaction this era's decoder refused has no content to fold into the candidate
        // overlays, and refusing the whole branch for it would stop the node following a chain the
        // network accepted (the wedge the containment exists to end): judgedTransactions names
        // nothing for it. A raw-parts hierarchy names its levels (ZD9), which are folded in order.
        for (Transaction tx :
            BlockHierarchyJudge.judgedTransactions(transaction, levels, generation)) {
          candidateAccounts.apply(tx);
          if (gov != null && !tx.governance().isEmpty()) {
            gov = gov.applyTx(tx.txId(), tx.governance());
          }
          if (certState != null && !tx.certificates().isEmpty()) {
            certState =
                certState.applyCertificates(
                    tx.certificates(), params.keyDeposit(), params.poolDeposit(), 0L);
          }
        }
      }
      if (leg.closureOnly()) {
        // The closure leg: the certifying block is judged on the state after it. The candidate
        // handle moves once, below, by the one diff the adopting fold applies for this block.
        view = handle.apply(UtxoBlockDiff.of(NO_TRANSACTIONS, leg.closure()), leg.foldedAt());
        continue;
      }
      handle =
          leg.closure().isEmpty()
              ? handle.apply(UtxoBlockDiff.of(body), block.slot())
              : handle.apply(UtxoBlockDiff.of(body, leg.closure()), block.slot());
      view = handle;
    }
    return Outcome.VALID;
  }

  /**
   * Record a {@link Outcome#STATE_UNAVAILABLE} return in {@code diag}: the failing lookup plus
   * the branch context and every wired store's retained range at that moment. A null {@code diag}
   * records nothing. Reads never mutate a store; an unreadable store records as such instead of
   * throwing, so the diagnostic can never change the outcome.
   */
  private void noteUnavailable(
      AncestorDiag diag,
      String step,
      LedgerPoint anchor,
      List<BlockValidator.BranchBlock> branch,
      LongUnaryOperator epochOfSlot) {
    if (diag == null) {
      return;
    }
    diag.fail(step);
    StringBuilder branchCtx = new StringBuilder();
    branchCtx.append("n=").append(branch == null ? "null" : branch.size());
    try {
      if (anchor != null) {
        branchCtx.append(" anchorSlot=").append(anchor.slot());
      }
      if (anchor != null && epochOfSlot != null) {
        branchCtx.append(" anchorEpoch=").append(epochOfSlot.applyAsLong(anchor.slot()));
      }
      if (branch != null && !branch.isEmpty() && epochOfSlot != null) {
        long first = Long.MAX_VALUE;
        long last = Long.MIN_VALUE;
        for (BlockValidator.BranchBlock block : branch) {
          long epoch = epochOfSlot.applyAsLong(block.slot());
          if (epoch < first) {
            first = epoch;
          }
          if (epoch > last) {
            last = epoch;
          }
        }
        branchCtx.append(" blockEpochs=[").append(first).append("..").append(last).append(']');
      }
    } catch (RuntimeException unreadable) {
      branchCtx.append(" epochs=unreadable:").append(unreadable);
    }
    diag.range("branch", branchCtx.toString());
    if (utxo != null) {
      diag.range("utxo", readRange(utxo::diagRetainedRange));
    }
    if (accounts != null) {
      diag.range("accounts", readRange(accounts::diagRetainedRange));
    }
    if (governance != null) {
      diag.range("gov", readRange(governance::diagRetainedRange));
    }
    if (blocks != null) {
      diag.range("params", readRange(blocks::diagParamsRange));
    }
  }

  private static String readRange(java.util.function.Supplier<String> read) {
    try {
      String range = read.get();
      return range == null ? "unreadable" : range;
    } catch (RuntimeException unreadable) {
      return "unreadable: " + unreadable;
    }
  }

  private static final ConwayBlockBody NO_TRANSACTIONS = new ConwayBlockBody(List.of());

  /**
   * One judged step of a branch.
   *
   * @param judged what the block judge is shown: a branch block, or the judged transactions of a
   *     closure as a block at the Endorser Block's announce slot
   * @param closure the closure entries the adopting fold applies with this step's block; empty for
   *     a block that certifies nothing
   * @param closureOnly true for the closure step of a certifying block; its block step follows
   * @param foldedAt the slot of the block whose fold applies {@code closure}
   */
  private record Leg(
      BlockValidator.BranchBlock judged,
      List<byte[]> closure,
      boolean closureOnly,
      long foldedAt) {}

  /**
   * The legs of {@code branch}. With no closures (a null list, or a block that certifies nothing) a
   * block is one leg and the walk is the one this class made before P10. A certifying block whose
   * closure applies anything gets the closure leg first: the closure is applied to the parent's
   * state and the block to the state after it (see {@link BranchClosures}), and its transactions
   * are judged at the announce slot, the slot the Endorser Block was built and voted on at, so a
   * validity interval that ends before the certifying block does not refuse them.
   */
  private static List<Leg> legsOf(
      List<BlockValidator.BranchBlock> branch, List<BranchClosures.Certified> certified) {
    List<Leg> legs = new java.util.ArrayList<>(branch.size());
    for (int i = 0; i < branch.size(); i++) {
      BlockValidator.BranchBlock block = branch.get(i);
      BranchClosures.Certified closure = certified == null ? null : certified.get(i);
      if (closure == null) {
        legs.add(new Leg(block, List.of(), false, block.slot()));
        continue;
      }
      if (!closure.toApply().isEmpty()) {
        legs.add(
            new Leg(
                BlockValidator.BranchBlock.closureLeg(
                    closure.eb().announceSlot(), block.hash(), closure.judged()),
                closure.toApply(),
                true,
                block.slot()));
      }
      legs.add(new Leg(block, closure.toApply(), false, block.slot()));
    }
    return legs;
  }

  /**
   * The abstention is a judgement left out, so it is counted where the leg path of the same
   * validator counts its own (BlockValidator#boundaryAbstained): one per transaction that reads the
   * committee state. NDC-B18 fix4 (m4) / AD1: only for a leg that was judged (accepted or INVALID);
   * a STATE_UNAVAILABLE leg, including the C5-PP uncertainty arm, judges nothing and abstains from
   * nothing, so the caller counts only after that arm has been passed.
   */
  private static void countBoundaryAbstention(
      BlockValidator blocks,
      ConwayBlockBody body,
      TxLevelProjection levels,
      LeiosPrototype generation,
      boolean pastAnchorEpoch) {
    if (pastAnchorEpoch && blocks.committeeWired()) {
      blocks.noteBoundaryAbstained(committeeReaders(body, levels, generation));
    }
  }

  /** The chain-valid transactions and hierarchy levels of {@code body} that read the committee. */
  private static long committeeReaders(
      ConwayBlockBody body, TxLevelProjection levels, LeiosPrototype generation) {
    long readers = 0;
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      if (!bt.valid()) {
        continue;
      }
      for (Transaction tx : BlockHierarchyJudge.judgedTransactions(bt, levels, generation)) {
        if (LedgerValidator.readsCommitteeState(tx)) {
          readers++;
        }
      }
    }
    return readers;
  }

  /** Whether a chain-valid transaction or hierarchy level of {@code bodies} reads the committee. */
  private static boolean readsCommitteeState(
      List<ConwayBlockBody> bodies, TxLevelProjection levels, LeiosPrototype generation) {
    for (ConwayBlockBody body : bodies) {
      for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
        if (!bt.valid()) {
          continue;
        }
        for (Transaction tx : BlockHierarchyJudge.judgedTransactions(bt, levels, generation)) {
          if (LedgerValidator.readsCommitteeState(tx)) {
            return true;
          }
        }
      }
    }
    return false;
  }

  static Set<Credential> collectAccounts(
      List<ConwayBlockBody> bodies, TxLevelProjection levels, LeiosPrototype generation) {
    Set<Credential> credentials = new LinkedHashSet<>();
    for (ConwayBlockBody body : bodies) {
      for (ConwayBlockBody.BlockTransaction blockTransaction : body.transactions()) {
        if (!blockTransaction.valid()) {
          continue;
        }
        // An undecodable transaction names nothing we can read; a raw-parts hierarchy names its
        // levels (ZD9).
        for (Transaction transaction :
            BlockHierarchyJudge.judgedTransactions(blockTransaction, levels, generation)) {
          for (Transaction.Withdrawal withdrawal : transaction.withdrawalEntries()) {
            Credential credential = Addresses.rewardAccountCredential(withdrawal.rewardAccount());
            if (credential != null) {
              credentials.add(credential);
            }
          }
          // The stake credentials the registration rules judge the certificates against — the
          // same union the forward path resolves (LedgerValidator.openAccountsPass): a
          // delegation reads its delegator's registration too (Cert.DelegStaking), so a
          // standalone delegation with no withdrawal still needs its account at the anchor.
          // Resolving fewer here than the fork's block path judges is a false divergence:
          // requireStakeRegistrations refuses with "reward-account state does not cover".
          LedgerValidator.collectStakeCredentials(transaction, credentials);
          // A Dijkstra direct deposit is paid into its account after the certificates, and an
          // account_balance_intervals level reads its accounts without changing them: both
          // need their accounts resolved at the anchor, as on the forward path.
          for (Transaction.DirectDeposit deposit : transaction.directDeposits()) {
            Credential credential = Addresses.rewardAccountCredential(deposit.rewardAccount());
            if (credential != null) {
              credentials.add(credential);
            }
          }
          credentials.addAll(transaction.accountReads());
          for (com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure proposal :
              transaction.governanceProposals()) {
            Credential credential = Addresses.rewardAccountCredential(proposal.rewardAccount());
            if (credential != null) {
              credentials.add(credential);
            }
          }
        }
      }
    }
    return credentials;
  }

  /**
   * The credentials whose certificate state at the anchor the branch can read: the reward accounts
   * of {@link #collectAccounts}, and what {@link CertStateSource#credentialsFor} names for the
   * branch's transactions. The second set is the one a block asks a live certificate source for.
   * Using it here keeps the fixed snapshot from covering less than that request: it adds the DRep
   * credential of every {@code reg_drep} and {@code unreg_drep}, which is not a reward account and
   * so stays out of the reward-account lookup.
   */
  static Set<Credential> collectCertCredentials(
      List<ConwayBlockBody> bodies,
      Set<Credential> touchedAccounts,
      TxLevelProjection levels,
      LeiosPrototype generation) {
    Set<Credential> credentials = new LinkedHashSet<>(touchedAccounts);
    for (ConwayBlockBody body : bodies) {
      for (ConwayBlockBody.BlockTransaction blockTransaction : body.transactions()) {
        if (!blockTransaction.valid()) {
          continue; // as in collectAccounts: its certificates are neither read nor applied
        }
        credentials.addAll(
            CertStateSource.credentialsFor(
                BlockHierarchyJudge.judgedTransactions(blockTransaction, levels, generation)));
      }
    }
    return credentials;
  }

  /**
   * The pool ids whose certificate state at the anchor the branch can read: what {@link
   * CertStateSource#poolIdsFor} names for the branch's transactions, which is the set a block asks
   * a live certificate source for. That is every pool a transaction registers, and every stake pool
   * that votes (NDC-4, VotersDoNotExist: Gov.hs knownStakePools). The fixed snapshot a candidate
   * fork reads (P9) must hold the latter too, else GOV_VOTERS_EXIST sees a registered voting pool
   * as absent on every candidate branch.
   */
  static Set<String> collectPools(
      List<ConwayBlockBody> bodies, TxLevelProjection levels, LeiosPrototype generation) {
    Set<String> pools = new LinkedHashSet<>();
    for (ConwayBlockBody body : bodies) {
      for (ConwayBlockBody.BlockTransaction blockTransaction : body.transactions()) {
        if (!blockTransaction.valid()) {
          continue; // as in collectCertCredentials: its certificates and votes are never applied
        }
        pools.addAll(
            CertStateSource.poolIdsFor(
                BlockHierarchyJudge.judgedTransactions(blockTransaction, levels, generation)));
      }
    }
    return pools;
  }

  /** Reward-account overlay retained across all blocks of one candidate branch. */
  static final class CandidateAccounts implements RewardAccountView {
    private final RewardAccountView.Accounts base;
    private final RewardAccountView.Overlay overlay;

    CandidateAccounts(RewardAccountView.Accounts base) {
      this.base = base;
      this.overlay = new RewardAccountView.Overlay(base);
    }

    void apply(Transaction transaction) {
      overlay.applyValidated(transaction);
    }

    @Override
    public Accounts lookup(Collection<Credential> credentials) {
      // ZD9: claim coverage only for what the anchor view resolved (or the branch itself
      // registered); a credential outside both is unresolved, not "not registered".
      Set<Credential> queried = new LinkedHashSet<>();
      Map<Credential, Long> balances = new LinkedHashMap<>();
      for (Credential credential : new LinkedHashSet<>(credentials)) {
        boolean registered = overlay.isRegistered(credential);
        if (registered || base.covers(credential)) {
          queried.add(credential);
        }
        if (registered) {
          balances.put(credential, overlay.balanceOf(credential));
        }
      }
      return new Accounts(queried, balances, base.version());
    }

    @Override
    public long accountsVersion() {
      return base.version();
    }
  }

  /** On-demand, read-only Map adapter over one immutable candidate handle. */
  private static final class HandleUtxoMap extends AbstractMap<Transaction.Input, UtxoEntry> {
    private final LedgerHandle handle;

    HandleUtxoMap(LedgerHandle handle) {
      this.handle = handle;
    }

    @Override
    public UtxoEntry get(Object key) {
      if (!(key instanceof Transaction.Input input)) {
        return null;
      }
      return handle.get(input.txId(), input.index()).map(ConwayTx::decodeTxOutEntry).orElse(null);
    }

    @Override
    public boolean containsKey(Object key) {
      return get(key) != null;
    }

    @Override
    public int size() {
      throw new UnsupportedOperationException("candidate LedgerHandle view is lookup-only");
    }

    @Override
    public boolean isEmpty() {
      throw new UnsupportedOperationException("candidate LedgerHandle view is lookup-only");
    }

    @Override
    public Set<Entry<Transaction.Input, UtxoEntry>> entrySet() {
      throw new UnsupportedOperationException("candidate LedgerHandle view is lookup-only");
    }
  }
}
