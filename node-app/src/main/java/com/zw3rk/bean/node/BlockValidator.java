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
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.consensus.NonSegregatedBlockBody;
import com.zw3rk.bean.consensus.leios.DijkstraBlock;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.BoundaryViewHandle;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.CertStateSource;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovStateChecks;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.OverlayUtxoMap;
import com.zw3rk.bean.ledger.conway.Phase2ReuseCache;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.ScriptContextBuilder;
import com.zw3rk.bean.ledger.conway.ScriptPurposePlan;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.TickedLedgerView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxInputPlan;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.Witnessing;
import com.zw3rk.bean.ledger.dijkstra.DijkstraExUnits;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.blockfetch.FetchedBlockVerifier;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.plutus.uplc.ExBudget;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongFunction;
import java.util.function.Supplier;

/**
 * Phase-1 validation of an <b>adopted</b> block's transactions against the live UTxO — the
 * follow-path complement to the mempool's admission validation (CONS-2). The follow loop currently
 * applies a followed block's UTxO diffs without re-checking witnesses / value conservation /
 * inputs; a malicious peer (absent header validation, CONS-1) could thereby get bean to adopt a
 * block whose transactions the network rejects.
 *
 * <p><b>Mode.</b> This runs in {@code monitor} mode by default: it <em>detects and reports</em>
 * divergences (each tx in an adopted block that bean's phase-1 would reject) without blocking
 * adoption, so an operator/soak can confirm bean's phase-1 agrees with the network on real blocks
 * before {@code enforce} mode (reject the block) is switched on. Enforcing before that confirmation
 * risks halting the node on a valid block if any phase-1 rule here is subtly stricter than the
 * network (e.g. a check that depends on ledger state bean does not yet track — see TX-5/6/7); the
 * known reject-divergences (e.g. pool-registration conservation, TX-11) have been removed, and the
 * checks that depend on untracked state degrade gracefully, but a live cross-check is the gate for
 * enforcement.
 *
 * <p>Validation is read-only: it runs over a throwaway {@link OverlayUtxoMap} layered on the live
 * view, never mutating it (the actual application stays the {@code BlockSink}'s job). Phase-2
 * scripts are evaluated ({@link Phase2Validator}) over an evolving working overlay that folds each
 * transaction's outputs in turn, so intra-block Plutus spends resolve. Whether a phase-2
 * disagreement rejects the block is configured separately ({@link #setPhase2Enforce}; production
 * wiring resolves it in {@code SnapshotBoot} via {@code EnforcementPosture}): a plainly constructed
 * validator is monitor-only and trusts the chain's {@code is_valid} flag, which is only sound once
 * header validation (CONS-1) guarantees the block was legitimately produced.
 */
public final class BlockValidator {

  private static final HexFormat HEX = HexFormat.of();
  private static final System.Logger LOG = System.getLogger(BlockValidator.class.getName());
  private static final java.util.concurrent.atomic.LongAdder DIJKSTRA_PHASE2_REFUSALS =
      new java.util.concurrent.atomic.LongAdder();

  public static long dijkstraPhase2RefusalCount() {
    return DIJKSTRA_PHASE2_REFUSALS.sum();
  }

  private static final java.util.concurrent.atomic.LongAdder CONWAY_PHASE2_REFUSALS =
      new java.util.concurrent.atomic.LongAdder();

  public static long conwayPhase2RefusalCount() {
    return CONWAY_PHASE2_REFUSALS.sum();
  }

  private void recordConwayPhase2Refusal(String reason) {
    LOG.log(
        System.Logger.Level.WARNING,
        "block Conway phase-2 " + (phase2Enforce ? "refusal: " : "monitor divergence: ") + reason);
  }

  private void recordDijkstraPhase2Refusal(String reason) {
    LOG.log(
        System.Logger.Level.WARNING,
        "block Dijkstra phase-2 "
            + (phase2Enforce ? "refusal: " : "monitor divergence: ")
            + reason);
  }

  /**
   * One increment per refused block, per arm that contributed a rejecting line. A block judged by
   * the branch gate and again here counts only this refusal. NOT JUDGED lines reject under
   * enforcement, so they count too. Several transactions on one arm still count once.
   */
  private void countPhase2BlockRefusal(ConwayBlockBody body, List<String> phase2) {
    boolean conway = false;
    boolean dijkstra = false;
    for (String line : phase2) {
      int colon = line.indexOf(':');
      if (colon <= 0) continue;
      String id = line.substring(0, colon);
      for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
        if (!HEX.formatHex(bt.tx().txId()).equals(id)) continue;
        if (bt.decoded()) conway = true;
        else dijkstra = true;
        break;
      }
    }
    if (conway) CONWAY_PHASE2_REFUSALS.increment();
    if (dijkstra) DIJKSTRA_PHASE2_REFUSALS.increment();
  }

  private final Map<Transaction.Input, UtxoEntry> liveView;

  // The protocol parameters bean validates against. Refreshed live when governance enacts a
  // ParameterChange (see refreshProtocolParams), so checks that depend on a pparam — notably the
  // GOV ProposalDepositIncorrect check (govActionDeposit) — track the network rather than staying
  // frozen at the snapshot's value. volatile: the follow thread updates it at an enactment and
  // reads it per block; a reference write/read is atomic.
  private volatile ProtocolParams pparams;

  /**
   * Bounded, exact enactment timeline used by speculative forks that cross an epoch boundary. The
   * floor entry is the parameters effective for that epoch. The initial entry applies from the
   * bootstrap point until an explicitly recorded enactment supersedes it; retaining k+1 changes is
   * sufficient for every branch ChainDb is willing to adopt while keeping memory bounded.
   */
  private static final int MAX_PPARAM_HISTORY = 2_161;

  private final NavigableMap<Long, ProtocolParams> protocolParamsByEpoch = new TreeMap<>();

  /** L-A4r: the protocol major enacted on entry to each epoch (see {@link #forkForEpoch}). */
  private final NavigableMap<Long, Integer> enactedMajorByEpoch = new TreeMap<>();

  /** L-A4r-AHEAD: see {@link #scheduleProtocolParams}; {@code null} when nothing is scheduled. */
  private Scheduled scheduled;

  /**
   * L-A4r-AHEAD: the epoch the monitor has entered, and the frozen pulser's decided parameter array
   * for an epoch the tip has not. Null until {@link #followFrozenPulser}. An unwired validator
   * keeps the historical floor.
   */
  private volatile Supplier<OptionalLong> tipEpoch;

  private volatile LongFunction<Optional<byte[]>> decidedRaw;

  private record Scheduled(long epoch, ProtocolParams params, int major) {}

  /** A pulser answer for one epoch ahead of the tip. {@code params == null} is unavailable. */
  private static final class PulserQuery {
    static final PulserQuery NO = new PulserQuery(false, null, 0);
    static final PulserQuery UNAVAILABLE = new PulserQuery(true, null, 0);

    final boolean applies;
    final ProtocolParams params;
    final int major;

    private PulserQuery(boolean applies, ProtocolParams params, int major) {
      this.applies = applies;
      this.params = params;
      this.major = major;
    }

    static PulserQuery of(ProtocolParams params, int major) {
      return new PulserQuery(true, params, major);
    }
  }

  private final int networkId;
  private final boolean enforce;

  // HE-C6: enforce for PHASE-2. The block path otherwise trusts the chain's is_valid flag; with
  // this
  // on, BlockValidator recomputes script validity (phase2Divergences) and REJECTS a block whose
  // is_valid disagrees with bean's verdict — closing the #1 trust point. FLIPPED 2026-06-27: the
  // wiring (FullNodeMain) now sets this from the enforce posture by default — HE-C5 is discharged
  // (the from-genesis is_valid aggregate is byte-exact across all eras: per-PV cost models +
  // enacted PV; safeDirection=0/dangerous=0 over 5.7M redeemers). Still independently settable
  // (setPhase2Enforce / -Dcardano.bean.phase2.enforce); the field default stays false so a plain
  // BlockValidator (monitor) never rejects until the wiring opts it in. See EnforcementPosture.
  private boolean phase2Enforce = false;

  // ADR-04 owner gate. The global phase-1 posture remains the outer block-rejection gate.
  private boolean bootstrapWitnessEnforce = false;

  // E2: whether an enforcing validator runs the script-purpose plan as a phase-1 rule of a
  // followed block. The plan is where UTXOW's redeemer, datum and script completeness live
  // (hasExactSetOfRedeemers, missingRequiredDatums) and where the validity tag is compared with
  // the scripts' verdict; counted only, a block that spends a Plutus-locked output with no
  // redeemer is adopted. ON unless -Dcardano.bean.script-plan.enforce=false, the kill-switch the
  // mempool reads too: the owner's ruling of 2026-10-14 ("count first, then flip") after the plan
  // counted no disagreement over mainnet epochs 644 to 661. The default of the block path is
  // decided here and nowhere else; setScriptPlanEnforce is the explicit seam, forks inherit the
  // value, and the general posture stays the outer gate (see openLeg).
  private boolean scriptPlanEnforce = scriptPlanEnforceDefault();

  /**
   * {@link #scriptPlanEnforce}'s default: the shared kill-switch {@link
   * ScriptPurposePlan#killSwitchEnabled()} — true unless the property is set to {@code false} — so
   * the block validator and mempool admission/forge can never drift apart again (P1).
   */
  private static boolean scriptPlanEnforceDefault() {
    return ScriptPurposePlan.killSwitchEnabled();
  }

  // HE-B1 flip: when the recurring enactment is APPLYING (the served govActionDeposit tracks the
  // network), the ProposalDepositIncorrect carve-out below is removed and the check is enforced
  // like
  // every other phase-1 rule. Default false → the carve-out holds (monitor-only), because without
  // recurring enactment bean's govActionDeposit goes stale and would false-reject. Set in lock-step
  // with -Dcardano.bean.ratify.enact (FullNodeMain).
  private boolean ratifyEnact = false;

  // GOV: supplies the live governance state so the DisallowedVoters vote check can resolve each
  // voted action's type. Wired after construction (the GovernanceTracker is built later — see
  // FullNodeMain). Null until wired, in which case the vote check defers (never false-rejects).
  private Supplier<GovState> govStateSource;
  private boolean govStateRequired;

  /** Atomic targeted certificate state for enforced phase-1 certificate and proposal rules. */
  private CertStateSource validationCertStateSource;

  /**
   * NDC-4 committee: the committee the transaction rules judge against, composed into every
   * certificate-state snapshot this validator hands its ledger validator (the tracker's snapshots
   * and the epoch-boundary view carry none). Null: not wired, and the committee rules judge and
   * count nothing.
   */
  private java.util.function.Supplier<ConstitutionalCommitteeState> committeeSource;

  /**
   * NDC-B18: the committee at an exact ledger point, for the legs whose parent is not the live tip
   * (a captured MONITOR hand-off, an anchored fork). Empty answer: the point is not retained. Null:
   * not wired, and such a leg is then not judged against any committee (never the live one).
   */
  private java.util.function.Function<LedgerPoint, Optional<ConstitutionalCommitteeState>>
      committeeAtPoint;

  private boolean validationCertStateRequired;

  // Phase-2: the network's slot→POSIX SlotTime for the ScriptContext validity interval. Wired after
  // construction (FullNodeMain knows the network). Null until wired → phase-2 emits raw slots in
  // txInfoValidRange (the legacy behaviour; correct shape, wrong unit).
  private SlotTime slotTime;

  // Peer-adoption fast path: the shared mempool Phase-2 reuse cache (see setPhase2ReuseCache).
  // Null until wired → every transaction evaluates from scratch. Volatile: wired once at boot,
  // read on worker threads. Propagated to forks (forkFor) — never cleared here (the mempool owns
  // invalidation on epoch/parameter change).
  private volatile Phase2ReuseCache phase2Reuse;

  /** live reward-account state for the withdrawal drain rule; null => fails closed (#204). */
  private RewardAccountView rewardAccounts;

  /** Parent-point reward lookup used by {@link #captureParentFork}. Null keeps the live view. */
  private RewardHistory rewardHistory;

  /**
   * Parent-point certificate lookup used by {@link #captureParentFork}. Null keeps the live source.
   */
  private CertHistory certHistory;

  /**
   * Read once at MONITOR hand-off. The live {@link #drepDelegations} view stays the synchronous
   * path; this source exists so the worker can pin the delegation state that was current then.
   */
  private Supplier<VoteDelegationState> drepStateSource;

  /**
   * Supplies a UTxO map pinned to the parent handle. Null keeps {@link #liveView}, which is correct
   * only when that map does not move under the judge (unit tests).
   */
  private Supplier<Map<Transaction.Input, UtxoEntry>> parentUtxoPin;

  /**
   * Captured at the same moment as {@link #parentUtxoPin}. The supplier goes true once the settled
   * store has flushed past that pin. Null in unit tests that pin a plain map.
   */
  private Function<LedgerPoint, BooleanSupplier> parentPinClock;

  /**
   * As {@link #parentPinClock}, but for {@link #rewardHistory} (and, by the same shape, {@link
   * #certHistory}): the supplier goes true once the bounded undo journal has evicted the pinned
   * point, so {@link #pinnedRewards}'s lazy lookup would otherwise throw. K-KPARAM / WS33 stale-pin
   * review: without this, that throw was caught by the gate's generic {@code RuntimeException}
   * handler and reported as a genuine divergence, not a stale/unjudged pin.
   */
  private Function<LedgerPoint, BooleanSupplier> rewardHistoryClock;

  /**
   * L-PRET: the network's absolute-slot → epoch map, for the POOL pool-retirement bound. Wired
   * after construction (FullNodeMain knows the network's {@code EpochSchedule}); null until then,
   * in which case the bound is inert and nothing is rejected that was not rejected before.
   */
  private java.util.function.LongUnaryOperator epochOfSlot;

  /** The wired slot → epoch map, or null when none is (an unnamed network). */
  java.util.function.LongUnaryOperator epochOfSlot() {
    return epochOfSlot;
  }

  /** Wire the slot → epoch map the pool-retirement bound needs (see {@link #epochOfSlot}). */
  public void setEpochOfSlot(java.util.function.LongUnaryOperator epochOfSlot) {
    this.epochOfSlot = epochOfSlot;
  }

  /**
   * N20: on a {@link #forkFor} validator, the slot → epoch map of the validator it was forked from,
   * handed to the leg's {@link LedgerValidator} for the POOL pool-retirement bound and nothing
   * else. A fork has no {@link #epochOfSlot} of its own: it is already per epoch (see {@link
   * #rulesForSlot}), and setting that field would also switch its rule selection, its leg length
   * and its boundary views to the epoch map. Without this the bound was inert on every candidate
   * branch, so a branch judge passed a {@code pool_retirement} outside {@code (cepoch, cepoch +
   * eMax]} that the live validator refuses (cardano-ledger {@code a8202cd7f3}, {@code
   * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:307-324}). Null on a validator that
   * is not a fork, and on a fork of a validator with no map: the bound then stays inert, as on the
   * live path.
   */
  private java.util.function.LongUnaryOperator retirementEpochOfSlot;

  /**
   * ISVALID-GAPS item 1: the ledger treasury for the treasury-value rule, which this path only
   * monitors ({@link com.zw3rk.bean.ledger.conway.MonitoredRule#TREASURY_VALUE}). Null leaves the
   * rule inert. A {@link #forkFor} validator does not carry it: a competing branch can cross an
   * epoch boundary the live state has not, and then holds a different treasury.
   */
  private LedgerValidator.TreasuryView treasury;

  /** Wire the ledger treasury (see {@link #treasury}). */
  public void setTreasury(LedgerValidator.TreasuryView treasury) {
    this.treasury = treasury;
  }

  /**
   * WS47: the live VRF-key-hash ownership source for {@code VRFKeyHashAlreadyRegistered}, which
   * this path only monitors ({@link
   * com.zw3rk.bean.ledger.conway.MonitoredRule#POOL_VRF_DUPLICATE}). Null leaves it inert.
   */
  private LedgerValidator.PoolVrfKeyHashSource poolVrfKeyHashSource;

  /** Null leaves {@code BlsKeyAlreadyRegistered} inert. */
  private LedgerValidator.PoolBlsKeyHashSource poolBlsKeyHashSource;

  /** Wire the live VRF-ownership source (see {@link #poolVrfKeyHashSource}). */
  public void setPoolVrfKeyHashSource(LedgerValidator.PoolVrfKeyHashSource source) {
    this.poolVrfKeyHashSource = source;
  }

  /** Wire the live BLS-ownership source (see {@link #poolBlsKeyHashSource}). */
  public void setPoolBlsKeyHashSource(LedgerValidator.PoolBlsKeyHashSource source) {
    this.poolBlsKeyHashSource = source;
  }

  /**
   * ISVALID-GAPS item 2: the live DRep delegations for the withdrawals-delegated rule, which this
   * path only monitors ({@link com.zw3rk.bean.ledger.conway.MonitoredRule#WITHDRAWALS_DELEGATED}).
   * Null leaves the rule inert. A {@link #forkFor} validator does not carry it: the live
   * delegations are not a competing branch's.
   */
  private LedgerValidator.DRepDelegationView drepDelegations;

  /** Wire the live DRep delegations (see {@link #drepDelegations}). */
  public void setDRepDelegations(LedgerValidator.DRepDelegationView drepDelegations) {
    this.drepDelegations = drepDelegations;
  }

  /**
   * FS-J2: the ledger state that can show itself after an epoch transition it has not folded yet
   * (production: the {@code LedgerStateTracker}). Null leaves every leg judged against the wired
   * views as they are, whatever its epoch, as before FS-J2.
   *
   * <p>The state crosses an epoch boundary only while it folds the first block of the new epoch, so
   * a leg that starts in an epoch the state has not entered is judged before the reward payout, the
   * pool reaping and the deposit refunds its transactions already see on chain. With this source
   * wired, {@link #openLeg} asks it for the state after that transition and judges the leg against
   * it (see {@link #boundaryViews}).
   */
  private TickedLedgerView.Source tickedLedger;

  /** Wire the tickable ledger state (see {@link #tickedLedger}). */
  public void setTickedLedger(TickedLedgerView.Source tickedLedger) {
    this.tickedLedger = tickedLedger;
  }

  /**
   * FS-J2, on a validator pinned at MONITOR hand-off ({@link #captureParentFork}) only: the epoch
   * of the pinned parent, which is the epoch its pinned views hold. Empty on every other validator.
   */
  private OptionalLong pinnedEpoch = OptionalLong.empty();

  /**
   * FS-J2, beside {@link #pinnedEpoch}: the pools whose registration the boundary after that epoch
   * changes (retired, or a staged re-registration activated), read when the parent was pinned.
   */
  private Set<String> pinnedChangedPools = Set.of();

  /**
   * D12, on a pinned validator only: the point it was pinned at, and the source of the handles on
   * the real transitions folded since (the tracker). With both, a leg that starts in the epoch
   * after {@link #pinnedEpoch} is judged against the balances the real transition left instead of
   * abstaining on them (see {@link #boundaryViews}). Read from another thread than the fold's,
   * without a lock: {@link TickedLedgerView.Source#boundaryView}.
   */
  private LedgerPoint pinnedParent;

  private TickedLedgerView.Source boundaryViewSource;

  /** Counter name for {@link #boundaryViewJudged()}. */
  public static final String BOUNDARY_VIEW_JUDGED = "ledger_judge_boundary_view_judged";

  /** Shared with every validator pinned from this one, so the count survives the fork. */
  private AtomicLong boundaryViewJudged = new AtomicLong();

  /**
   * D12: withdrawal amounts judged against a handed boundary view where they would otherwise have
   * been left out and counted in {@link #boundaryAbstained()}.
   */
  public long boundaryViewJudged() {
    return boundaryViewJudged.get();
  }

  /** Prometheus text of {@link #boundaryViewJudged()} (HELP/TYPE even at zero). */
  String boundaryViewMetrics() {
    return "# HELP "
        + BOUNDARY_VIEW_JUDGED
        + " Withdrawal amounts of an epoch's first leg judged against the tracker's handed"
        + " boundary view instead of abstained (D12)\n# TYPE "
        + BOUNDARY_VIEW_JUDGED
        + " counter\n"
        + BOUNDARY_VIEW_JUDGED
        + ' '
        + boundaryViewJudged.get()
        + '\n';
  }

  /** Counter name for {@link #boundaryAbstained()}. */
  public static final String BOUNDARY_ABSTAINED = "ledger_judge_boundary_abstained";

  /** FS-J2: see {@link #boundaryAbstained()}. */
  private final AtomicLong boundaryAbstained = new AtomicLong();

  /** Property name of {@link #judgeGovernanceCreditedAccounts}. */
  static final String JUDGE_GOVERNANCE_CREDITED_PROPERTY =
      "cardano.bean.judge.governanceCreditedAccounts";

  /**
   * Q6 (default off, count first): judge a first-leg withdrawal from an account the boundary's
   * governance outcome can credit (the return account of a pending proposal, the target of a tabled
   * treasury withdrawal) when the view was run with that outcome (A14). Off keeps the abstention,
   * so the default behaviour is unchanged; flip only after the {@link #governanceCreditedJudged()}
   * count shows no disagreement on real data.
   */
  private volatile boolean judgeGovernanceCreditedAccounts =
      Boolean.getBoolean(JUDGE_GOVERNANCE_CREDITED_PROPERTY);

  private final AtomicLong governanceCreditedJudged = new AtomicLong();

  /**
   * Q6: arm or disarm {@link #judgeGovernanceCreditedAccounts} (tests; production uses the
   * property).
   */
  void setJudgeGovernanceCreditedAccounts(boolean on) {
    this.judgeGovernanceCreditedAccounts = on;
  }

  /**
   * Q6: accounts (pending return accounts and tabled proposals) whose withdrawal amount was judged
   * under the view's governance outcome instead of abstained on. Zero while the flag is off.
   */
  public long governanceCreditedJudged() {
    return governanceCreditedJudged.get();
  }

  /**
   * FS-J2: rule judgements this validator did NOT make, for the first leg of an epoch, because they
   * read state the epoch transition changes and that state was not available after the transition
   * (see {@link #boundaryViews} for each):
   *
   * <ul>
   *   <li>the amount of a withdrawal from an account the boundary's governance outcome can still
   *       credit (counted per account), and the declared treasury value while that outcome is open
   *       and the view after the transition could not be run with it (A14);
   *   <li>a transaction with votes: it is judged against the governance state from before the
   *       boundary, in which an action the boundary removed still reads as tabled, so a vote the
   *       chain refuses can be accepted (never the other way round);
   *   <li>the withdrawals-delegated rule when the boundary changes the protocol major;
   *   <li>a transaction that reads the committee state, in a candidate-branch block past the
   *       anchor's epoch boundary (NDC-B18, counted by {@link AnchoredBranchLedger}): the committee
   *       the boundary leaves is not known, so none is judged against;
   *   <li>where no view of the state after the transition exists at all (a validator pinned at
   *       MONITOR hand-off, or a transition that could not be run): every withdrawal amount, every
   *       declared treasury value, and the pool VRF key ownership rule.
   * </ul>
   *
   * Each is counted here and named in one log line per leg; none is a verdict. A leg that cannot be
   * judged at all is not counted here but in blocks ({@link BranchJudgement#unjudgeable}).
   */
  public long boundaryAbstained() {
    return boundaryAbstained.get();
  }

  // Accumulated across check() calls. Each block builds a fresh LedgerValidator, so the per-block
  // counters would otherwise die with it. Count mode only: enforcement flags are not touched.
  private long blocksChecked;
  private long transactionsChecked;
  private long phase1DivergenceTxs;
  private long scriptIntegrityJudged;
  private long scriptIntegrityDivergences;
  private final List<String> scriptIntegrityDetails = new ArrayList<>();
  private long scriptPlanJudged;
  private long scriptPlanDivergences;
  private final List<String> scriptPlanDetails = new ArrayList<>();
  private final Map<MonitoredRule, Long> monitoredJudged = new EnumMap<>(MonitoredRule.class);
  private final Map<MonitoredRule, Long> monitoredDivergences = new EnumMap<>(MonitoredRule.class);
  private final Map<MonitoredRule, List<String>> monitoredDetails =
      new EnumMap<>(MonitoredRule.class);

  // WS64: see absorbMonitored and lastRejectionCause.
  private volatile String lastMonitoredEnforcedCause;

  /**
   * WS64: the {@link MonitoredRule#name()} (or {@link LedgerValidator#SCRIPT_INTEGRITY_CAUSE}) of
   * the rule that caused the LAST {@link #check} call to reject, {@link #PHASE1_BASELINE_CAUSE}
   * when a non-opt-in phase-1 rule did, {@link #PHASE2_CAUSE} for a phase-2 rejection, or empty
   * when the last {@code check} did not reject. For wedge forensics (the follow loop's catch), read
   * immediately after the {@link ValidationException} this validator throws — see the class javadoc
   * on reentrancy.
   */
  private volatile String lastRejectionCause;

  /** The general kill-switch, named identically wherever this validator reports it. */
  public static final String GENERAL_KILL_SWITCH = "BEAN_ENFORCE_VALIDATION=0 or --monitor";

  /** WS64: the cause bucket for a baseline (non-{@link MonitoredRule}) phase-1 rejection. */
  public static final String PHASE1_BASELINE_CAUSE = "PHASE1_BASELINE";

  /** WS64: the cause bucket for a phase-2 (is_valid disagreement) rejection. */
  public static final String PHASE2_CAUSE = "PHASE2";

  /**
   * C5-PP B2: the cause bucket for a block {@link #check} holds because the divergences it found
   * were judged under parameters that may not be the chain's ({@link #protocolParamsUncertainty}).
   * Not a verdict: the block is not persisted and the follower fetches it again.
   */
  public static final String PARAMS_UNKNOWN_CAUSE = "PARAMS_UNKNOWN";

  /** The {@code -D} property name for {@link #phase2Enforce}, as named in {@link #check}. */
  public static final String PHASE2_ENFORCE_PROPERTY = "cardano.bean.phase2.enforce";

  /** WS64: see {@link #lastRejectionCause}. */
  public Optional<String> lastRejectionCause() {
    return Optional.ofNullable(lastRejectionCause);
  }

  /**
   * WS64: the {@code -D} kill-switch property that alone governs {@code cause}, or empty when only
   * the {@link #GENERAL_KILL_SWITCH} does (a baseline phase-1 rule, or phase-2 — the general switch
   * also gates phase-2 by default; see {@link EnforcementPosture#resolvePhase2Enforce}).
   */
  public static Optional<String> killSwitchPropertyFor(String cause) {
    if (cause == null
        || PHASE1_BASELINE_CAUSE.equals(cause)
        || PHASE2_CAUSE.equals(cause)
        || PARAMS_UNKNOWN_CAUSE.equals(cause)) {
      return Optional.empty();
    }
    if (LedgerValidator.SCRIPT_INTEGRITY_CAUSE.equals(cause)) {
      return Optional.of(LedgerValidator.SCRIPT_INTEGRITY_BLOCK_ENFORCE);
    }
    try {
      return Optional.of(MonitoredRule.valueOf(cause).property());
    } catch (IllegalArgumentException notARule) {
      return Optional.empty();
    }
  }

  /**
   * Samples kept per detail list for the life of this validator. A rule that diverges on every
   * block must not retain every message: the counters above stay exact, and each list keeps the
   * first samples only. One cap per monitored rule, and one each for script integrity and the
   * script plan.
   */
  static final int DIVERGENCE_DETAIL_CAP = 64;

  /**
   * WS11: {@code drepDelegs} for {@code unreg_drep}. Null leaves the clear unable to name anyone.
   */
  private LedgerValidator.DRepDelegatorIndex drepDelegatorIndex;

  /** Wire {@link #drepDelegatorIndex}. */
  public void setDRepDelegatorIndex(LedgerValidator.DRepDelegatorIndex drepDelegatorIndex) {
    this.drepDelegatorIndex = drepDelegatorIndex;
  }

  /** Monitor mode (log divergences, never block adoption). */
  public BlockValidator(
      Map<Transaction.Input, UtxoEntry> liveView, ProtocolParams pparams, int networkId) {
    this(liveView, pparams, networkId, false);
  }

  public BlockValidator(
      Map<Transaction.Input, UtxoEntry> liveView,
      ProtocolParams pparams,
      int networkId,
      boolean enforce) {
    this.liveView = liveView;
    this.pparams = pparams;
    if (pparams != null) {
      protocolParamsByEpoch.put(Long.MIN_VALUE, pparams);
    }
    this.networkId = networkId;
    this.enforce = enforce;
  }

  public boolean enforcing() {
    return enforce;
  }

  ProtocolParams protocolParams() {
    return pparams;
  }

  /**
   * The live {@code maxBlockBodySize} for the receive-side body-size ceiling (AR4-02), or 0 when no
   * pparams are wired (⇒ the ceiling is not enforced). Reads the volatile field so a recurring
   * enactment that changed it is reflected.
   */
  public long maxBlockBodySize() {
    ProtocolParams p = pparams;
    return p == null ? 0 : p.maxBlockBodySize();
  }

  /**
   * X26: the {@code maxBlockBodySize} the block at {@code slot} is judged under ({@link
   * #rulesForSlot}), or 0 when no parameters are wired. The header's body size is bounded by the
   * parameters of the state ticked to its slot (cardano-ledger {@code a8202cd7f3} {@code
   * eras/shelley/impl/src/Cardano/Ledger/Chain.hs:71-80}, the forecast of {@code
   * Conway/Rules/Tickf.hs:42-65}), so the first block of an epoch that changes the bound is
   * measured against the new one, not the live tip's. Without an epoch map this is {@link
   * #maxBlockBodySize()}.
   */
  long maxBlockBodySizeAt(long slot) {
    ProtocolParams p = rulesForSlot(slot).params();
    return p == null ? 0 : p.maxBlockBodySize();
  }

  /**
   * HDR27-1: the live {@code maxBlockHeaderSize} for the receive-side header-size envelope check
   * ({@code HeaderSizeTooLarge}), or 0 when no pparams are wired (⇒ the check fails open, as
   * before). Reads the volatile field so a recurring enactment that changed it is reflected.
   */
  public synchronized long maxBlockHeaderSize() {
    ProtocolParams p = pparams;
    return p == null ? 0 : p.maxBlockHeaderSize();
  }

  /**
   * HDR27-1: the {@code maxBlockHeaderSize} the header at {@code slot} is judged under ({@link
   * #rulesForSlot}), or 0 when no parameters are wired. The header's size is bounded by the
   * parameters of the state ticked to its slot (cardano-ledger {@code a8202cd7f3} {@code
   * eras/shelley/impl/src/Cardano/Ledger/Chain.hs:71-80}), so the first header of an epoch that
   * changes the bound is measured against the new one, not the live tip's. Without an epoch map
   * this is {@link #maxBlockHeaderSize()}.
   */
  public long maxBlockHeaderSizeAt(long slot) {
    ProtocolParams p = rulesForSlot(slot).params();
    return p == null ? maxBlockHeaderSize() : p.maxBlockHeaderSize();
  }

  /** D-BSIZE: whether a {@link MonitoredRule#BLOCK_BODY_SIZE} violation rejects the block. */
  private volatile boolean blockBodySizeEnforce =
      MonitoredRule.BLOCK_BODY_SIZE.enforcementConfigured();

  /** Enable or disable block-path enforcement of {@link MonitoredRule#BLOCK_BODY_SIZE}. */
  public void setBlockBodySizeEnforce(boolean enforce) {
    this.blockBodySizeEnforce = enforce;
  }

  /**
   * LF4 (rc-2026w41 step 7b): the Leios generation whose BBODY rules {@link #judgeBlockBodySize}
   * applies, or {@code null} to read the armed one ({@link LeiosPrototype#active()}) per block. Set
   * by tests only: {@link LeiosPrototype#W42} cannot be armed until every w41 rule is implemented.
   * J4 (Plutus V4 step L6): it is also the generation a Dijkstra transaction the Conway decoder
   * keeps as raw parts is decoded under, on the phase-2 pass ({@link #dijkstraPhase2}) and by the
   * hierarchy judge ({@link BlockHierarchyJudge}), see {@link #judgedGeneration}.
   */
  private volatile LeiosPrototype bbodyGeneration;

  /** Judge received blocks under {@code generation}'s rules ({@code null}: the armed one). */
  void setLeiosPrototype(LeiosPrototype generation) {
    this.bbodyGeneration = generation;
  }

  /** The generation received blocks are judged under: the one set, else the armed one. */
  LeiosPrototype judgedGeneration() {
    LeiosPrototype generation = bbodyGeneration;
    return generation != null ? generation : LeiosPrototype.active();
  }

  /**
   * D-BSIZE: judge one received block against upstream BBODY's {@code WrongBlockBodySizeBBODY}
   * ({@link FetchedBlockVerifier#verifyDeclaredBodySize}). Call it once per fetched block, after
   * {@link FetchedBlockVerifier#verify} accepted it, at the follow's fetch boundary.
   *
   * <p>COUNT-ONLY by default ({@link MonitoredRule#BLOCK_BODY_SIZE}): a violation is counted,
   * logged with both sizes, and the block proceeds as the chain says. Under {@code
   * -Dcardano.bean.blockBodySize.blockEnforce=true} it throws the {@link ProtocolException}
   * instead, which the fetch path treats like any other verification failure.
   *
   * <p>LF4: then, for a Dijkstra block under rc-2026w41 or later, the two BBODY rules that
   * generation adds ({@link #judgeW41BlockBody}).
   */
  public void judgeBlockBodySize(BlockView view, Point point) {
    String violation = null;
    try {
      FetchedBlockVerifier.verifyDeclaredBodySize(point, view);
    } catch (ProtocolException mismatch) {
      if (blockBodySizeEnforce) {
        // HC72: an enforcing refusal is still a divergence from the chain's verdict; record it as
        // the monitor arm and BLOCK_EX_UNITS do, so the lifetime counters keep the evidence trail.
        recordMonitored(MonitoredRule.BLOCK_BODY_SIZE, 1, 1, List.of(mismatch.getMessage()));
        throw mismatch;
      }
      violation = mismatch.getMessage();
    }
    recordMonitored(
        MonitoredRule.BLOCK_BODY_SIZE,
        1,
        violation == null ? 0 : 1,
        violation == null ? List.of() : List.of(violation));
    if (violation != null) {
      LOG.log(
          System.Logger.Level.WARNING,
          "⚠ "
              + MonitoredRule.BLOCK_BODY_SIZE
              + " divergence: "
              + violation
              + " (monitor-only; -D"
              + MonitoredRule.BLOCK_BODY_SIZE.property()
              + "=true enforces)");
    }
    judgeHeaderProtVerTooHigh(view, point);
    judgeW41BlockBody(view, point);
  }

  /**
   * CN28: the Conway BBODY rule {@code HeaderProtVerTooHigh} (cardano-ledger {@code a8202cd7f3
   * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Bbody.hs:296-318}): a header whose declared
   * protocol major exceeds the ledger's major plus one is refused. Upstream applies it on Mainnet,
   * and on any network once the ledger major is 12 or more ("disable ... for testnets until we are
   * in Dijkstra", cardano-ledger #5763); a testnet below that signals freely (Preview signals PV12
   * over enacted PV11, which the {@code +1} form accepts anyway). The ledger major is {@link
   * #rulesForSlot} for the block's slot, as {@link #judgeW41BlockBody} reads it. Dijkstra blocks
   * keep their own rule there; Babbage and earlier blocks have none.
   *
   * <p>An enforcing validator throws {@link ProtocolException}; a monitoring one logs the
   * violation and lets the block through, the posture of every phase-1 rule {@link #check} judges.
   */
  void judgeHeaderProtVerTooHigh(BlockView view, Point point) {
    if (view.isDijkstra()) {
      return;
    }
    long expectedCurrent = rulesForSlot(view.header().slot()).major();
    if (expectedCurrent < CONWAY_FIRST_MAJOR) {
      return;
    }
    boolean mainnet = networkId == MAINNET_NETWORK_ID;
    if (!mainnet && expectedCurrent < DIJKSTRA_FIRST_MAJOR) {
      return;
    }
    long supplied = view.header().protocolMajor();
    long expected = expectedCurrent + 1;
    if (supplied <= expected) {
      return;
    }
    String message =
        "Conway BBODY at "
            + point
            + ": header protocol major "
            + supplied
            + " > ledger protocol major "
            + expectedCurrent
            + " + 1 (HeaderProtVerTooHigh)";
    if (enforce) {
      throw new ProtocolException(message);
    }
    LOG.log(System.Logger.Level.WARNING, "⚠ " + message + " (monitor-only)");
  }

  private static final long CONWAY_FIRST_MAJOR = 9;
  private static final long DIJKSTRA_FIRST_MAJOR = 12;
  private static final int MAINNET_NETWORK_ID = 1;

  /**
   * LF4 (rc-2026w41 step 7b): the two BBODY rules cardano-ledger {@code 505fa722} adds for a
   * Dijkstra block. Neither exists at the w36 line ({@code d93c6546}), at the pin ({@code
   * a8202cd7f3}) or at the relays ({@code cardano-ledger-conway-1.22.1.0}), so this runs under
   * {@link LeiosPrototype#W42} or later only, and a W35/W36 block is judged exactly as before.
   *
   * <ul>
   *   <li>{@code HeaderProtVerTooLow} ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/
   *       Rules/Bbody.hs:366-378}): the header's {@code highest_supported_major_version} (field 10,
   *       its first number) must be at least the major of the protocol parameters in force, here
   *       the major of {@link #rulesForSlot} for the block's slot. Upstream runs it after the body
   *       size ({@code :362}) and the body hash ({@code :364}), as here.
   *   <li>{@code PerasCertValidationFailed} ({@code :396-400}): {@code validatePerasCert} returns
   *       {@code False} until Peras exists ({@code BlockBody/Internal.hs:241-246}), so a block
   *       whose {@code peras_certificate} is not {@code nil} fails.
   * </ul>
   *
   * <p>An enforcing validator throws {@link ProtocolException}, which the fetch path treats like
   * any other verification failure; a monitoring one logs the violation and lets the block through,
   * the posture of every phase-1 rule {@link #check} judges.
   */
  void judgeW41BlockBody(BlockView view, Point point) {
    if (!view.isDijkstra()) {
      return;
    }
    LeiosPrototype generation = bbodyGeneration;
    if (!(generation != null ? generation : LeiosPrototype.active()).atLeast(LeiosPrototype.W42)) {
      return;
    }
    List<String> violations = new ArrayList<>(2);
    long supplied = view.header().protocolMajor();
    long expected = rulesForSlot(view.header().slot()).major();
    if (supplied < expected) {
      HeaderProtVerTooLow failure = new HeaderProtVerTooLow(supplied, expected);
      violations.add(
          "header highest supported major "
              + supplied
              + " < ledger protocol major "
              + expected
              + " (HeaderProtVerTooLow "
              + HEX.formatHex(failure.toCbor())
              + ")");
    }
    String peras = perasCertificateViolation(view);
    if (peras != null) {
      violations.add(peras);
    }
    if (violations.isEmpty()) {
      return;
    }
    String message =
        "Dijkstra BBODY (rc-2026w41) at " + point + ": " + String.join("; ", violations);
    if (enforce) {
      throw new ProtocolException(message);
    }
    LOG.log(System.Logger.Level.WARNING, "⚠ " + message + " (monitor-only)");
  }

  /**
   * The {@code PerasCertValidationFailed} verdict for {@code view}, or {@code null} when its {@code
   * peras_certificate} slot is {@code nil}. The non-segregated body is read with the decoder the
   * consensus layer uses ({@link NonSegregatedBlockBody}), where any non-{@code nil} item is a
   * certificate; the legacy six-segment body keeps the slot in its sixth segment.
   */
  private static String perasCertificateViolation(BlockView view) {
    Optional<byte[]> certificate;
    try {
      List<byte[]> segments = view.bodySegments();
      if (view.isNonSegregatedDijkstra()) {
        certificate = NonSegregatedBlockBody.perasCertificate(segments.get(0));
      } else {
        certificate =
            segments.size() >= 6 ? DijkstraBlock.strictMaybe(segments.get(5)) : Optional.empty();
      }
    } catch (IllegalArgumentException undecodable) {
      return "block_body does not decode, so its peras_certificate cannot be judged: "
          + undecodable.getMessage();
    }
    return certificate.isEmpty()
        ? null
        : "block carries a peras_certificate, which rc-2026w41 refuses until Peras exists"
            + " (PerasCertValidationFailed)";
  }

  /**
   * {@code DijkstraBbodyPredFailure.HeaderProtVerTooLow} (cardano-ledger {@code 505fa722}, {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Bbody.hs:96}): a {@code Mismatch RelGTEQ
   * Word32} of the header's {@code highest_supported_major_version} (supplied) and the ledger's
   * current protocol major (expected).
   *
   * <p>Its wire form is BBODY tag 6 over the mismatch, {@code [6, [supplied, expected]]}: {@code
   * Sum HeaderProtVerTooLow 6 !> To mm} ({@code :128}) with {@code EncCBOR (Mismatch r a)} = {@code
   * Rec Mismatch !> To supplied !> To expected} ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/ BaseTypes.hs:861-866}); the decoder is {@code 6 ->
   * SumD HeaderProtVerTooLow <! From} ({@code Bbody.hs:143}) over {@code RecD Mismatch <! From <!
   * From} ({@code BaseTypes.hs:868-873}).
   *
   * @param supplied the header's highest supported major, a {@code Word32}
   * @param expected the ledger's current protocol major, a {@code Word32}
   */
  public record HeaderProtVerTooLow(long supplied, long expected) {

    /** The BBODY predicate-failure tag ({@code Bbody.hs:128}). */
    public static final int TAG = 6;

    private static final long WORD32_MAX = 0xFFFF_FFFFL;

    public HeaderProtVerTooLow {
      if (supplied < 0 || supplied > WORD32_MAX || expected < 0 || expected > WORD32_MAX) {
        throw new IllegalArgumentException(
            "HeaderProtVerTooLow carries two Word32 values, got " + supplied + ", " + expected);
      }
    }

    /** The upstream encoding, {@code [6, [supplied, expected]]}. */
    public byte[] toCbor() {
      return new CborWriter()
          .writeArrayHeader(2)
          .writeUInt(TAG)
          .writeArrayHeader(2)
          .writeUInt(supplied)
          .writeUInt(expected)
          .toByteArray();
    }

    /**
     * Read {@code [6, [supplied, expected]]}, refusing what upstream's decoder refuses: another
     * tag, another list length, a value outside {@code Word32}, or trailing bytes.
     */
    public static HeaderProtVerTooLow fromCbor(byte[] bytes) {
      CborReader r = new CborReader(MemorySegment.ofArray(bytes));
      if (r.readArrayHeader() != 2 || r.readUInt() != TAG || r.readArrayHeader() != 2) {
        throw new IllegalArgumentException("not a HeaderProtVerTooLow [6, [supplied, expected]]");
      }
      long supplied = r.readUInt();
      long expected = r.readUInt();
      if (r.hasRemaining()) {
        throw new IllegalArgumentException("trailing bytes after HeaderProtVerTooLow");
      }
      return new HeaderProtVerTooLow(supplied, expected);
    }
  }

  /** Whether a phase-2 divergence rejects (see {@link #setPhase2Enforce}). */
  public boolean phase2Enforce() {
    return phase2Enforce;
  }

  /**
   * Enable phase-2 enforce (HE-C6): recompute every Plutus tx's validity and REJECT a block whose
   * {@code is_valid} disagrees with bean's verdict, instead of trusting the flag. Separate from
   * {@link #enforcing}; the FullNodeMain wiring sets it from the enforce posture by default (HE-C6
   * flipped 2026-06-27, HE-C5 discharged). Also set directly by tests.
   */
  public void setPhase2Enforce(boolean phase2Enforce) {
    this.phase2Enforce = phase2Enforce;
  }

  /** Whether an enforcing validator rejects on the script-purpose plan (see the field). */
  public boolean scriptPlanEnforce() {
    return scriptPlanEnforce;
  }

  /**
   * Turn the script-purpose plan of an enforcing validator on. {@code false} raises nothing: each
   * leg's {@link LedgerValidator} then keeps its own default, {@link
   * ScriptPurposePlan#enforcementConfigured()}.
   */
  public void setScriptPlanEnforce(boolean scriptPlanEnforce) {
    this.scriptPlanEnforce = scriptPlanEnforce;
  }

  /** Enable authoritative Byron/bootstrap witness checks inside this block validator. */
  public void setBootstrapWitnessEnforce(boolean enforce) {
    this.bootstrapWitnessEnforce = enforce;
  }

  /**
   * BEAN-AR-20260818-41 — a source of the ENACTED protocol major, or {@code null} to keep the
   * compiled-in default. Read per block, because a hard fork enacts at an epoch boundary.
   */
  private java.util.function.Supplier<Integer> enactedProtocolMajor;

  /**
   * The birth era's protocol-major low (9 Conway, 12 Dijkstra), 0 when the boot has no birth era:
   * the floor for the era-indexed rules (upstream decodes and enforces those by era, not by the
   * enacted ledger major). Boot-time only, set once by the genesis follower's attach.
   */
  private volatile int eraFloorMajor = 0;

  /** Wire the era floor (see {@link #eraFloorMajor}). */
  public void setEraFloorMajor(int floor) {
    this.eraFloorMajor = Math.max(0, floor);
  }

  /** The era floor this validator judges with (see {@link #eraFloorMajor}). */
  int eraFloorMajor() {
    return eraFloorMajor;
  }

  /** Wire the enacted protocol major (see {@link #enactedProtocolMajor}). */
  public void setEnactedProtocolMajor(java.util.function.Supplier<Integer> source) {
    this.enactedProtocolMajor = source;
    // L-A4r: the major in force when the source is wired (boot) is the base of the per-epoch
    // history, so a later recorded hard fork does not rewrite the epochs before it.
    Integer atWiring = source == null ? null : source.get();
    synchronized (this) {
      if (atWiring != null) {
        enactedMajorByEpoch.put(Long.MIN_VALUE, atWiring);
      } else {
        enactedMajorByEpoch.remove(Long.MIN_VALUE);
      }
    }
  }

  /**
   * The enacted protocol major if one is wired and readable, else {@link
   * Phase2Validator#DEFAULT_PROTOCOL_MAJOR} — so an unwired path stays byte-identical to before.
   */
  int enactedProtocolMajorOrDefault() {
    if (enactedProtocolMajor == null) {
      return Phase2Validator.DEFAULT_PROTOCOL_MAJOR;
    }
    Integer enacted = enactedProtocolMajor.get();
    return enacted == null ? Phase2Validator.DEFAULT_PROTOCOL_MAJOR : enacted;
  }

  public void setRatifyEnact(boolean ratifyEnact) {
    this.ratifyEnact = ratifyEnact;
  }

  /**
   * Replace the protocol parameters used for validation — called when governance enacts a {@code
   * ParameterChange} (wired into the {@code GovernanceEnactor}'s enact consumer, alongside the
   * N2C-served pparams). Without this, a follower bootstrapped from an earlier snapshot would keep
   * enforcing stale pparams (e.g. a {@code govActionDeposit} the network has since changed),
   * false-rejecting valid on-chain txs — a self-inflicted divergence (the per-block {@link
   * LedgerValidator} reads this field, so the next block validates against the enacted values).
   */
  public void refreshProtocolParams(ProtocolParams updated) {
    this.pparams = updated;
  }

  /** Record parameters enacted on entry to {@code effectiveEpoch}. */
  public synchronized void refreshProtocolParams(long effectiveEpoch, ProtocolParams updated) {
    this.pparams = updated;
    if (scheduled != null && effectiveEpoch >= scheduled.epoch()) {
      scheduled = null; // L-A4r-AHEAD: the live tip's own enactment wins
    }
    protocolParamsByEpoch.put(effectiveEpoch, updated);
    while (protocolParamsByEpoch.size() > MAX_PPARAM_HISTORY) {
      protocolParamsByEpoch.pollFirstEntry();
    }
  }

  /**
   * Forget the parameters (and enacted majors) recorded for epochs after {@code epoch}: a rollback
   * across their boundaries undid them. The caller re-hands the parameters in force at {@code
   * epoch}.
   */
  public synchronized void discardProtocolParamsAfter(long epoch) {
    protocolParamsByEpoch.tailMap(epoch, false).clear();
    enactedMajorByEpoch.tailMap(epoch, false).clear();
    if (paramsUncertainFrom.higherKey(epoch) != null) {
      paramsUncertainFrom.tailMap(epoch, false).clear(); // C5-PP: the re-crossing decides again
      writeUncertaintyStore();
    }
  }

  /**
   * C5-PP: epochs from which the parameters this validator holds may not be the chain's, with the
   * reason, keyed by the first such epoch (a floor lookup answers every later epoch). Upstream
   * always knows them: they are the ledger state's {@code curPParams}, which EPOCH replaces at each
   * boundary (cardano-ledger {@code a8202cd7f3} {@code Conway/Rules/Epoch.hs:327}). Bean learns
   * them from its RATIFY monitor, so a boundary the monitor could not tally, an enactment this
   * validator does not apply ({@code -Dcardano.bean.ratify.enact=false}), or a from-genesis boot
   * with no parameter follower leaves them unknown from that epoch on. A divergence judged under
   * them is then not a verdict ({@link #judgeLeg}): the gate holds the branch (C5's {@code
   * HELD_UNJUDGED}) instead of refusing it as invalid. A rollback below the epoch forgets the mark
   * ({@link #discardProtocolParamsAfter}, {@link #forgetProtocolParamsUncertaintyAfter}). Guarded
   * by this validator's monitor.
   */
  private final NavigableMap<Long, String> paramsUncertainFrom = new TreeMap<>();

  /** C5-PP: a {@link #forkForEpoch} fork's uncertainty, fixed when it was forked; null if none. */
  private String forkParamsUncertainty;

  /** C5-PP: legs whose refusable divergences were left unjudged for unknown parameters. */
  private final java.util.concurrent.atomic.LongAdder paramsUncertainUnjudged =
      new java.util.concurrent.atomic.LongAdder();

  /**
   * C5-PP: the parameters held for {@code epoch} and every later epoch may not be the chain's
   * ({@link #paramsUncertainFrom}). An earlier mark already covers it and is kept.
   */
  public synchronized void markProtocolParamsUncertain(long epoch, String why) {
    Map.Entry<Long, String> covering = paramsUncertainFrom.floorEntry(epoch);
    if (covering != null) {
      return;
    }
    paramsUncertainFrom.tailMap(epoch, true).clear();
    paramsUncertainFrom.put(epoch, why);
    writeUncertaintyStore();
    LOG.log(
        System.Logger.Level.WARNING,
        "⚠ PPARAMS-UNKNOWN from epoch "
            + epoch
            + ": "
            + why
            + ". A phase-1 divergence judged under the held parameters is NOT a verdict there:"
            + " the multi-peer gate holds such a branch (unjudged) instead of refusing it (C5-PP)");
  }

  /**
   * C5-PP: a rollback lowered the entered epoch to {@code epoch}, or this boot's fold re-derives
   * every boundary after it; later marks are undone. Returns whether one was.
   */
  public synchronized boolean forgetProtocolParamsUncertaintyAfter(long epoch) {
    if (paramsUncertainFrom.higherKey(epoch) != null) {
      paramsUncertainFrom.tailMap(epoch, false).clear();
      writeUncertaintyStore();
      return true;
    }
    return false;
  }

  /**
   * C5-PP B2: where the marks of {@link #paramsUncertainFrom} outlive the process, or {@code null}.
   * A restart cannot reconstruct every one of them: a TRUST resume installs the freeze's array,
   * which for a boundary whose tally threw is the array from before it, and nothing re-marks it.
   */
  private java.nio.file.Path uncertaintyStore;

  /** C5-PP N4: the first line of the marks file, naming the db the marks belong to. */
  static final String UNCERTAINTY_STORE_HEADER = "#db ";

  /** C5-PP N4: the db identity the marks file is bound to; null when unbound (tests). */
  private String uncertaintyStoreIdentity;

  /** As {@link #persistProtocolParamsUncertainty(java.nio.file.Path, String)}, unbound. */
  public void persistProtocolParamsUncertainty(java.nio.file.Path store) {
    persistProtocolParamsUncertainty(store, null);
  }

  /**
   * C5-PP B2/N4: keep the marks in {@code store} and load the ones a previous run of THIS db left
   * there. The file is a header {@code #db <identity>} and one {@code <epoch>\t<reason>} line per
   * mark. {@code identity} names the db (network magic, genesis hash, the boot's anchor): a file
   * written for another identity (a re-bootstrap into the same directory, a copied db) is moved
   * aside to {@code <store>.stale} and ignored. A line that does not parse is skipped and reported
   * ("partly loaded"). A mark is dropped by a rollback below its epoch, or because this boot's fold
   * re-derives its boundary ({@link #forgetProtocolParamsUncertaintyAfter}, StorageStage). Deleting
   * the file does not un-hold a block: the same parameters then refuse it (USAGE.md).
   */
  public synchronized void persistProtocolParamsUncertainty(
      java.nio.file.Path store, String identity) {
    this.uncertaintyStore = store;
    this.uncertaintyStoreIdentity = identity;
    if (store == null || !java.nio.file.Files.exists(store)) {
      return;
    }
    List<String> lines;
    try {
      lines = java.nio.file.Files.readAllLines(store);
    } catch (java.io.IOException | RuntimeException unreadable) {
      LOG.log(
          System.Logger.Level.WARNING,
          "PPARAMS-UNKNOWN store " + store + " is unreadable and ignored: " + unreadable);
      return;
    }
    String header = lines.isEmpty() ? "" : lines.get(0).strip();
    boolean headed = header.startsWith(UNCERTAINTY_STORE_HEADER);
    String found = headed ? header.substring(UNCERTAINTY_STORE_HEADER.length()) : null;
    if (identity != null && !identity.equals(found)) {
      java.nio.file.Path aside = store.resolveSibling(store.getFileName() + ".stale");
      try {
        java.nio.file.Files.move(store, aside, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
      } catch (java.io.IOException | RuntimeException moveFailed) {
        // ignored either way; rewritten at the next change
      }
      LOG.log(
          System.Logger.Level.WARNING,
          "PPARAMS-UNKNOWN store "
              + store
              + " belongs to another db ("
              + (found == null ? "no identity" : found)
              + ", this one is "
              + identity
              + "): ignored, moved to "
              + aside.getFileName());
      return;
    }
    int skipped = 0;
    for (String line : headed ? lines.subList(1, lines.size()) : lines) {
      int tab = line.indexOf('\t');
      long epoch;
      try {
        if (tab <= 0) {
          throw new NumberFormatException("no tab");
        }
        epoch = Long.parseLong(line.substring(0, tab).trim());
      } catch (NumberFormatException bad) {
        if (!line.isBlank()) {
          skipped++;
        }
        continue;
      }
      String why = line.substring(tab + 1) + " (restored from " + store.getFileName() + ")";
      if (paramsUncertainFrom.floorEntry(epoch) == null) {
        paramsUncertainFrom.tailMap(epoch, true).clear();
        paramsUncertainFrom.put(epoch, why);
      }
    }
    if (!paramsUncertainFrom.isEmpty() || skipped > 0) {
      LOG.log(
          System.Logger.Level.WARNING,
          "⚠ PPARAMS-UNKNOWN restored from "
              + store
              + (skipped > 0 ? " (partly loaded: " + skipped + " unreadable line(s) skipped)" : "")
              + (paramsUncertainFrom.isEmpty()
                  ? ": no mark"
                  : ": from epoch "
                      + paramsUncertainFrom.firstKey()
                      + ", "
                      + paramsUncertainFrom.firstEntry().getValue())
              + " (C5-PP; a divergence there is held, not refused)");
    }
  }

  /** Rewrite {@link #uncertaintyStore}. Caller holds this monitor. */
  private void writeUncertaintyStore() {
    java.nio.file.Path store = uncertaintyStore;
    if (store == null) {
      return;
    }
    StringBuilder out = new StringBuilder();
    if (uncertaintyStoreIdentity != null) {
      out.append(UNCERTAINTY_STORE_HEADER).append(uncertaintyStoreIdentity).append('\n');
    }
    for (Map.Entry<Long, String> e : paramsUncertainFrom.entrySet()) {
      out.append(e.getKey())
          .append('\t')
          .append(e.getValue().replace('\t', ' ').replace('\n', ' '))
          .append('\n');
    }
    try {
      java.nio.file.Path tmp = store.resolveSibling(store.getFileName() + ".tmp");
      java.nio.file.Files.writeString(tmp, out);
      java.nio.file.Files.move(
          tmp,
          store,
          java.nio.file.StandardCopyOption.REPLACE_EXISTING,
          java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    } catch (java.io.IOException | RuntimeException failed) {
      LOG.log(
          System.Logger.Level.WARNING,
          "PPARAMS-UNKNOWN store " + store + " not written (the marks hold in memory): " + failed);
    }
  }

  /** Metric name prefix for the C5-PP uncertainty section. */
  static final String PPARAMS_UNKNOWN_METRIC = "bean_pparams_unknown";

  /**
   * C5-PP B2: the {@code /metrics} section: whether the parameters are unknown from some epoch on
   * (and from which, {@code -1} when known), and how many refusals were held for it.
   */
  String protocolParamsUncertaintyMetrics() {
    long from;
    int marks;
    synchronized (this) {
      from = paramsUncertainFrom.isEmpty() ? -1L : paramsUncertainFrom.firstKey();
      marks = paramsUncertainFrom.size();
    }
    return "# HELP "
        + PPARAMS_UNKNOWN_METRIC
        + "_from_epoch First epoch whose protocol parameters may not be the chain's, -1 when"
        + " known (C5-PP)\n# TYPE "
        + PPARAMS_UNKNOWN_METRIC
        + "_from_epoch gauge\n"
        + PPARAMS_UNKNOWN_METRIC
        + "_from_epoch "
        + from
        + "\n# HELP "
        + PPARAMS_UNKNOWN_METRIC
        + "_marks PPARAMS-UNKNOWN marks held\n# TYPE "
        + PPARAMS_UNKNOWN_METRIC
        + "_marks gauge\n"
        + PPARAMS_UNKNOWN_METRIC
        + "_marks "
        + marks
        + "\n# HELP "
        + PPARAMS_UNKNOWN_METRIC
        + "_held_total Refusals held (not a verdict) because the parameters may not be the"
        + " chain's\n# TYPE "
        + PPARAMS_UNKNOWN_METRIC
        + "_held_total counter\n"
        + PPARAMS_UNKNOWN_METRIC
        + "_held_total "
        + paramsUncertainUnjudged.sum()
        + "\n";
  }

  /** C5-PP: legs whose divergences were left unjudged because the parameters were unknown. */
  public long protocolParamsUncertainUnjudged() {
    return paramsUncertainUnjudged.sum();
  }

  /**
   * C5-PP: why the parameters this validator judges {@code epoch} under may not be the chain's, or
   * {@code null} when they are known. Besides a mark ({@link #markProtocolParamsUncertain}): no
   * parameters are decided for an epoch the tip has not entered (the frozen pulser has no answer,
   * so {@link #rulesForEpoch} falls back to the live ones), or, with the parameters left on the
   * floor ({@code -Dcardano.bean.ratify.enact=false}, {@link #followFrozenPulserMajor}), the
   * monitor decided different ones for it.
   */
  String protocolParamsUncertainty(long epoch) {
    if (forkParamsUncertainty != null) {
      return forkParamsUncertainty;
    }
    synchronized (this) {
      Map.Entry<Long, String> marked = paramsUncertainFrom.floorEntry(epoch);
      if (marked != null) {
        return marked.getValue();
      }
    }
    if (pparams == null) {
      return null; // nothing parameter-dependent is enforced without parameters
    }
    String suspect = suspectedAhead(epoch);
    if (suspect != null) {
      return suspect;
    }
    Optional<ProtocolParams> held = protocolParamsForEpoch(epoch);
    if (held.isEmpty()) {
      return "no protocol parameters are decided for epoch "
          + epoch
          + " (the RATIFY monitor's frozen pulser has no answer for it), so the last known ones"
          + " stand in";
    }
    ProtocolParams decided = decidedParamsBesideTheFloor(epoch);
    if (decided != null && !decided.equals(held.orElseThrow())) {
      return "the RATIFY monitor decided protocol parameters for epoch "
          + epoch
          + " that this validator does not apply (-D"
          + Enact.RATIFY_ENACT_PROPERTY
          + "=false)";
    }
    return null;
  }

  /**
   * C5-PP: the parameters {@link #followFrozenPulserMajor}'s monitor decided for an epoch ahead of
   * its tip, decoded, or {@code null} when that wiring is absent, the epoch is not ahead, the
   * snapshot's schedule covers it, or the answer is unavailable (the same filter as {@link
   * #decidedMajor}).
   */
  private ProtocolParams decidedParamsBesideTheFloor(long epoch) {
    Supplier<OptionalLong> tipSource = this.majorTipEpoch;
    LongFunction<Optional<byte[]>> source = this.decidedMajorArray;
    if (!paramsFloorBesideMonitor || tipSource == null || source == null) {
      return null;
    }
    try {
      OptionalLong tip = tipSource.get();
      if (tip.isEmpty() || epoch <= tip.getAsLong()) {
        return null;
      }
      synchronized (this) {
        if (scheduledExact(epoch) != null) {
          return null;
        }
      }
      Optional<byte[]> raw = source.apply(epoch);
      return raw == null || raw.isEmpty()
          ? null
          : SnapshotLoader.protocolParamsFromArray(raw.orElseThrow());
    } catch (RuntimeException unavailable) {
      return null;
    }
  }

  /**
   * C5-PP: the leg starting at {@code firstSlot} is judged under parameters that may not be the
   * chain's, or {@code null}. A MONITOR hand-off ({@link #capturedRules}) never refuses and keeps
   * its divergences as they are.
   */
  private String legParamsUncertainty(long firstSlot) {
    if (forkParamsUncertainty != null) {
      return forkParamsUncertainty;
    }
    java.util.function.LongUnaryOperator epochs = epochOfSlot;
    if (capturedRules != null || epochs == null) {
      return null;
    }
    return protocolParamsUncertainty(epochs.applyAsLong(firstSlot));
  }

  /**
   * As {@link #refreshProtocolParams(long, ProtocolParams)}, also recording the protocol major the
   * enacted parameters carry (L-A4r). A hard fork enacts at an epoch boundary like any other
   * parameter change, so a candidate branch that forks from before a boundary the live tip has
   * crossed must judge its earlier blocks under the earlier major. {@code null} (unreadable)
   * records nothing, and those epochs keep the live major.
   */
  public synchronized void refreshProtocolParams(
      long effectiveEpoch, ProtocolParams updated, Integer enactedMajor) {
    refreshProtocolParams(effectiveEpoch, updated);
    if (enactedMajor != null) {
      enactedMajorByEpoch.put(effectiveEpoch, enactedMajor);
      while (enactedMajorByEpoch.size() > MAX_PPARAM_HISTORY) {
        enactedMajorByEpoch.pollFirstEntry();
      }
    }
  }

  /**
   * WS76 F2: record a protocol major the RATIFY monitor enacted on entry to {@code effectiveEpoch},
   * without the parameters beside it (they stay deferred without {@code
   * -Dcardano.bean.ratify.enact}). A rollback across that boundary re-delivers the previous major
   * under the same key.
   */
  public synchronized void refreshProtocolMajor(long effectiveEpoch, int enactedMajor) {
    enactedMajorByEpoch.put(effectiveEpoch, enactedMajor);
    while (enactedMajorByEpoch.size() > MAX_PPARAM_HISTORY) {
      enactedMajorByEpoch.pollFirstEntry();
    }
  }

  /**
   * WS76 F2: the RATIFY monitor's notion of the tip epoch and its decided array per epoch, read for
   * the protocol major ONLY (see {@link #followFrozenPulserMajor}). Null when not wired, and never
   * wired together with {@link #followFrozenPulser}, which already carries the major.
   */
  private volatile Supplier<OptionalLong> majorTipEpoch;

  private volatile LongFunction<Optional<byte[]>> decidedMajorArray;

  /**
   * WS76 F2 (owner decision 2026-10-01): without {@code -Dcardano.bean.ratify.enact} a block in an
   * epoch the tip has not entered is judged under the protocol major {@code monitor} decided for
   * that epoch, as upstream ticks across the boundary first; its parameters stay where {@link
   * #protocolParamsForEpoch} puts them (the floor). Null clears the wiring.
   */
  public void followFrozenPulserMajor(RatifyMonitor monitor) {
    if (monitor == null) {
      this.majorTipEpoch = null;
      this.decidedMajorArray = null;
      return;
    }
    this.majorTipEpoch = monitor::observedTipEpoch;
    this.decidedMajorArray = monitor::decidedPParamsForEpoch;
  }

  /**
   * The major {@link #followFrozenPulserMajor}'s monitor decided for {@code epoch}, or {@code null}
   * when it is not wired, {@code epoch} is not ahead of its tip, the snapshot's own schedule covers
   * {@code epoch} (upstream's answer for that boundary), or the decision is unavailable. A recorded
   * entry for an epoch ahead of the tip can only be a rollback's restore of the previous major, so
   * the decision wins over it. Does not hold this validator's monitor across the monitor call.
   */
  private Integer decidedMajor(long epoch) {
    Supplier<OptionalLong> tipSource = this.majorTipEpoch;
    LongFunction<Optional<byte[]>> source = this.decidedMajorArray;
    if (tipSource == null || source == null) {
      return null;
    }
    try {
      OptionalLong tip = tipSource.get();
      if (tip.isEmpty() || epoch <= tip.getAsLong()) {
        return null;
      }
      synchronized (this) {
        if (scheduledExact(epoch) != null) {
          return null;
        }
      }
      Optional<byte[]> raw = source.apply(epoch);
      if (raw == null || raw.isEmpty()) {
        return null;
      }
      return Math.toIntExact(Enact.protocolVersionOf(raw.orElseThrow()).major());
    } catch (RuntimeException unavailable) {
      return null;
    }
  }

  /**
   * The protocol major in force for {@code epoch} (L-A4r). With no enactment recorded after {@code
   * epoch}, that is the live major; otherwise it is the major recorded at or before {@code epoch},
   * with the major in force when the source was wired as the base. A candidate epoch beyond the
   * live tip's gets the scheduled major when that exact epoch was scheduled ({@link
   * #scheduleProtocolParams}), else the frozen pulser's major ({@link #followFrozenPulser}). The
   * live source is read outside this object's monitor, as {@link #setEnactedProtocolMajor} does.
   *
   * <p>X26: beside a wired live major, an enactment recorded on entry to exactly {@code epoch}
   * answers for it even when it is the newest. Every writer records the major before it moves the
   * live one, so the two differ only when a rollback put the live major back to before that
   * boundary (the one-shot's restore writes the live values alone, {@code
   * GovernanceBoot.oneShotEnactSink}): the boundary is then ahead of the tip again, and its first
   * block is judged under the major it enacts, as upstream ticks across it first.
   */
  int enactedProtocolMajorForEpoch(long epoch) {
    Integer decided = decidedMajor(epoch); // WS76 F2: null unless wired without the full pulser
    if (decided != null) {
      return decided;
    }
    PulserQuery pulser = queryPulser(epoch);
    Integer historical;
    synchronized (this) {
      historical = majorLocked(epoch, pulser);
    }
    return historical != null ? historical : enactedProtocolMajorOrDefault();
  }

  /**
   * WS74: the protocol parameters and the protocol major a block is judged under.
   *
   * @param params the parameters in force (may be {@code null}, as {@link #pparams} may)
   * @param major the enacted protocol major in force
   */
  record Rules(ProtocolParams params, int major) {}

  /**
   * WS74: the rules pinned at MONITOR hand-off ({@link #captureParentFork}) for the parent's epoch
   * and the next one, keyed by epoch. {@code null} on every other validator.
   */
  private Map<Long, Rules> capturedRules;

  /** The live rules: the current parameters and the live (or default) enacted major. */
  private Rules liveRules() {
    return new Rules(pparams, enactedProtocolMajorOrDefault());
  }

  /**
   * WS74: the parameters and major in force for {@code epoch} — the L-A4r resolution {@link
   * #forkForEpoch} already uses: recorded history, the snapshot's schedule, and the frozen pulser
   * for an epoch the tip has not entered. When no parameters are known for the epoch (the pulser
   * has no result for it) the live rules apply, exactly as before this resolution existed: the live
   * path never refuses a block for lack of a forecast.
   */
  Rules rulesForEpoch(long epoch) {
    // AD2: resolve the parameters and the major from ONE pulser answer under ONE hold of the
    // monitor, so a writer recording an enactment cannot land between the two reads (every writer
    // updates both maps under this monitor). The external sources (decidedMajor, queryPulser) stay
    // outside the monitor, as before.
    Integer decided = decidedMajor(epoch);
    PulserQuery pulser = queryPulser(epoch);
    Optional<ProtocolParams> params;
    Integer historical = null;
    synchronized (this) {
      params = paramsLocked(epoch, pulser);
      if (params.isPresent() && decided == null) {
        historical = majorLocked(epoch, pulser);
      }
    }
    if (params.isEmpty()) {
      return liveRules();
    }
    int major =
        decided != null
            ? decided
            : historical != null ? historical : enactedProtocolMajorOrDefault();
    return new Rules(params.orElseThrow(), major);
  }

  /**
   * WS74: the rules a block at {@code slot} is judged under. Upstream ticks the ledger to the
   * block's slot before BBODY, so the first block of an epoch is judged under the parameters and
   * protocol major that epoch's boundary put in force (cardano-ledger {@code a8202cd7f3}, {@code
   * Shelley/Rules/Tick.hs}: NEWEPOCH before the body). The live tip only learns them when that
   * block is applied ({@code GovernanceEnactor} and {@code RatifyMonitor} enact on {@code
   * applyBlock}), so reading the live values here judged every crossing block under the previous
   * epoch's major. Without an epoch map (an unnamed network, or a {@link #forkForEpoch} validator,
   * which is already per epoch) the live rules apply.
   */
  Rules rulesForSlot(long slot) {
    java.util.function.LongUnaryOperator epochs = epochOfSlot;
    if (epochs == null) {
      return liveRules();
    }
    long epoch = epochs.applyAsLong(slot);
    Map<Long, Rules> captured = capturedRules;
    if (captured != null) {
      Rules pinned = captured.get(epoch);
      return pinned != null ? pinned : liveRules();
    }
    return rulesForEpoch(epoch);
  }

  /**
   * An isolated validator for a candidate block in {@code epoch}: the parameters and the protocol
   * major in force for that epoch, over the caller's candidate state. Empty when no parameters are
   * retained for the epoch, including when the epoch is ahead of the tip and the frozen pulser has
   * no result for it (L-A4r-AHEAD). That empty answer is {@code STATE_UNAVAILABLE} on the branch
   * path, never the latest known parameters.
   */
  Optional<BlockValidator> forkForEpoch(
      long epoch,
      Map<Transaction.Input, UtxoEntry> utxo,
      RewardAccountView accounts,
      GovState govState,
      CertState certState) {
    Optional<ProtocolParams> params = protocolParamsForEpoch(epoch);
    if (params.isEmpty()) {
      return Optional.empty();
    }
    BlockValidator fork = forkFor(utxo, accounts, govState, certState, params.orElseThrow());
    int major = enactedProtocolMajorForEpoch(epoch);
    fork.enactedProtocolMajor = () -> major;
    // C5-PP: the fork judges this epoch only, so whether its parameters are known is fixed now.
    fork.forkParamsUncertainty = protocolParamsUncertainty(epoch);
    // Q10: the candidate's governance state is the caller's, anchored up to k blocks back, and no
    // epoch transition is run on it; the base is the live tip's. An epoch boundary can lie between
    // the two on either side, so the base is marked: the tests that hold across one are kept.
    LedgerValidator.HardForkBase liveBase = fork.hardForkBaseNow();
    LedgerValidator.HardForkBase candidateBase =
        liveBase == null ? null : liveBase.beforeBoundary();
    fork.hardForkBaseSource = candidateBase == null ? null : () -> candidateBase;
    // NDC-3/NDC-4: the enacted roots and guardrails of the live tip are not those of a candidate
    // anchored up to k blocks back, with a boundary possibly between: the fork judges without them.
    fork.enactedGovViewSource = null;
    // NDC-B18: the candidate's committee is the caller's, as of its anchor, and rides in its
    // certificate state; the live committee is not the committee of a branch below the tip.
    fork.committeeSource = null;
    return Optional.of(fork);
  }

  /**
   * L-A4r-AHEAD: the parameters and protocol major the snapshot already decided for one epoch the
   * live tip has not entered ({@code bootstrapEpoch + 1}). Upstream fixes that enactment one epoch
   * early. This records history only; the live parameters and the live major are not changed. A
   * later enactment recorded at or after {@code epoch} replaces it, and a schedule behind the
   * recorded history is ignored. The schedule is that one epoch, not every later one: those come
   * from {@link #followFrozenPulser}.
   */
  public synchronized void scheduleProtocolParams(long epoch, ProtocolParams params, int major) {
    if (params == null || protocolParamsByEpoch.ceilingKey(epoch) != null) {
      return;
    }
    scheduled = new Scheduled(epoch, params, major);
  }

  /**
   * L-A4r-AHEAD: an epoch the live tip has not entered is judged under {@code monitor}'s frozen
   * pulser ({@link RatifyMonitor#decidedPParamsForEpoch}), for every boundary, not only the
   * snapshot's. The value is what EPOCH installs: {@code nextEpochPParams} after {@code
   * solidifyNextEpochPParams} has forced the thunk {@code predictFuturePParams} stored at the
   * previous boundary. A missing freeze is unavailable, not the latest known parameters. Null
   * clears the wiring.
   *
   * <p>WS38 M1: the caller ({@code GovernanceBoot.buildRatifyMonitor}) wires this only behind
   * {@code -Dcardano.bean.ratify.enact} — the same flag that gates the recurring enact sink. With
   * the flag off, this is never called (or a prior wiring is left as is): the fork path then falls
   * through {@link #protocolParamsForEpoch} to the recorded/floor parameters, exactly like the live
   * tip (whose served pparams the no-op enact sink also leaves on the floor). Both paths must read
   * the same source — the monitor's candidate is unverified/best-effort until the flag is on.
   */
  public void followFrozenPulser(RatifyMonitor monitor) {
    if (monitor == null) {
      this.tipEpoch = null;
      this.decidedRaw = null;
      return;
    }
    this.tipEpoch = monitor::observedTipEpoch;
    this.decidedRaw = monitor::decidedPParamsForEpoch;
  }

  /**
   * C5-PP B1: as {@link #followFrozenPulser}, from an explicit source: {@code decided} answers the
   * parameter array (with its protocol version) a block in an epoch ahead of {@code tip} is judged
   * under. The from-genesis boot wires it to {@link FromGenesisParamFollower#decidedArrayFor}: the
   * network's parameters with the monitor's decided updates, not the monitor's own holder array. It
   * replaces the major-only wiring ({@link #followFrozenPulserMajor}), which it already carries.
   */
  public void followDecidedParameters(
      Supplier<OptionalLong> tip, LongFunction<Optional<byte[]>> decided) {
    this.majorTipEpoch = null;
    this.decidedMajorArray = null;
    this.tipEpoch = tip;
    this.decidedRaw = decided;
  }

  /** C5-PP N1: the monitor's tip and its {@code suspectTally}; null when not wired. */
  private volatile Supplier<OptionalLong> suspicionTip;

  private volatile LongFunction<String> decisionSuspicion;

  /**
   * C5-PP N1: for an epoch ahead of {@code tip}, {@code suspect} says why the RATIFY monitor's
   * decision for it may be wrong (RatifyMonitor#suspectTally), so the crossing block is judged as
   * under unknown parameters; once the tip enters the epoch the monitor's sink marks it. Null
   * clears the wiring.
   */
  public void followDecisionSuspicion(Supplier<OptionalLong> tip, LongFunction<String> suspect) {
    this.suspicionTip = tip;
    this.decisionSuspicion = suspect;
  }

  /** C5-PP N1: {@link #decisionSuspicion}'s answer for an epoch ahead of the tip, or null. */
  private String suspectedAhead(long epoch) {
    Supplier<OptionalLong> tipSource = suspicionTip;
    LongFunction<String> suspect = decisionSuspicion;
    if (tipSource == null || suspect == null) {
      return null;
    }
    try {
      OptionalLong tip = tipSource.get();
      return tip.isEmpty() || epoch <= tip.getAsLong() ? null : suspect.apply(epoch);
    } catch (RuntimeException unavailable) {
      return "the RATIFY monitor's decision for epoch " + epoch + " could not be checked";
    }
  }

  /**
   * C5-PP: set on a snapshot boot with {@code -Dcardano.bean.ratify.enact=false} only: the
   * parameters stay on the floor beside a monitor that decides others, so {@link
   * #protocolParamsUncertainty} compares the two for an epoch ahead of the tip.
   */
  private volatile boolean paramsFloorBesideMonitor;

  /** C5-PP: see {@link #paramsFloorBesideMonitor}. */
  public void setParamsFloorBesideMonitor(boolean floor) {
    this.paramsFloorBesideMonitor = floor;
  }

  /** The schedule for exactly {@code epoch}, or {@code null}. Caller holds the monitor. */
  private Scheduled scheduledExact(long epoch) {
    Scheduled s = scheduled;
    return s != null && epoch == s.epoch() ? s : null;
  }

  /**
   * Whether an enactment at or after {@code epoch} is already recorded. Caller holds the monitor.
   */
  private boolean recordedCovers(long epoch) {
    return protocolParamsByEpoch.ceilingKey(epoch) != null;
  }

  /**
   * The frozen pulser's answer when {@code epoch} is strictly ahead of the observed tip and the
   * snapshot schedule does not cover it. {@link PulserQuery#NO} leaves the historical floor in
   * place. Does not hold this validator's monitor across the pulser call.
   *
   * <p>X26: recorded history for an epoch ahead of the tip does not stop the pulser. The monitor
   * enters an epoch before its own sink records the boundary; an entry ahead of its tip is either a
   * rollback's restore of the array from before that boundary ({@code RatifyMonitor}'s undo
   * re-delivers it under the boundary's key, WS59 item 3) or, within one block's fan-out, the
   * one-shot enactor's entry for the snapshot's boundary, which is the array the pulser answers
   * there. The boundary's first block is judged under what it enacts, as {@link #decidedMajor} does
   * for the major. The callers keep the recorded floor when the pulser has no answer.
   */
  private PulserQuery queryPulser(long epoch) {
    Supplier<OptionalLong> tipSource = this.tipEpoch;
    LongFunction<Optional<byte[]>> source = this.decidedRaw;
    if (tipSource == null || source == null) {
      return PulserQuery.NO;
    }
    OptionalLong tip;
    try {
      tip = tipSource.get();
    } catch (RuntimeException e) {
      return PulserQuery.UNAVAILABLE;
    }
    if (tip.isEmpty() || epoch <= tip.getAsLong()) {
      return PulserQuery.NO;
    }
    synchronized (this) {
      if (scheduledExact(epoch) != null) {
        return PulserQuery.NO;
      }
    }
    Optional<byte[]> raw;
    try {
      raw = source.apply(epoch);
    } catch (RuntimeException e) {
      return PulserQuery.UNAVAILABLE;
    }
    if (raw == null || raw.isEmpty()) {
      return PulserQuery.UNAVAILABLE;
    }
    try {
      byte[] pp = raw.orElseThrow();
      ProtocolParams params = SnapshotLoader.protocolParamsFromArray(pp);
      int major = Math.toIntExact(Enact.protocolVersionOf(pp).major());
      return PulserQuery.of(params, major);
    } catch (RuntimeException e) {
      return PulserQuery.UNAVAILABLE;
    }
  }

  /**
   * One-line retained range for the wbheld ancestor diagnostic ({@code
   * -Dcardano.bean.multipeer.ledgerGate.ancestorDiag=true}): the recorded per-epoch parameter
   * history, the scheduled epoch, and whether the slot→epoch schedule is wired. Read-only; callers
   * log it when a fork's epoch has no parameters.
   */
  String diagParamsRange() {
    synchronized (this) {
      String window =
          protocolParamsByEpoch.isEmpty()
              ? "none"
              : protocolParamsByEpoch.firstKey()
                  + ".."
                  + protocolParamsByEpoch.lastKey()
                  + "#"
                  + protocolParamsByEpoch.size();
      return "epochs=["
          + window
          + "] scheduled="
          + (scheduled == null ? "none" : String.valueOf(scheduled.epoch()))
          + " slotEpochs="
          + (epochOfSlot == null ? "absent" : "wired");
    }
  }

  Optional<ProtocolParams> protocolParamsForEpoch(long epoch) {
    PulserQuery pulser = queryPulser(epoch);
    synchronized (this) {
      return paramsLocked(epoch, pulser);
    }
  }

  /** AD2: the parameters for {@code epoch} from one pulser answer; caller holds this monitor. */
  private Optional<ProtocolParams> paramsLocked(long epoch, PulserQuery pulser) {
    if (pulser.applies && pulser.params != null) {
      return Optional.of(pulser.params); // X26: also over a rollback's restore entry
    }
    if (recordedCovers(epoch)) {
      Map.Entry<Long, ProtocolParams> effective = protocolParamsByEpoch.floorEntry(epoch);
      return effective == null ? Optional.empty() : Optional.of(effective.getValue());
    }
    if (pulser.applies) {
      return Optional.empty(); // the pulser has no answer for an epoch ahead of the tip
    }
    Scheduled ahead = scheduledExact(epoch);
    if (ahead != null) {
      return Optional.of(ahead.params());
    }
    Map.Entry<Long, ProtocolParams> effective = protocolParamsByEpoch.floorEntry(epoch);
    return effective == null ? Optional.empty() : Optional.of(effective.getValue());
  }

  /** AD2: the recorded/scheduled/pulser major for {@code epoch}; caller holds this monitor. */
  private Integer majorLocked(long epoch, PulserQuery pulser) {
    Integer historical = null;
    boolean covered = recordedCovers(epoch);
    if (pulser.applies && pulser.params != null) {
      historical = pulser.major; // X26: also over a rollback's restore entry, see queryPulser
    } else if (!pulser.applies || covered) {
      Scheduled ahead = covered ? null : scheduledExact(epoch);
      if (ahead != null && enactedProtocolMajor != null) {
        // L-A4r-AHEAD: only beside a wired live major; unwired, the whole path stays on the
        // compiled-in default.
        historical = ahead.major();
      } else if (enactedMajorByEpoch.higherKey(epoch) != null) {
        Map.Entry<Long, Integer> inForce = enactedMajorByEpoch.floorEntry(epoch);
        historical = inForce == null ? null : inForce.getValue();
      } else if (enactedProtocolMajor != null) {
        historical = enactedMajorByEpoch.get(epoch); // X26: the exact entry, else the live major
      }
    }
    return historical;
  }

  /**
   * Wire the live governance state (the {@link com.zw3rk.bean.consensus.runtime.GovernanceTracker})
   * so the GOV {@code DisallowedVoters} check can resolve each voted action's type. Set once during
   * node wiring; before it is set, vote checks defer (never reject).
   */
  public void setGovStateSource(Supplier<GovState> govStateSource) {
    this.govStateSource = govStateSource;
  }

  /** Arm fail-closed live governance validation after construction-site wiring. */
  public void requireGovState() {
    this.govStateRequired = true;
  }

  /**
   * Q10: the enacted protocol version and hard-fork root of the state {@link #govStateSource}
   * answers for (see {@link LedgerValidator.HardForkBase}); the mempool reads the same source. Null
   * until wired, and a null answer is "unknown": the GOV successor test of a {@code
   * HardForkInitiation} on a followed block then refuses only a non-successor of a tabled parent
   * (G1; chain data is not refused on a gap in bean's own record).
   */
  private Supplier<LedgerValidator.HardForkBase> hardForkBaseSource;

  /** Wire {@link #hardForkBaseSource}. Null clears it. */
  public void setHardForkBaseSource(Supplier<LedgerValidator.HardForkBase> source) {
    this.hardForkBaseSource = source;
  }

  /**
   * NDC-3/NDC-4: the enacted roots and constitution guardrails of the state {@link #govStateSource}
   * answers for (see {@link LedgerValidator.EnactedGovView}); the mempool reads the same source.
   * Null until wired, and a null answer is "unknown": the GOV prev-action and guardrails rules then
   * judge only what no root can change.
   */
  private Supplier<LedgerValidator.EnactedGovView> enactedGovViewSource;

  /** Wire {@link #enactedGovViewSource}. Null clears it. */
  public void setEnactedGovViewSource(Supplier<LedgerValidator.EnactedGovView> source) {
    this.enactedGovViewSource = source;
  }

  /**
   * The enacted view right now, or null when none is wired or it cannot be read. Package-visible
   * for the soak-wiring regression.
   */
  LedgerValidator.EnactedGovView enactedGovViewNow() {
    Supplier<LedgerValidator.EnactedGovView> source = enactedGovViewSource;
    if (source == null) {
      return null;
    }
    try {
      return source.get();
    } catch (RuntimeException unreadable) {
      return null; // unknown, never a guess
    }
  }

  /** The base right now, or null when none is wired or it cannot be read. */
  private LedgerValidator.HardForkBase hardForkBaseNow() {
    Supplier<LedgerValidator.HardForkBase> source = hardForkBaseSource;
    if (source == null) {
      return null;
    }
    try {
      return source.get();
    } catch (RuntimeException unreadable) {
      return null; // unknown, never a guess: the successor test judges only a tabled parent
    }
  }

  /**
   * Whether the live governance-state checks are ARMED (F-DEFERRED). Read by {@link DeferredRules}
   * so the startup self-report derives what is deferred from this object rather than from a
   * hand-maintained list that goes stale the day the rule is wired.
   */
  public boolean govStateRequired() {
    return govStateRequired;
  }

  /** Wire the atomic targeted parent certificate snapshot used by {@link LedgerValidator}. */
  public void setValidationCertStateSource(CertStateSource validationCertStateSource) {
    this.validationCertStateSource = validationCertStateSource;
  }

  /**
   * Wire the committee seam (NDC-4 committee). Null leaves it unwired (the committee rules judge
   * and count nothing on a followed block).
   */
  public void setCommitteeSource(
      java.util.function.Supplier<ConstitutionalCommitteeState> committeeSource) {
    this.committeeSource = committeeSource;
  }

  /**
   * Wire the point-addressed committee (NDC-B18). With it, a leg whose parent is a known ledger
   * point (a captured MONITOR hand-off, an anchored fork) judges the committee rules against the
   * committee as of that point; without it such a leg is not judged against any committee.
   */
  public void setCommitteeAtPoint(
      java.util.function.Function<LedgerPoint, Optional<ConstitutionalCommitteeState>>
          committeeAtPoint) {
    this.committeeAtPoint = committeeAtPoint;
  }

  /** Whether the committee seam is wired on this validator. */
  boolean committeeWired() {
    return committeeSource != null;
  }

  /**
   * NDC-B18: the committee as of {@code point}, for a leg whose parent is not the live tip. {@link
   * ConstitutionalCommitteeState#UNKNOWN} (neither judged nor counted) when the seam is not wired,
   * or when the point is not retained or no point-addressed view is wired: a committee of another
   * point is never substituted. The miss is logged at WARNING, since it silently removes a rule's
   * coverage for the leg.
   */
  ConstitutionalCommitteeState committeeAt(LedgerPoint point) {
    if (committeeSource == null || point == null) {
      return ConstitutionalCommitteeState.UNKNOWN;
    }
    Optional<ConstitutionalCommitteeState> at =
        committeeAtPoint == null ? Optional.empty() : committeeAtPoint.apply(point);
    if (at.isEmpty()) {
      // Counted always, logged for the first miss and then every 64th (as CommitteeStateSource
      // thins its own fallback): every leg built on an unretained point asks again.
      long misses = committeeMisses.incrementAndGet();
      if (misses == 1 || misses % COMMITTEE_MISS_LOG_EVERY == 0) {
        LOG.log(
            System.Logger.Level.WARNING,
            "committee view not retained for slot "
                + point.slot()
                + ": the committee rules are not judged for the legs built on it (never against"
                + " the live committee) (miss #"
                + misses
                + ")");
      }
      return ConstitutionalCommitteeState.UNKNOWN;
    }
    ConstitutionalCommitteeState view = at.get();
    if (view.posture() == ConstitutionalCommitteeState.Posture.BOUNDARY_PENDING) {
      // NDC fix5 (R9): count-only. The leg still abstains through !known() (never a false verdict
      // on a block); the count says how often a leg was built on an epoch the monitor had not
      // entered, which would otherwise be invisible next to the mempool-side pending count.
      long pending = committeePending.incrementAndGet();
      if (pending == 1) {
        LOG.log(
            System.Logger.Level.INFO,
            "committee view for slot "
                + point.slot()
                + " is BOUNDARY_PENDING on the block path (the RATIFY monitor has not entered its"
                + " epoch): the committee rules abstain for the legs built on it; counted");
      }
    }
    return view;
  }

  /** {@link #committeeAt} answers that were {@code BOUNDARY_PENDING} (NDC fix5 R9). */
  private final AtomicLong committeePending = new AtomicLong();

  /** How many {@link #committeeAt} answers were {@code BOUNDARY_PENDING} (count-only). */
  long committeePending() {
    return committeePending.get();
  }

  /** Log one {@link #committeeAt} miss in this many (the first is always logged). */
  private static final long COMMITTEE_MISS_LOG_EVERY = 64;

  /** {@link #committeeAt} calls for a point the committee view did not retain. */
  private final AtomicLong committeeMisses = new AtomicLong();

  /** How many {@link #committeeAt} calls met a point the committee view did not retain. */
  long committeeMisses() {
    return committeeMisses.get();
  }

  /**
   * NDC-B18: count {@code n} rule judgements a candidate-branch fork left out because its block is
   * past the anchor's epoch boundary (see {@link AnchoredBranchLedger}), in the counter the leg
   * path of this validator uses ({@link #boundaryAbstained()}).
   */
  void noteBoundaryAbstained(long n) {
    if (n > 0) {
      boundaryAbstained.addAndGet(n);
    }
  }

  /** {@code state} with the wired committee; the identity when unwired or {@code state} is null. */
  private CertState withCommittee(CertState state) {
    return state == null || committeeSource == null
        ? state
        : state.withCommittee(committeeSource.get());
  }

  /**
   * As {@link #withCommittee(CertState)}, for the first leg of an epoch the state behind the views
   * has not entered (NDC-B18). The boundary enacts and prunes the committee before the leg's first
   * block, and that transition is not run for the committee, so the committee of the state is the
   * wrong one for the leg: it is left unknown, and the rules neither judge nor count.
   */
  private CertState withLegCommittee(CertState state, boolean pastBoundary) {
    if (state == null || committeeSource == null || !pastBoundary) {
      return withCommittee(state);
    }
    return state.withCommittee(ConstitutionalCommitteeState.UNKNOWN);
  }

  /** Arm fail-closed pool-registration validation after the production source is wired. */
  public void requireValidationCertState() {
    this.validationCertStateRequired = true;
  }

  /** Whether pool-registration value conservation is ARMED (F-DEFERRED; see above). */
  public boolean validationCertStateRequired() {
    return validationCertStateRequired;
  }

  /**
   * Whether the recurring RATIFY enactment is applying, which removes the {@code
   * ProposalDepositIncorrect} follow-path carve-out (HE-B1). Read by {@link DeferredRules}.
   */
  public boolean ratifyEnact() {
    return ratifyEnact;
  }

  /**
   * Wire the network's {@link SlotTime} so phase-2 builds {@code txInfoValidRange} in POSIX time
   * (the ledger's unit) rather than raw slots. Set once during node wiring.
   */
  public void setSlotTime(SlotTime slotTime) {
    this.slotTime = slotTime;
  }

  /**
   * Wire the shared mempool Phase-2 reuse cache ({@link Mempool#phase2ReuseCache}) so peer block
   * adoption reuses verdicts the mempool already verified at admission instead of re-running UPLC
   * evaluation. The reuse is fail-closed (see {@link Phase2ReuseCache}): any contract miss falls
   * back to full evaluation, and an unwired (null) cache evaluates everything from scratch.
   * Propagated to forks by {@link #forkFor}. Set once during node wiring.
   */
  public void setPhase2ReuseCache(Phase2ReuseCache cache) {
    this.phase2Reuse = cache;
  }

  /** The shared mempool Phase-2 reuse cache, or null when unwired (full evaluation). */
  public Phase2ReuseCache phase2ReuseCache() {
    return phase2Reuse;
  }

  /**
   * Wire the live reward-account state (the {@code LedgerStateTracker}) so the withdrawal drain
   * rule (#204) can be checked on followed blocks. Unlike the sources above this does <b>not</b>
   * fail-open: {@code LedgerValidator} refuses a withdrawal-bearing transaction it cannot check, so
   * leaving this unset turns every such transaction into a reported divergence.
   *
   * <p>The tracker only advances once the block is applied, so it supplies the <em>pre-block</em>
   * account state — which is the correct base, but not on its own a correct per-transaction view.
   * {@link #divergences} therefore layers a {@link RewardAccountView.Overlay} over it for the
   * block, so a second transaction withdrawing from an account an earlier one in the same block
   * drained sees it empty. Without that, its (necessarily 0-lovelace) withdrawal reads as
   * incomplete: a false divergence in monitor mode, and a false rejection under phase-1 ENFORCE
   * (#204).
   */
  public void setRewardAccounts(RewardAccountView rewardAccounts) {
    this.rewardAccounts = rewardAccounts;
  }

  /**
   * Reward accounts at a retained chain point. Production wires {@code
   * LedgerStateTracker::lookupAt}.
   */
  @FunctionalInterface
  public interface RewardHistory {
    Optional<RewardAccountView.Accounts> at(LedgerPoint point, Collection<Credential> credentials);
  }

  /**
   * Certificate state at a retained chain point. Production wires {@code
   * LedgerStateTracker::certStateAt}.
   */
  @FunctionalInterface
  public interface CertHistory {
    Optional<CertState> at(
        LedgerPoint point, Collection<Credential> credentials, Collection<String> poolIds);
  }

  public void setRewardHistory(RewardHistory rewardHistory) {
    this.rewardHistory = rewardHistory;
  }

  public void setCertHistory(CertHistory certHistory) {
    this.certHistory = certHistory;
  }

  /** Pin DRep delegations at hand-off. Does not replace the live delegation view. */
  public void setDrepStateSource(Supplier<VoteDelegationState> drepStateSource) {
    this.drepStateSource = drepStateSource;
  }

  /**
   * UTxO read at MONITOR hand-off. {@code pin.get()} must be the parent state, not a view that
   * follows later adopts.
   */
  public void setParentUtxoPin(Supplier<Map<Transaction.Input, UtxoEntry>> parentUtxoPin) {
    this.parentUtxoPin = parentUtxoPin;
  }

  /**
   * Clock for {@link #setParentUtxoPin}. Called once at hand-off; the returned supplier is read
   * again before the async judge.
   */
  public void setParentPinClock(Function<LedgerPoint, BooleanSupplier> parentPinClock) {
    this.parentPinClock = parentPinClock;
  }

  /**
   * Clock for {@link #rewardHistory} (and {@link #certHistory}, the same bounded-retention shape).
   * Called once at hand-off, same as {@link #setParentPinClock}; the returned supplier is read
   * again before the async judge.
   */
  public void setRewardHistoryClock(Function<LedgerPoint, BooleanSupplier> rewardHistoryClock) {
    this.rewardHistoryClock = rewardHistoryClock;
  }

  /**
   * The pin's staleness, snapshotted now: stale if EITHER the UTxO clock or the reward/cert-history
   * clock says so. Null only when neither is wired.
   */
  BooleanSupplier parentPinStaleAt(LedgerPoint parent) {
    BooleanSupplier utxoStale = parentPinClock == null ? null : parentPinClock.apply(parent);
    BooleanSupplier rewardStale =
        rewardHistoryClock == null ? null : rewardHistoryClock.apply(parent);
    if (utxoStale == null) {
      return rewardStale;
    }
    if (rewardStale == null) {
      return utxoStale;
    }
    return () -> utxoStale.getAsBoolean() || rewardStale.getAsBoolean();
  }

  /**
   * Isolated validator with identical enforcement/configuration but caller-supplied candidate
   * state. No mutable live view or source is retained by the returned validator.
   */
  BlockValidator forkFor(
      Map<Transaction.Input, UtxoEntry> utxo,
      RewardAccountView accounts,
      GovState govState,
      CertState certState) {
    return forkFor(utxo, accounts, govState, certState, pparams);
  }

  BlockValidator forkFor(
      Map<Transaction.Input, UtxoEntry> utxo,
      RewardAccountView accounts,
      GovState govState,
      CertState certState,
      ProtocolParams effectiveProtocolParams) {
    BlockValidator fork = new BlockValidator(utxo, effectiveProtocolParams, networkId, enforce);
    fork.phase2Enforce = phase2Enforce;
    fork.phase2Reuse = phase2Reuse;
    fork.scriptPlanEnforce = scriptPlanEnforce;
    fork.bootstrapWitnessEnforce = bootstrapWitnessEnforce;
    fork.ratifyEnact = ratifyEnact;
    fork.slotTime = slotTime;
    fork.bbodyGeneration = bbodyGeneration; // J4: null (the armed one) outside tests
    fork.rewardAccounts = accounts;
    fork.govStateSource = govState == null ? null : () -> govState;
    fork.govStateRequired = govStateRequired;
    fork.validationCertStateSource = certState == null ? null : CertStateSource.fixed(certState);
    fork.validationCertStateRequired = validationCertStateRequired;
    // NDC-4 committee: the committee as of NOW, as a value, like the enacted major below.
    ConstitutionalCommitteeState forkCommittee =
        committeeSource == null ? null : committeeSource.get();
    fork.committeeSource = forkCommittee == null ? null : () -> forkCommittee;
    // N20: the fork bounds a pool_retirement epoch with the same map this validator does. A fork
    // of a fork keeps the map it was given.
    fork.retirementEpochOfSlot = epochOfSlot != null ? epochOfSlot : retirementEpochOfSlot;
    // A4: carry the ENACTED protocol major into the fork. Without it the isolated validator fell
    // back to the compiled-in default, and that value gates builtin/language availability in
    // ledger and script validation — so a candidate was judged under different rules than the
    // live tip, silently.
    //
    // Snapshot the VALUE, not the supplier: the live source is deliberately read per block because
    // a hard fork enacts at an epoch boundary, and a fork is an isolated view of a COMPETING
    // branch. Retaining the live supplier would let an enactment on the live tip retroactively
    // change the rules this candidate is being judged under. A candidate that enacts a new major
    // within itself re-arms its fork with setEnactedProtocolMajor, exactly as it re-supplies the
    // candidate protocol parameters.
    int forkMajor = enactedProtocolMajorOrDefault();
    fork.enactedProtocolMajor = () -> forkMajor;
    // WB-11 (Astra B2): carry the era floor into the fork the same way, as a value. Without it
    // the isolated validator judged a major-8 Conway-born block as Babbage (list-form SDH
    // default, skipped withdrawals-delegated rule and ref-script cap, first-equal cert index,
    // refused V1/V2 ref-inputs, inclusive upper bound) while the root judged it as Conway — a
    // valid competing block refused, or an invalid one accepted. Unlike the enacted major the
    // floor is boot-time-once (set by the genesis follower's attach), so a plain copy cannot
    // go stale; either side re-arms explicitly with setEraFloorMajor without touching the other.
    fork.eraFloorMajor = eraFloorMajor;
    // Q10: the hard-fork base is carried the same way, as a value. Where the fork is then judged
    // under another epoch's major (forkForEpoch), the base no longer names that major and the
    // successor test is silent.
    LedgerValidator.HardForkBase forkBase = hardForkBaseNow();
    fork.hardForkBaseSource = forkBase == null ? null : () -> forkBase;
    LedgerValidator.EnactedGovView forkView = enactedGovViewNow();
    fork.enactedGovViewSource = forkView == null ? null : () -> forkView;
    return fork;
  }

  /**
   * A validator whose parent state is the state at {@code parent}, captured now. Call this before
   * the tip moves. UTxO, governance, rewards, certificates, treasury, DRep delegations, and the
   * enacted major are pinned. The DRep delegator index has no historical snapshot and is copied
   * live — a later {@code unreg_drep} can disagree with a synchronous judge.
   *
   * <p>WS57 L2c: without {@link #parentUtxoPin} wired, the UTxO side falls back to {@link
   * #liveView} — correct only for a synchronous judge on this thread, where the live view IS the
   * parent (nothing else can move it first). An async MONITOR caller judges later, off-thread,
   * against a view that has kept moving since this capture — the wrong state, with no exception to
   * catch it by. Production always wires the pin (see {@code SnapshotUtxoLsm.pinnedLiveView}); this
   * fallback exists only for a synchronous caller or a test that pins nothing on purpose, so it
   * logs loudly rather than silently substituting the wrong state for a caller that expected a real
   * pin.
   */
  BlockValidator captureParentFork(LedgerPoint parent) {
    return captureParentFork(parent, parent == null ? 0L : parent.slot());
  }

  /** Most epochs past the parent's whose rules one capture pins (AD3): a bound on peer-chosen slots. */
  private static final long MAX_PINNED_EPOCH_SPAN = 64;

  /**
   * As {@link #captureParentFork(LedgerPoint)}, for a chunk whose last block is at {@code
   * lastSlot}. AD3: the rules are pinned for every epoch from the parent's through the last block's
   * (and always the parent's next one), not for two epochs on the premise that a chunk of at most k/4
   * blocks spans one boundary: a sparse-slot chunk can cross several, and an epoch left out is judged
   * under the live rules.
   */
  BlockValidator captureParentFork(LedgerPoint parent, long lastSlot) {
    Map<Transaction.Input, UtxoEntry> utxo;
    if (parentUtxoPin != null) {
      utxo = parentUtxoPin.get();
    } else {
      LOG.log(
          System.Logger.Level.WARNING,
          "captureParentFork: no UTxO pin wired at slot "
              + (parent == null ? "?" : parent.slot())
              + " — falling back to the live view, which keeps moving after this capture; an"
              + " async judge against it is judging the wrong state (WS57 L2c)");
      utxo = liveView;
    }
    GovState gov = govStateSource == null ? null : govStateSource.get();
    RewardAccountView accounts = pinnedRewards(parent);
    BlockValidator fork = forkFor(utxo, accounts, gov, null, pparams);
    fork.setValidationCertStateSource(pinnedCerts(parent));
    if (parent != null && committeeSource != null) {
      // NDC-B18: the committee of the parent, not whatever the live source says when the worker
      // gets to it (or, here, at the instant of the capture: the two halves are read at one point).
      ConstitutionalCommitteeState atParent = committeeAt(parent);
      fork.committeeSource = () -> atParent;
    }
    fork.setEpochOfSlot(epochOfSlot);
    fork.setDRepDelegatorIndex(drepDelegatorIndex);
    fork.setTreasury(frozenTreasury(parent));
    fork.setDRepDelegations(frozenDrep());
    // WS74: the worker judges later, when the live tip (and with it the live major and the
    // pulser's notion of the tip) may have moved on. Pin, now, the rules of every epoch from the
    // parent's through the chunk's last block's (at least the next one): a chunk of sparse slots
    // can cross more than one boundary (AD3).
    if (parent != null && epochOfSlot != null) {
      long parentEpoch = epochOfSlot.applyAsLong(parent.slot());
      long lastEpoch = Math.max(parentEpoch + 1, epochOfSlot.applyAsLong(lastSlot));
      lastEpoch = Math.min(lastEpoch, parentEpoch + MAX_PINNED_EPOCH_SPAN);
      Map<Long, Rules> pinnedRules = new java.util.HashMap<>();
      for (long e = parentEpoch; e <= lastEpoch; e++) {
        pinnedRules.put(e, rulesForEpoch(e));
      }
      fork.capturedRules = Map.copyOf(pinnedRules);
      // FS-J2: the pinned views hold the parent's epoch. A leg in the next epoch reads state the
      // transition changes, and by the time the worker judges it the live state has moved past the
      // parent, so the state after the transition cannot be asked for then. Record what is needed
      // to know which judgements to leave out (see boundaryViews): the epoch, and the pools whose
      // registration the boundary changes. Reading them is a walk over the pending retirements and
      // the staged re-registrations, a few hundred entries; it does not run the transition, which
      // a MONITOR hand-off must not wait for.
      TickedLedgerView.Source ledger = tickedLedger;
      if (ledger != null) {
        fork.pinnedEpoch = OptionalLong.of(parentEpoch);
        fork.pinnedChangedPools = Set.copyOf(ledger.poolsChangedAtBoundary(parentEpoch + 1));
        // D12: not read now (the transition has not been folded yet); asked when the worker judges.
        fork.pinnedParent = parent;
        fork.boundaryViewSource = ledger;
        fork.boundaryViewJudged = boundaryViewJudged;
      }
    }
    return fork;
  }

  /**
   * CN44: pin {@code fork}, a {@link #forkForEpoch} fork judging the FIRST block after {@code
   * anchor} (the last point before an epoch boundary), on the tracker's own transition into {@code
   * anchorEpoch + 1}. The tracker pins a {@link BoundaryViewHandle} for the last few boundaries it
   * folded; it is a function of the chain up to its {@code parent}, so a competing block whose
   * parent is {@code anchor} meets exactly that transition. The leg is then judged as a pinned
   * MONITOR hand-off is (see {@link #boundaryViews}): reward balances after the payout, and what
   * the handle does not settle (pools the boundary changes, the treasury, the VRF/BLS ownership,
   * votes) abstained and counted in {@link #boundaryAbstained()}.
   *
   * <p>Read-only: nothing here, and nothing the pinned fork does, touches the live state. The
   * handle is immutable and read without a lock. The pools the boundary changes are unknown (the
   * tracker may have crossed it since), so a leg that registers a pool is {@code unjudgeable}.
   *
   * @return false, with {@code fork} untouched, when no handle on that transition is held
   */
  boolean pinBoundaryParent(BlockValidator fork, LedgerPoint anchor, long anchorEpoch) {
    TickedLedgerView.Source ledger = tickedLedger;
    if (ledger == null || anchor == null || fork.retirementEpochOfSlot == null) {
      return false;
    }
    boolean held =
        ledger
            .boundaryView(anchorEpoch + 1, anchor)
            .filter(h -> h.fromEpoch() == anchorEpoch)
            .isPresent();
    if (!held) {
      return false;
    }
    fork.pinnedEpoch = OptionalLong.of(anchorEpoch);
    fork.pinnedChangedPools = null; // unknown: see above
    fork.pinnedParent = anchor;
    fork.boundaryViewSource = ledger;
    fork.boundaryViewJudged = boundaryViewJudged;
    return true;
  }

  private RewardAccountView pinnedRewards(LedgerPoint parent) {
    if (rewardHistory == null || parent == null) {
      return rewardAccounts;
    }
    RewardHistory history = rewardHistory;
    return new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        return history
            .at(parent, credentials)
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "reward accounts at parent slot " + parent.slot() + " are not retained"));
      }

      @Override
      public long accountsVersion() {
        return 0L;
      }
    };
  }

  private CertStateSource pinnedCerts(LedgerPoint parent) {
    if (certHistory == null || parent == null) {
      return validationCertStateSource;
    }
    CertHistory history = certHistory;
    return (credentials, poolIds) ->
        history
            .at(parent, credentials, poolIds)
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "certificate state at parent slot " + parent.slot() + " is not retained"));
  }

  private LedgerValidator.TreasuryView frozenTreasury(LedgerPoint parent) {
    if (treasury == null) {
      return null;
    }
    long epoch = -1L;
    if (parent != null && epochOfSlot != null) {
      epoch = epochOfSlot.applyAsLong(parent.slot());
    }
    OptionalLong value = treasury.treasuryInEpoch(epoch);
    if (value.isEmpty() && epoch >= 0) {
      value = treasury.treasuryInEpoch(-1L);
    }
    OptionalLong frozen = value;
    long frozenEpoch = epoch;
    return asked -> asked < 0 || asked == frozenEpoch ? frozen : OptionalLong.empty();
  }

  private LedgerValidator.DRepDelegationView frozenDrep() {
    if (drepStateSource != null) {
      VoteDelegationState pinned = drepStateSource.get();
      return staker -> pinned != null && pinned.delegationOf(staker).isPresent();
    }
    return drepDelegations;
  }

  /**
   * The phase-1 divergences in {@code body} as applied at {@code slot}: each entry is a transaction
   * the network included but bean's phase-1 would reject (txid + reason). Empty means bean agrees.
   * Does not mutate the live view.
   */
  public List<String> divergences(long slot, ConwayBlockBody body) {
    return divergences(slot, body, null);
  }

  List<String> divergences(
      long slot, ConwayBlockBody body, PreDecodedHierarchy[] preDecodedHierarchies) {
    return divergences(slot, body, preDecodedHierarchies, false, null);
  }

  /**
   * As above, judging a closure-only leg with closure context when {@code closureOnly} (see {@link
   * #check(long, ConwayBlockBody, boolean)}), reusing the caller's shared hierarchy decodes and
   * phase-2 verdicts when supplied.
   */
  List<String> divergences(
      long slot,
      ConwayBlockBody body,
      PreDecodedHierarchy[] preDecodedHierarchies,
      boolean closureOnly,
      LedgerValidator.PrevalidatedPhase2[] prevalidated) {
    // A throwaway overlay per block: this entry point judges ONE block against the live view and
    // discards whatever it applied. Branch validation needs the opposite — see divergencesOver.
    return divergencesOver(
        OverlayUtxoMap.forBlockValidation(liveView),
        slot,
        body,
        closureOnly,
        preDecodedHierarchies,
        prevalidated);
  }

  /**
   * The phase-1 divergences in {@code body} at {@code slot}, judged against the caller-supplied
   * {@code view} and <b>applying</b> the block's accepted effects into it (A1).
   *
   * <p>The distinction from {@link #divergences(long, ConwayBlockBody)} is the whole point: that
   * one allocates a throwaway overlay, so a second block judged after it cannot see what the first
   * created. An ordered candidate branch must be judged the way the chain would apply it — block
   * {@code i+1} against the state block {@code i} left behind — so branch validation threads a
   * single overlay through every block instead. Handing in the view also means the caller decides
   * WHICH state the branch is judged against; nothing here assumes the live tip.
   */
  List<String> divergencesOver(
      Map<Transaction.Input, UtxoEntry> view, long slot, ConwayBlockBody body) {
    return divergencesOver(view, slot, body, false);
  }

  /**
   * One block transaction's Dijkstra decode, shared between the phase-2 pass (which decodes each
   * undecoded transaction to evaluate it) and the reward-accounts pass (whose hierarchy judge would
   * decode the same transaction again). Decoded once per block step on first use; a transaction
   * only one pass touches still decodes exactly once. Package-visible for {@link
   * BlockHierarchyJudge}, which consumes the shared decode.
   */
  record PreDecodedHierarchy(DijkstraTx.DecodedTransaction decoded, RuntimeException decodeError) {
    static PreDecodedHierarchy decode(
        ConwayBlockBody.BlockTransaction bt, LeiosPrototype generation) {
      try {
        return new PreDecodedHierarchy(BlockHierarchyJudge.decode(bt, generation), null);
      } catch (RuntimeException e) {
        return new PreDecodedHierarchy(null, e);
      }
    }

    DijkstraTx.DecodedTransaction decodedOrThrow() {
      if (decodeError != null) {
        throw decodeError;
      }
      return decoded;
    }
  }

  List<String> divergencesOver(
      Map<Transaction.Input, UtxoEntry> view, long slot, ConwayBlockBody body, boolean closure) {
    return divergencesOver(view, slot, body, closure, null);
  }

  List<String> divergencesOver(
      Map<Transaction.Input, UtxoEntry> view,
      long slot,
      ConwayBlockBody body,
      boolean closure,
      PreDecodedHierarchy[] preDecodedHierarchies) {
    return divergencesOver(view, slot, body, closure, preDecodedHierarchies, null);
  }

  List<String> divergencesOver(
      Map<Transaction.Input, UtxoEntry> view,
      long slot,
      ConwayBlockBody body,
      boolean closure,
      PreDecodedHierarchy[] preDecodedHierarchies,
      LedgerValidator.PrevalidatedPhase2[] prevalidated) {
    // A leg of one block: exactly the state the live follower judges a single block against.
    Leg leg = openLeg(view, slot, List.of(body));
    if (leg.unjudgeable() != null) {
      // No verdict can be formed. Reported as a divergence so an enforcing caller does not take a
      // block it could not check; the text says it is not a rule failure.
      return List.of("block: NOT JUDGED: " + leg.unjudgeable());
    }
    try {
      return divergencesInAccountsPass(
          leg.validator(),
          leg.hierarchies(),
          body,
          slot,
          closure,
          preDecodedHierarchies,
          prevalidated);
    } finally {
      closeLeg(leg.validator());
    }
  }

  /**
   * Open the validator for one <b>leg</b>: a run of consecutive blocks of one epoch that is judged
   * against the state at the leg's parent, and threaded block to block the way the chain applies
   * it. ONE {@link LedgerValidator} serves the whole leg, so everything it carries from one
   * transaction to the next carries from one block to the next as well: the reward-account overlay
   * (drains and registrations), the certificate state (deposits, delegations, pool VRF keys), the
   * governance state, and the DRep-delegation effects (a vote delegation, a registration, an {@code
   * unreg_drep}). A fresh validator per block, with the same views of the leg's parent state wired
   * into each, judged a withdrawal in block {@code i+1} against a DRep delegation or an account
   * registration that block {@code i} had made as if neither had happened (258 false {@code
   * ConwayWdrlNotDelegatedToDRep}, 60 {@code IncompleteWithdrawals} and 5 {@code
   * WithdrawalsMissingAccounts} on 19 real mainnet chunks).
   *
   * <p>Only the effects of the transactions the validator ACCEPTED are carried (it folds them in on
   * its apply path), so a rejected transaction leaves nothing behind, and a later block is refused
   * for what an earlier block drained or removed as well as accepted for what it created.
   *
   * <p>Not carried, because a leg never contains the epoch transition that changes them: the reward
   * payout, the snapshot rotation, enactment and pool reaping (see {@link #epochLegLength}). The
   * treasury and the protocol parameters are those of the leg's epoch.
   *
   * <p>FS-J2: a leg can START past a transition, though: its first block is the first block of an
   * epoch the ledger state has not entered, because the state crosses the boundary only while it
   * folds that block. The leg's parent state is then the state after the transition, and {@link
   * #boundaryViews} supplies it.
   *
   * @param bodies every block of the leg, so the account and certificate snapshots are resolved
   *     once for the union of what the leg touches
   */
  private Leg openLeg(
      Map<Transaction.Input, UtxoEntry> view, long firstSlot, List<ConwayBlockBody> bodies) {
    return openLeg(view, firstSlot, bodies, List.of());
  }

  /**
   * As above, for a leg whose first block certifies a closure that was judged as a leg of its own
   * ({@link #closureAlone}): {@code certifiedClosure} is that closure's entries, which the fold
   * applies onto the parent state before the epoch transition, so the ticked view shows the state
   * after both (Q8). Empty for every other leg: a closure judged inside the leg is judged on the
   * state before it.
   */
  private Leg openLeg(
      Map<Transaction.Input, UtxoEntry> view,
      long firstSlot,
      List<ConwayBlockBody> bodies,
      List<byte[]> certifiedClosure) {
    lastMonitoredEnforcedCause = null;
    // GOV DisallowedVoters: snapshot the live governance state once for the leg (immutable; the
    // tracker only advances after the block is persisted, so this is the parent state the leg's
    // votes reference). A vote on an action not tabled here is deferred (resolver returns empty);
    // once wired, the validator's own evolving governance state answers instead.
    GovState gov = govStateSource == null ? null : govStateSource.get();
    // Q10: with it, the enacted protocol version and hard-fork root of that same state.
    LedgerValidator.HardForkBase hardForkBase = hardForkBaseNow();
    // NDC-3/NDC-4: and its enacted roots and guardrails, read with the same state.
    LedgerValidator.EnactedGovView enactedGovView = enactedGovViewNow();
    Function<Governance.GovActionId, Optional<Governance.GovAction>> govResolver =
        gov == null
            ? id -> Optional.empty()
            : id -> gov.proposal(id).map(Governance.ProposalProcedure::action);
    // WS74: the parameters and major of the leg's epoch (see rulesForSlot); every block of a leg is
    // in that one epoch.
    Rules rules = rulesForSlot(firstSlot);
    // P8: a Dijkstra transaction hierarchy (body key 23), or a single-level transaction with a
    // guarding redeemer or PlutusV4 key 8 (J4), is judged by BlockHierarchyJudge, so the leg's
    // state is resolved for its levels too. Without one this is the decoded transactions.
    TxLevelProjection levels = TxLevelProjection.active();
    LeiosPrototype generation = judgedGeneration();
    boolean hierarchies = BlockHierarchyJudge.anyHierarchy(bodies, levels);
    int transactionCount = 0;
    for (ConwayBlockBody body : bodies) {
      transactionCount += body.transactions().size();
    }
    List<Transaction> transactions = new ArrayList<>(transactionCount);
    List<Transaction> certJudgedTransactions = new ArrayList<>(transactionCount);
    List<List<Transaction>> judgedPerBt = new ArrayList<>(transactionCount);
    for (ConwayBlockBody body : bodies) {
      for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
        List<Transaction> btTxs = BlockHierarchyJudge.judgedTransactions(bt, levels, generation);
        judgedPerBt.add(btTxs);
        transactions.addAll(btTxs);
        // W4-C303-9/10: every transaction the folds apply is judged, certificates included.
        certJudgedTransactions.addAll(btTxs);
      }
    }
    // FS-J2: null unless the leg starts in an epoch the state behind the wired views has not
    // entered. Then the views below are the state AFTER the transition into that epoch.
    BoundaryViews boundary =
        boundaryViews(
            firstSlot,
            bodies,
            transactions,
            certJudgedTransactions,
            judgedPerBt,
            rules,
            gov,
            levels,
            certifiedClosure);
    if (boundary != null && boundary.unjudgeable != null) {
      return new Leg(null, 0, boundary.unjudgeable, null);
    }
    LedgerValidator validator =
        new LedgerValidator(view, rules.params(), networkId, govResolver, slotTime);
    validator.setBootstrapWitnessEnforce(bootstrapWitnessEnforce);
    // Resolve once so ordinary transactions and Dijkstra hierarchies share the same policy.
    String scriptIntegrityOverride =
        System.getProperty(LedgerValidator.SCRIPT_INTEGRITY_BLOCK_ENFORCE);
    boolean scriptIntegrityEnforce =
        scriptIntegrityOverride == null || Boolean.parseBoolean(scriptIntegrityOverride);
    validator.setScriptIntegrityEnforce(scriptIntegrityEnforce);
    // E2: with the switch on (the default), the script-purpose plan is a phase-1 rule of an
    // enforcing leg, so a missing redeemer, datum or script, an unsatisfied native script and a
    // validity tag the scripts contradict are divergences that reject. Only ever raised: with the
    // switch off, or in monitor posture, the validator keeps its own default (counting, unless
    // the property is set to true) and applies the transaction as the chain says.
    if (enforce && scriptPlanEnforce) {
      validator.setScriptPlanEnforce(true);
    }
    // BEAN-AR-20260818-41: cost scripts under the ENACTED protocol version when a source for it is
    // wired, instead of the compiled-in constant. Unset leaves the constant, so this changes
    // nothing on paths that have no served pparams to read.
    validator.setProtocolMajor(rules.major());
    // WB-11: the era floor travels with the major: a Conway-born chain at ledger major 8 still
    // enforces the era-indexed rules (per-block ref-script cap). 0 on paths with no birth era.
    validator.setEraFloorMajor(eraFloorMajor);
    // A decoded transaction that can run a PlutusV4 reference script is judged by the Dijkstra
    // phase 2 in phase 1's inline evaluation too (see runsOnDijkstraPhase2).
    if (generation.atLeast(LeiosPrototype.W42)) {
      validator.setEraPhase2(
          (bt, utxo, params, st, major) ->
              dijkstraPhase2Verdict(bt, utxo, params, st, major, generation));
    }
    // L-PRET: the POOL retirement-epoch bound resolves the current epoch from the block's own slot.
    // N20: a fork has no epochOfSlot and uses the map of the validator it was forked from.
    validator.setEpochOfSlot(epochOfSlot != null ? epochOfSlot : retirementEpochOfSlot);
    // ISVALID-GAPS item 1 (monitor-only on this path)
    validator.setTreasury(boundary != null ? boundary.treasury : treasury);
    // WS47 (monitor-only on this path)
    validator.setPoolVrfKeyHashSource(boundary != null ? boundary.vrf : poolVrfKeyHashSource);
    // W49 (monitor-only on this path): the ticked boundary carries the ticked BLS ownership
    // alongside VRF; without a boundary the live source answers, and without a view boundary.bls
    // is null (abstains rather than mis-judging against the pre-boundary state).
    validator.setPoolBlsKeyHashSource(boundary != null ? boundary.bls : poolBlsKeyHashSource);
    // ISVALID-GAPS item 2 (monitor-only)
    validator.setDRepDelegations(boundary != null ? boundary.drep : drepDelegations);
    validator.setDRepDelegatorIndex(drepDelegatorIndex); // WS11: unreg_drep clears drepDelegs
    // Finding 2: the phase-1 follow monitor validates Dijkstra RB transactions through a BARE
    // Conway validator — it has the decoded Conway projection, not the Dijkstra body, so there is
    // no per-transaction prototype to thread and this is one of the composition roots that falls
    // back to the armed generation (same fallback the decoders make in decode(byte[])). Without it
    // a chain-valid prototype-2026w36 PARTIAL withdrawal is reported as a phase-1 divergence — a
    // permanent false banner, and a false REJECT once phase-1 enforce is on. Safe on Conway-era
    // history even in a w36-armed process: the relaxation only ever ACCEPTS more, and the network
    // never produced a Conway block carrying a partial withdrawal for it to accept.
    validator.setWithdrawalPrototype(LeiosPrototype.active());
    if (validationCertStateRequired) {
      validator.requireCertState();
    }
    if (govStateRequired) {
      validator.requireGovState();
    }
    if (gov != null) {
      validator.setGovState(gov);
    }
    // Q10: a HardForkInitiation must propose the successor of the version it follows. Unless the
    // leg is known to be in the epoch the governance state, the version and the root are of, an
    // epoch transition may lie between them (the first leg of an epoch is judged before the fold
    // crosses into it, see boundaryViews): the base says so, and the validator then keeps only the
    // tests that hold whatever that transition enacted.
    boolean inStateEpoch = legInStateEpoch(firstSlot);
    LedgerValidator.HardForkBase legHardForkBase =
        hardForkBase == null || inStateEpoch ? hardForkBase : hardForkBase.beforeBoundary();
    validator.setHardForkBase(legHardForkBase);
    // A leg judged before the fold crosses into the epoch the state is of may have a boundary
    // between: the boundary can enact a root or a constitution this view does not show, so the
    // view is withheld (the base above is marked for the same reason).
    LedgerValidator.EnactedGovView legEnactedGovView = inStateEpoch ? enactedGovView : null;
    validator.setEnactedGovView(legEnactedGovView);
    // NDC-B18: a leg that starts in an epoch the state has not entered is judged against no
    // committee (see withLegCommittee); the transactions that read it are counted as abstained.
    boolean committeePastBoundary = boundary != null && committeeSource != null;
    if (committeePastBoundary) {
      for (Transaction tx : certJudgedTransactions) {
        if (LedgerValidator.readsCommitteeState(tx)) {
          boundary.abstained++;
        }
      }
    }
    CertState legCertState = null;
    if (boundary != null && boundary.certState != null) {
      legCertState = withLegCommittee(boundary.certState, committeePastBoundary);
      validator.setCertState(legCertState);
    } else if (validationCertStateSource != null) {
      legCertState =
          withLegCommittee(
              validationCertStateSource.snapshot(
                  CertStateSource.credentialsFor(transactions),
                  CertStateSource.poolIdsFor(certJudgedTransactions)),
              committeePastBoundary);
      validator.setCertState(legCertState);
    }
    // #204 — see setRewardAccounts
    RewardAccountView legAccounts = boundary != null ? boundary.accounts : rewardAccounts;
    validator.setRewardAccounts(legAccounts);
    // #204: one reward-account instant for the whole leg, overlaid so each transaction is judged
    // against what the earlier ones did, in this block and in the blocks before it. The validator
    // folds a transaction's drains and registrations in as it accepts it, so a transaction bean
    // rejects contributes nothing — which can cascade a genuine divergence onto a later dependent
    // transaction, exactly as the UTxO side already cascades when a rejected transaction produces
    // no outputs.
    if (!hierarchies) {
      validator.beginAccountsPass(transactions);
      return new Leg(validator, boundary == null ? 0 : boundary.abstained, null, null);
    }
    // P8: the same pass, built here (beginAccountsPass is exactly this) so the hierarchy judge
    // pins the same overlay and the two see each other's drains in block order.
    RewardAccountView.Overlay accountsPass =
        LedgerValidator.openAccountsPass(legAccounts, transactions);
    validator.pinAccounts(accountsPass);
    BlockHierarchyJudge judge =
        new BlockHierarchyJudge(
            levels,
            view,
            rules.params(),
            networkId,
            legAccounts,
            accountsPass,
            boundary != null ? boundary.vrf : poolVrfKeyHashSource,
            // The ticked boundary carries the ticked BLS ownership beside the ticked VRF one, so
            // the rule judges against the transition the leg folds into; without a boundary the
            // live source answers, and without a view the rule abstains (b.bls is null).
            boundary != null ? boundary.bls : poolBlsKeyHashSource,
            validationCertStateRequired,
            govStateRequired,
            legCertState,
            gov,
            judgedGeneration(),
            // CON4-4: the same map the leg's own validator gets (see openLeg above), so
            // PoolRetirement epoch bounds bind on the hierarchy path too.
            epochOfSlot != null ? epochOfSlot : retirementEpochOfSlot,
            scriptIntegrityEnforce,
            boundary != null ? boundary.treasury : treasury,
            legHardForkBase,
            legEnactedGovView);
    return new Leg(validator, boundary == null ? 0 : boundary.abstained, null, judge);
  }

  /**
   * An opened leg: its validator, or why it cannot be judged.
   *
   * @param validator the leg's validator; null when {@code unjudgeable} is set
   * @param abstained rule judgements the epoch boundary before the leg kept from being made (see
   *     {@link #boundaryAbstained()})
   * @param unjudgeable non-null when no verdict can be formed for the leg at all
   * @param hierarchies P8: the judge of the leg's Dijkstra transaction hierarchies; null when the
   *     leg carries none
   */
  private record Leg(
      LedgerValidator validator,
      int abstained,
      String unjudgeable,
      BlockHierarchyJudge hierarchies) {}

  /** The views a leg past an unfolded epoch transition is judged against (see {@link #openLeg}). */
  private static final class BoundaryViews {
    RewardAccountView accounts;

    /** Null: resolve the certificate state from the wired source, as for any leg. */
    CertState certState;

    LedgerValidator.TreasuryView treasury;
    LedgerValidator.PoolVrfKeyHashSource vrf;
    LedgerValidator.PoolBlsKeyHashSource bls;
    LedgerValidator.DRepDelegationView drep;
    int abstained;
    String unjudgeable;
  }

  /** The epoch the state behind the wired views has folded into, when that is known. */
  private OptionalLong stateEpoch() {
    if (pinnedEpoch.isPresent()) {
      return pinnedEpoch;
    }
    TickedLedgerView.Source ledger = tickedLedger;
    return ledger == null ? OptionalLong.empty() : OptionalLong.of(ledger.currentEpoch());
  }

  /**
   * Q10: whether the leg starting at {@code firstSlot} is known to be in the epoch the state behind
   * the wired views has folded into. False when nothing says which epoch that is (no slot → epoch
   * map, or no {@link #tickedLedger} and no pinned epoch).
   */
  private boolean legInStateEpoch(long firstSlot) {
    java.util.function.LongUnaryOperator epochs = epochOfSlot;
    OptionalLong held = stateEpoch();
    return epochs != null && held.isPresent() && epochs.applyAsLong(firstSlot) == held.getAsLong();
  }

  /** The RB hard-fork context, with the same epoch qualification for an EB closure. */
  public LedgerValidator.HardForkBase hardForkBaseForSlot(long slot) {
    LedgerValidator.HardForkBase base = hardForkBaseNow();
    return base == null || legInStateEpoch(slot) ? base : base.beforeBoundary();
  }

  /** Withhold roots and guardrails across an unprocessed epoch boundary, as for RBs. */
  public LedgerValidator.EnactedGovView enactedGovViewForSlot(long slot) {
    return legInStateEpoch(slot) ? enactedGovViewNow() : null;
  }

  /** The protocol major of {@code epoch}, from the pinned rules on a pinned validator. */
  private int majorOfEpoch(long epoch) {
    Map<Long, Rules> captured = capturedRules;
    if (captured != null) {
      Rules pinned = captured.get(epoch);
      return pinned != null ? pinned.major() : liveRules().major();
    }
    return rulesForEpoch(epoch).major();
  }

  /**
   * FS-J2: the base views for a leg that starts in an epoch the state has not entered, or null when
   * the leg is in the state's epoch (or nothing says which epoch the state is in: no slot → epoch
   * map, or no {@link #tickedLedger}).
   *
   * <p>Upstream ticks the ledger to the block's slot before it judges the block. bean's ledger
   * state crosses the boundary inside the fold of the first block of the new epoch, so before that
   * fold it still holds the old epoch: the reward balances before the payout, the pools the
   * boundary retires, the old treasury. A withdrawal, in the first block of an epoch, of a reward
   * paid at the boundary was reported as {@code IncompleteWithdrawals} although the chain accepts
   * it; under an enforcing judge that refuses a canonical block.
   *
   * <p><b>With a view of the state after the transition</b> (a synchronous judge on the live state:
   * {@link TickedLedgerView.Source#tickedView} runs the fold's own transition and undoes it), the
   * leg is judged against:
   *
   * <ul>
   *   <li>the reward accounts after the payout, the pool-deposit refunds and the expired
   *       proposal-deposit returns;
   *   <li>the certificate state after the pool reaping and the activation of staged
   *       re-registrations (so a pool the boundary retired registers as a new pool, with a
   *       deposit), and the VRF ownership after them;
   *   <li>the treasury of the new epoch: A14, after the boundary's governance outcome as well (the
   *       enacted treasury withdrawals paid, the deposits of removed proposals whose return account
   *       is not registered taken in), when the view could be run with it ({@link
   *       TickedLedgerView#governanceOutcome}).
   * </ul>
   *
   * It abstains, counted and logged, on what the view does not settle. The amount of a withdrawal
   * from an account the boundary's governance outcome can still credit (the deposit-return account
   * of a pending proposal, the target of a tabled treasury withdrawal) is not judged, and neither
   * is a declared treasury value while any proposal is pending and the view was run without that
   * outcome (see {@link TickedLedgerView}). The amount is left out by handing the validator, as
   * that account's balance, the sum of what the leg's chain-valid transactions withdraw from it
   * (see {@link #saturatingSum}): every withdrawal the chain can hold then passes the amount test,
   * whichever of the two withdrawal rules it is judged under, and the account's registration is
   * still judged.
   *
   * <p><b>Without one</b> (a validator pinned at MONITOR hand-off: the worker judges after the tip
   * has moved; or the transition could not be run), nothing after the transition is known, and the
   * judge abstains on everything that reads it: every withdrawal amount (registration is still
   * judged; the transition creates and removes no account), the treasury value, the VRF ownership
   * rule. A leg that registers a pool whose registration the boundary changes (it retires, or its
   * staged re-registration becomes the active one) is not judged at all: whether that registration
   * pays a deposit, and which VRF key the pool holds, depend on the transition, and the validator
   * cannot leave out one transaction's value conservation.
   *
   * <p><b>In both cases</b> two things stay as the old epoch holds them, because the transition
   * that changes them is not this ledger state's: the governance state (a vote in the leg on an
   * action the boundary removed is accepted; counted) and the DRep delegations, which a boundary
   * changes only when it changes the protocol major (then the withdrawals-delegated rule is left
   * out for the leg; counted).
   */
  private BoundaryViews boundaryViews(
      long firstSlot,
      List<ConwayBlockBody> bodies,
      List<Transaction> transactions,
      List<Transaction> certJudgedTransactions,
      List<List<Transaction>> judgedPerBt,
      Rules rules,
      GovState gov,
      TxLevelProjection levels,
      List<byte[]> certifiedClosure) {
    // CN44: a fork has no epochOfSlot of its own (see retirementEpochOfSlot); one pinned on a
    // handle of the tracker's real transition (pinBoundaryParent) reads the map it was forked from.
    java.util.function.LongUnaryOperator epochs =
        epochOfSlot != null ? epochOfSlot : pinnedEpoch.isPresent() ? retirementEpochOfSlot : null;
    OptionalLong held = stateEpoch();
    if (epochs == null || held.isEmpty() || held.getAsLong() < 0) {
      return null;
    }
    long stateEpoch = held.getAsLong();
    long legEpoch = epochs.applyAsLong(firstSlot);
    if (legEpoch <= stateEpoch) {
      return null;
    }
    // What the leg touches. The withdrawal union is over every decoded transaction, as the account
    // pass builds it; the declared amounts, the votes and the declared treasury values are of the
    // chain-valid transactions only, the ones those rules run on. P8: a Dijkstra transaction
    // hierarchy contributes every level (BlockHierarchyJudge#judgedTransactions), each counted as
    // one transaction here.
    Set<Credential> withdrawing = new LinkedHashSet<>();
    Set<Credential> intervalBound = new LinkedHashSet<>(); // L2: accounts keys 26/27 bind
    Map<Credential, Long> declaredTotals = new LinkedHashMap<>();
    List<TickedLedgerView.VrfQuery> vrfQueries = new ArrayList<>();
    List<TickedLedgerView.BlsQuery> blsQueries = new ArrayList<>();
    int votes = 0;
    int treasuryDeclared = 0;
    int keyWithdrawals = 0;
    int judgedCursor = 0;
    for (ConwayBlockBody body : bodies) {
      for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
        for (Transaction tx : judgedPerBt.get(judgedCursor++)) {
          boolean keyWithdrawal = false;
          for (Transaction.Withdrawal w : tx.withdrawalEntries()) {
            Credential c = Addresses.rewardAccountCredential(w.rewardAccount());
            if (c == null) {
              continue;
            }
            withdrawing.add(c);
            if (bt.valid()) {
              declaredTotals.merge(c, Math.max(0L, w.coin()), BlockValidator::saturatingSum);
              keyWithdrawal |= !c.isScript();
            }
          }
          // P8: the account pass also names a Dijkstra level's direct-deposit accounts
          // (LedgerValidator.openAccountsPass), so they are read with the same state. A decoded
          // transaction carries none.
          for (Transaction.DirectDeposit deposit : tx.directDeposits()) {
            Credential c = Addresses.rewardAccountCredential(deposit.rewardAccount());
            if (c != null) {
              withdrawing.add(c);
            }
          }
          // HC8: and the accounts a Dijkstra account_balance_intervals binds (read, never changed).
          withdrawing.addAll(tx.accountReads());
          intervalBound.addAll(tx.accountReads());
          // ZD126: and the stake credentials its certificates are judged against, which covers()
          // holds the pass to (see LedgerValidator.openAccountsPass). Without these the ticked
          // accounts — and the fallback lookup below — do not cover a stake certificate whose
          // credential neither withdraws nor reads, and the block path refuses the leg with
          // "reward-account state does not cover".
          LedgerValidator.collectStakeCredentials(tx, withdrawing);
          for (Cert cert : tx.certificates().certs()) {
            if (cert instanceof Cert.PoolRegister registration) {
              vrfQueries.add(
                  new TickedLedgerView.VrfQuery(
                      HEX.formatHex(registration.vrfKeyHash()),
                      HEX.formatHex(registration.poolId())));
              TickedLedgerView.blsQueryFor(registration).ifPresent(blsQueries::add);
            }
          }
          if (bt.valid()) {
            votes += tx.governance().votes().isEmpty() ? 0 : 1;
            treasuryDeclared += tx.currentTreasuryValuePresent() ? 1 : 0;
            keyWithdrawals += keyWithdrawal ? 1 : 0;
          }
        }
      }
    }
    Set<Credential> certCredentials = CertStateSource.credentialsFor(transactions);
    Set<String> poolIds = CertStateSource.poolIdsFor(certJudgedTransactions);

    BoundaryViews b = new BoundaryViews();
    List<String> notJudged = new ArrayList<>();
    TickedLedgerView.Source ledger = pinnedEpoch.isPresent() ? null : tickedLedger;
    long tickStarted = System.nanoTime();
    TickedLedgerView ticked =
        ledger == null
            ? null
            : ledger
                .tickedView(
                    new TickedLedgerView.Request(
                        firstSlot,
                        Era.forProtocolMajor(rules.major())
                            .filter(e -> e == Era.DIJKSTRA)
                            .isPresent(),
                        withdrawing,
                        certCredentials,
                        poolIds,
                        vrfQueries,
                        blsQueries,
                        certifiedClosure))
                .filter(t -> t.epoch() == legEpoch)
                .orElse(null);
    if (ledger != null) {
      // Once per boundary a synchronous judge crosses: says which state the leg was judged
      // against, and what the second run of the transition cost.
      LOG.log(
          System.Logger.Level.INFO,
          "ledger judge: the leg at slot "
              + firstSlot
              + " starts epoch "
              + legEpoch
              + " and the ledger state is in epoch "
              + stateEpoch
              + ": "
              + (ticked != null
                  ? "judged against the state after the epoch transition (the fold's own"
                      + " transition, run and undone in "
                      + (System.nanoTime() - tickStarted) / 1_000_000
                      + " ms; "
                      + withdrawing.size()
                      + " reward account(s) and "
                      + poolIds.size()
                      + " pool(s) read from it)"
                  : "the state after the epoch transition could not be shown; what reads it is"
                      + " not judged"));
    }
    Map<Credential, Long> balances;
    RewardAccountView.Accounts base;
    Set<Credential> amountUnknown;
    // D12: on a pinned validator, the handle on the real transition the tracker folded (if it has
    // by now, and still pins it). It is the transition of exactly this leg's parent, so the
    // balances after it are the pinned ones plus its credits.
    BoundaryViewHandle handle = null;
    // Q8: not with a certified closure to show: a handle pinned by a closure-less fold of a
    // sibling holds balances without that closure's effects, so the leg abstains instead.
    if (ticked == null
        && pinnedEpoch.isPresent()
        && legEpoch == stateEpoch + 1
        && certifiedClosure.isEmpty()) {
      TickedLedgerView.Source source = boundaryViewSource;
      if (source != null && pinnedParent != null) {
        handle =
            source
                .boundaryView(legEpoch, pinnedParent)
                .filter(h -> h.fromEpoch() == stateEpoch)
                .orElse(null);
      }
    }
    if (ticked != null) {
      base = ticked.accounts();
      amountUnknown = new LinkedHashSet<>();
      boolean treasurySettled = true;
      if (ticked.governanceInputs()) {
        if (ticked.governanceOutcome() && judgeGovernanceCreditedAccounts) {
          // Q6 (default off): the view ran the transition with the governance outcome the fold
          // will take (A14), so the returned proposal deposits and the enacted treasury
          // withdrawals are already in the balances it shows. No account is left unjudged for
          // being one an enactment can still credit; the amounts are judged exactly.
          Set<Credential> creditable = new LinkedHashSet<>(ticked.governancePendingAccounts());
          if (gov != null) {
            for (Governance.ProposalProcedure proposal : gov.tabledProposals().values()) {
              addCredential(creditable, proposal.rewardAccount());
              if (proposal.action() instanceof Governance.GovAction.TreasuryWithdrawals paid) {
                for (byte[] target : paid.rewardAccounts()) {
                  addCredential(creditable, target);
                }
              }
            }
          }
          creditable.retainAll(withdrawing);
          governanceCreditedJudged.addAndGet(creditable.size());
        } else {
          amountUnknown.addAll(ticked.governancePendingAccounts());
          if (gov == null) {
            // The targets of the tabled treasury withdrawals cannot be read: any account may be
            // one.
            amountUnknown.addAll(withdrawing);
            treasurySettled = false;
          } else {
            for (Governance.ProposalProcedure proposal : gov.tabledProposals().values()) {
              addCredential(amountUnknown, proposal.rewardAccount());
              if (proposal.action() instanceof Governance.GovAction.TreasuryWithdrawals paid) {
                for (byte[] target : paid.rewardAccounts()) {
                  addCredential(amountUnknown, target);
                }
              }
            }
            treasurySettled =
                ticked.governancePendingAccounts().isEmpty() && gov.tabledProposals().isEmpty();
          }
        }
        // A14: the view ran the transition with the governance outcome the fold will take, so its
        // treasury is the one the boundary leaves, whatever is pending.
        treasurySettled |= ticked.governanceOutcome();
      }
      b.certState = ticked.certState();
      long epoch = ticked.epoch();
      OptionalLong settled = treasurySettled ? ticked.treasury() : OptionalLong.empty();
      b.treasury =
          treasury == null ? null : asked -> asked == epoch ? settled : OptionalLong.empty();
      if (treasury != null && !treasurySettled && treasuryDeclared > 0) {
        b.abstained += treasuryDeclared;
        notJudged.add(
            treasuryDeclared
                + " declared treasury value(s) (a proposal is pending, what the boundary enacts"
                + " moves the treasury, and the view could not be run with that outcome)");
      }
      Map<TickedLedgerView.VrfQuery, Optional<String>> owners = ticked.vrfOwners();
      b.vrf =
          poolVrfKeyHashSource == null
              ? null
              : (vrfHex, poolIdHex) ->
                  owners.getOrDefault(
                      new TickedLedgerView.VrfQuery(vrfHex, poolIdHex), Optional.empty());
      Map<TickedLedgerView.BlsQuery, Optional<String>> blsOwners = ticked.blsOwners();
      b.bls =
          poolBlsKeyHashSource == null
              ? null
              : (blsHex, poolIdHex) ->
                  blsOwners.getOrDefault(
                      new TickedLedgerView.BlsQuery(blsHex, poolIdHex), Optional.empty());
    } else {
      Set<String> changed =
          pinnedEpoch.isPresent()
              ? (legEpoch == stateEpoch + 1 ? pinnedChangedPools : null)
              : ledger != null ? ledger.poolsChangedAtBoundary(legEpoch) : null;
      if (!poolIds.isEmpty() && (changed == null || !Collections.disjoint(changed, poolIds))) {
        b.unjudgeable =
            "the leg at slot "
                + firstSlot
                + " starts in epoch "
                + legEpoch
                + ", the state it would be judged against is in epoch "
                + stateEpoch
                + " and cannot be shown after the transition, and the leg registers a pool whose"
                + " registration that transition changes (it retires, or its staged re-registration"
                + " becomes the active one): whether the registration pays a deposit, and which VRF"
                + " key the pool holds, are not known";
        noteUnjudgeable(b.unjudgeable);
        return b;
      }
      base =
          rewardAccounts == null || withdrawing.isEmpty()
              ? null
              : rewardAccounts.lookup(withdrawing);
      Optional<RewardAccountView.Accounts> viewed =
          handle != null && base != null ? handle.after(base) : Optional.empty();
      if (viewed.isPresent()) {
        // D12: every withdrawal amount of the leg is judged: the balance after the transition is
        // known exactly, so nothing stands in for it. (An overflowing sum is no view: abstain.)
        base = viewed.get();
        amountUnknown = Set.of();
        boundaryViewJudged.addAndGet(declaredTotals.size());
        LOG.log(
            System.Logger.Level.INFO,
            "ledger judge: the leg at slot "
                + firstSlot
                + " starts epoch "
                + legEpoch
                + ", judged against the reward balances the tracker's own transition left (handed"
                + " by reference; "
                + declaredTotals.size()
                + " withdrawn account(s))");
      } else {
        amountUnknown = withdrawing;
      }
      // The wired treasury holds another epoch and answers empty for this one on its own; said
      // here so that this does not rest on the wired view's manners.
      b.treasury = treasury == null ? null : asked -> OptionalLong.empty();
      if (treasury != null && treasuryDeclared > 0) {
        b.abstained += treasuryDeclared;
        notJudged.add(treasuryDeclared + " declared treasury value(s)");
      }
      b.vrf = null;
      if (poolVrfKeyHashSource != null && !vrfQueries.isEmpty()) {
        b.abstained += vrfQueries.size();
        notJudged.add(vrfQueries.size() + " pool VRF key ownership check(s)");
      }
      b.bls = null;
      if (poolBlsKeyHashSource != null && !blsQueries.isEmpty()) {
        b.abstained += blsQueries.size();
        notJudged.add(blsQueries.size() + " pool BLS key ownership check(s)");
      }
    }
    if (base == null) {
      b.accounts = rewardAccounts;
    } else {
      balances = new HashMap<>(base.registeredBalances());
      int amounts = 0;
      for (Map.Entry<Credential, Long> declared : declaredTotals.entrySet()) {
        Credential c = declared.getKey();
        if (amountUnknown.contains(c) && balances.containsKey(c)) {
          balances.put(c, declared.getValue());
          amounts++;
        }
      }
      // L2: an interval-bound account whose amount this leg cannot know is judged on neither its
      // pre-payout balance nor a stand-in: its bound is not judged (membership still is).
      Set<Credential> intervalUnknown = new LinkedHashSet<>(intervalBound);
      intervalUnknown.retainAll(amountUnknown);
      intervalUnknown.retainAll(balances.keySet());
      b.accounts =
          fixedAccounts(
              new RewardAccountView.Accounts(
                  base.queried(), balances, base.version(), intervalUnknown));
      if (!intervalUnknown.isEmpty()) {
        b.abstained += intervalUnknown.size();
        notJudged.add(
            intervalUnknown.size()
                + " account_balance_intervals bound(s) (the account's balance after the boundary"
                + " is not in the state judged against)");
      }
      if (amounts > 0) {
        b.abstained += amounts;
        notJudged.add(
            amounts
                + " withdrawal amount(s)"
                + (ticked != null
                    ? " (the account can still be credited by what the boundary enacts: a returned"
                        + " proposal deposit or a treasury withdrawal)"
                    : " (the reward payout of the boundary is not in the state judged against)"));
      }
    }
    b.drep = drepDelegations;
    if (drepDelegations != null && majorOfEpoch(stateEpoch) != rules.major()) {
      b.drep = null;
      if (keyWithdrawals > 0) {
        b.abstained += keyWithdrawals;
        notJudged.add(
            keyWithdrawals
                + " withdrawals-delegated check(s) (the boundary changes the protocol major, and"
                + " with it the DRep delegations)");
      }
    }
    if (gov != null && votes > 0) {
      b.abstained += votes;
      notJudged.add(
          votes
              + " transaction(s) with votes (an action the boundary removed still reads as"
              + " tabled)");
    }
    if (b.abstained > 0) {
      boundaryAbstained.addAndGet(b.abstained);
      LOG.log(
          System.Logger.Level.WARNING,
          BOUNDARY_ABSTAINED
              + " "
              + b.abstained
              + " in the leg at slot "
              + firstSlot
              + ", the first leg of epoch "
              + legEpoch
              + " judged before the fold has crossed into it (state in epoch "
              + stateEpoch
              + (ticked != null ? ", judged against the state after the transition" : "")
              + "): "
              + String.join("; ", notJudged)
              + ". Not judged, not a divergence.");
    }
    return b;
  }

  /**
   * FS-J2: the balance that stands in for one a judge cannot know (see {@link #boundaryViews}): the
   * sum of what the leg's chain-valid transactions withdraw from the account, built with this as
   * the merge function.
   *
   * <p>Why the sum and not the first amount. In the account overlay this judge runs on ({@code
   * RewardAccountView.Overlay}) no transaction credits a reward account, so along a chain the
   * network accepted the true balance only falls, and each withdrawal either takes all of what is
   * left (the drain rule) or at most what is left (Dijkstra's rule for a transaction outside the
   * legacy Plutus mode, {@code LedgerValidator.withdrawalRule}). After a drain every later
   * withdrawal from the account is zero, so the sum from any point on is exactly what a drain at
   * that point must take; and a withdrawal under the other rule never exceeds the sum from its own
   * point on. Standing in the sum therefore passes every sequence the chain can hold, under either
   * rule and under either overlay arithmetic (emptied, or reduced by the amount). The first amount
   * alone does not: two partial withdrawals from one account in one leg would leave the second
   * judged against zero.
   *
   * <p>Saturates instead of wrapping, and ignores an amount of 2^63 or more (it reads negative): no
   * balance can hold it, and the transaction that declares it fails value conservation.
   */
  private static long saturatingSum(long total, long coin) {
    if (coin <= 0) {
      return total;
    }
    long sum = total + coin;
    return sum < total ? Long.MAX_VALUE : sum;
  }

  private static void addCredential(Set<Credential> into, byte[] rewardAccount) {
    Credential c = Addresses.rewardAccountCredential(rewardAccount);
    if (c != null) {
      into.add(c);
    }
  }

  private void noteUnjudgeable(String why) {
    LOG.log(System.Logger.Level.WARNING, "⚠ ledger judge: NOT JUDGED: " + why);
  }

  /**
   * A reward-account view that answers from one resolved batch. A credential outside the batch is
   * not covered, which the withdrawal rule reports loudly rather than reading as unregistered.
   */
  private static RewardAccountView fixedAccounts(RewardAccountView.Accounts resolved) {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        Set<Credential> queried = new LinkedHashSet<>();
        Map<Credential, Long> registered = new HashMap<>();
        Set<Credential> unknown = new LinkedHashSet<>();
        for (Credential c : credentials) {
          if (c != null && resolved.covers(c)) {
            queried.add(c);
            if (resolved.isRegistered(c)) {
              registered.put(c, resolved.balanceOf(c));
            }
            if (!resolved.balanceKnown(c)) {
              unknown.add(c); // L2
            }
          }
        }
        return new Accounts(queried, registered, resolved.version(), unknown);
      }

      @Override
      public long accountsVersion() {
        return resolved.version();
      }
    };
  }

  /** Close a leg opened by {@link #openLeg}: end its account pass and fold its monitor counters. */
  private void closeLeg(LedgerValidator validator) {
    // The validator is leg-local, so nothing outlives the pass; pairing the bracket anyway keeps
    // that a property of the code rather than of who happens to call it.
    validator.endAccountsPass();
    absorbMonitored(validator);
  }

  /**
   * How many leading blocks of a branch whose block slots are {@code slots} lie in the epoch of the
   * FIRST block: the length of the leg that can be judged against the state at the branch's parent.
   *
   * <p>The epoch transition is applied by the fold of the first block of the new epoch (reward
   * payout, snapshot rotation, enactment, pool reaping). A per-block overlay cannot supply it, so a
   * block past the first epoch boundary of a branch cannot be judged until the blocks before it
   * have been folded. A caller that enforces judges the leading leg, folds it, and judges the next
   * leg against the real state; a monitor caller that already adopted the branch counts the rest as
   * not judged. The first block of a leg is judged as the follower judges a single block, whatever
   * the epoch of the tip before it.
   *
   * @return the whole length when no slot → epoch map is wired (nothing is known about epochs)
   */
  int epochLegLength(long[] slots) {
    if (epochOfSlot == null || slots.length < 2) {
      return slots.length;
    }
    long epoch = epochOfSlot.applyAsLong(slots[0]);
    int n = 1;
    while (n < slots.length && epochOfSlot.applyAsLong(slots[n]) == epoch) {
      n++;
    }
    return n;
  }

  private int epochLegLength(List<BranchBlock> branch) {
    if (epochOfSlot == null || branch.size() < 2) {
      return branch.size();
    }
    long epoch = epochOfSlot.applyAsLong(branch.get(0).slot());
    int n = 1;
    while (n < branch.size() && epochOfSlot.applyAsLong(branch.get(n).slot()) == epoch) {
      n++;
    }
    return n;
  }

  /**
   * One block of an ordered candidate branch: the slot it claims and its decoded body.
   *
   * @param hash the block's header hash, for the WS64 rejection forensics line — {@code null} for
   *     every pre-WS64 caller (the 2-argument constructor below), which has no hash in scope
   * @param leios what the block's header says about Endorser Blocks ({@link BranchClosures.Link}),
   *     which the judge of a fork below the tip needs to fold a certified closure — {@code null}
   *     for a block that is not Dijkstra and for every caller that does not judge closures
   * @param closureOnly a certified Endorser Block closure shown as a block at its announce slot
   *     ({@link AnchoredBranchLedger} expands it for the fork judge): its transactions are judged
   *     with closure context — never against the ranking block's block-level caps (upstream's
   *     Dijkstra BBODY only measures {@code txSeqBlockBodyL}). False for every ranking block.
   */
  public record BranchBlock(
      long slot,
      byte[] hash,
      ConwayBlockBody body,
      BranchClosures.Link leios,
      boolean closureOnly) {
    /** A block with no Leios header facts: every Conway block, and every caller before P10. */
    public BranchBlock(long slot, byte[] hash, ConwayBlockBody body) {
      this(slot, hash, body, null, false);
    }

    /** As the 3-argument constructor, with no hash (every pre-WS64 caller). */
    public BranchBlock(long slot, ConwayBlockBody body) {
      this(slot, null, body, null, false);
    }

    /** A block with Leios header facts, but no closure: every ranking block on every path. */
    public BranchBlock(long slot, byte[] hash, ConwayBlockBody body, BranchClosures.Link leios) {
      this(slot, hash, body, leios, false);
    }

    /**
     * A certified Endorser Block closure shown as its certifying block at the announce slot, for
     * the fork judge to re-judge ({@link AnchoredBranchLedger}): closure context, no block caps.
     */
    public static BranchBlock closureLeg(
        long announceSlot, byte[] certifyingHash, ConwayBlockBody judgedClosure) {
      return new BranchBlock(announceSlot, certifyingHash, judgedClosure, null, true);
    }
  }

  /**
   * The phase-1 divergences across an ordered candidate {@code branch} (oldest first), judged
   * against the state supplied as {@code ancestorView} and threaded block by block (A1).
   *
   * <p>Each entry is prefixed with the block's slot, so a caller can tell a valid prefix from the
   * suffix that broke. Empty means bean's phase-1 agrees with every block in the branch.
   *
   * <p><b>{@code ancestorView} must be the UTxO state at the branch's common ancestor.</b> This
   * method cannot check that and does not try: passing the live tip's view for a branch that forks
   * below the tip judges the candidate against state it never descended from, which is worse than
   * not judging it at all. The only caller that may pass the live view is one that has established
   * the ancestor IS the live tip (a forward extension).
   */
  public List<String> branchDivergences(
      Map<Transaction.Input, UtxoEntry> ancestorView, List<BranchBlock> branch) {
    // ONE overlay for the whole leg: block i's accepted transactions land in it, so block i+1
    // resolves inputs block i created and cannot re-spend what block i consumed. A per-block
    // overlay would false-reject every cross-block dependency in the candidate. The same goes for
    // the other state block i leaves behind: see openLeg.
    OverlayUtxoMap threaded = OverlayUtxoMap.forBlockValidation(ancestorView);
    int legLength = epochLegLength(branch);
    if (legLength < branch.size()) {
      // Never drop a check silently: a block past an epoch boundary cannot be judged against the
      // state at the branch's parent (see epochLegLength).
      throw new IllegalArgumentException(
          "branch crosses an epoch boundary after "
              + legLength
              + " of "
              + branch.size()
              + " block(s); judge it leg by leg (epochLegLength)");
    }
    List<String> all = new ArrayList<>();
    if (branch.isEmpty()) {
      return all;
    }
    Leg leg = openLeg(threaded, branch.get(0).slot(), bodiesOf(branch, legLength));
    if (leg.unjudgeable() != null) {
      throw new IllegalStateException("branch cannot be judged: " + leg.unjudgeable());
    }
    LedgerValidator validator = leg.validator();
    try {
      for (BranchBlock b : branch) {
        for (String d :
            divergencesInAccountsPass(validator, leg.hierarchies(), b.body(), b.slot(), false)) {
          all.add(where(b) + ": " + d);
        }
      }
    } finally {
      closeLeg(validator);
    }
    return all;
  }

  private static List<ConwayBlockBody> bodiesOf(List<BranchBlock> branch, int count) {
    List<ConwayBlockBody> bodies = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      bodies.add(branch.get(i).body());
    }
    return bodies;
  }

  /**
   * As {@link #branchDivergences}, judged against this validator's own live view — valid ONLY for a
   * branch whose common ancestor is the current tip (a forward extension), where the live view and
   * the ancestor view are the same state. The caller establishes that; this method cannot.
   */
  public List<String> branchDivergencesFromLiveTip(List<BranchBlock> branch) {
    return branchDivergences(liveView, branch);
  }

  /**
   * A branch's phase-1 AND phase-2 divergences, kept apart because their postures differ ({@code
   * enforce} vs {@link #phase2Enforce}). Each entry is prefixed with its block's slot.
   *
   * @param pastBoundary trailing blocks not judged: those past the first epoch boundary inside the
   *     branch (FS-J1), or the whole branch when {@code unjudgeable} is set
   * @param boundaryAbstained FS-J2: rule judgements left out for the leg because it is the first
   *     leg of an epoch the judged-against state has not entered ({@link
   *     BlockValidator#boundaryAbstained()})
   * @param unjudgeable FS-J2: non-null when no verdict could be formed for the leg at all (a judge
   *     without a view of the state after the transition, on a leg that registers a pool whose
   *     registration the transition changes); the text says why. The lists are then empty and are
   *     not a verdict
   */
  public record BranchJudgement(
      List<String> phase1,
      List<String> phase2,
      int pastBoundary,
      int boundaryAbstained,
      String unjudgeable) {
    public BranchJudgement {
      phase1 = List.copyOf(phase1);
      phase2 = List.copyOf(phase2);
    }

    /** A judgement that left no block unjudged for lying past an epoch boundary. */
    public BranchJudgement(List<String> phase1, List<String> phase2) {
      this(phase1, phase2, 0);
    }

    /**
     * A judgement with {@code pastBoundary} trailing blocks unjudged, no rule judgement left out
     * for an epoch boundary before its leg (FS-J2, {@link BlockValidator#boundaryAbstained()}), and
     * a leg that could be judged.
     */
    public BranchJudgement(List<String> phase1, List<String> phase2, int pastBoundary) {
      this(phase1, phase2, pastBoundary, 0, null);
    }

    public boolean clean() {
      return phase1.isEmpty() && phase2.isEmpty();
    }
  }

  /**
   * WS64 item 1: a branch divergence/rejection entry's location prefix — the slot, plus the block
   * hash when {@link BranchBlock} carries one (every WS64-aware caller; {@code null} for the
   * pre-WS64 2-argument {@link BranchBlock} constructor, preserving their exact prefix).
   */
  private static String where(BranchBlock b) {
    return "slot " + b.slot() + (b.hash() == null ? "" : " block=" + HEX.formatHex(b.hash()));
  }

  /**
   * As {@link #branchDivergences}, and also recomputes phase-2 (F-P2MULTI). Phase-2 for block
   * {@code i} is judged against the threaded view <em>before</em> block {@code i} is applied, which
   * is the UTxO its scripts spend from. The same caveat applies: {@code ancestorView} must be the
   * state at the branch's common ancestor.
   */
  public BranchJudgement judgeBranch(
      Map<Transaction.Input, UtxoEntry> ancestorView, List<BranchBlock> branch) {
    return judgeBranch(ancestorView, branch, null);
  }

  /**
   * As {@link #judgeBranch(Map, List)}. A null {@code timing} runs the untimed loop. A recorder
   * samples phase-2 then phase-1 per block and does not change the judgement lists.
   */
  BranchJudgement judgeBranch(
      Map<Transaction.Input, UtxoEntry> ancestorView,
      List<BranchBlock> branch,
      MultiPeerGateTiming timing) {
    return judgeLeg(ancestorView, branch, null, null, timing).judgement();
  }

  /** As {@link #judgeBranch}, against the live view — forward extensions only. */
  public BranchJudgement judgeBranchFromLiveTip(List<BranchBlock> branch) {
    return judgeBranch(liveView, branch, null);
  }

  /**
   * As {@link #judgeBranchFromLiveTip(List)}, recording into {@code timing} when it is non-null.
   */
  BranchJudgement judgeBranchFromLiveTip(List<BranchBlock> branch, MultiPeerGateTiming timing) {
    return judgeBranch(liveView, branch, timing);
  }

  /**
   * X20: as {@link #judgeBranchFromLiveTip(List, MultiPeerGateTiming)}, with the Endorser Block
   * closures the chunk's blocks certify ({@link BranchClosures#forward}): {@code closures.get(i)}
   * is folded before block {@code i} is judged. Null judges ranking blocks alone, exactly as the
   * two-argument form.
   */
  BranchJudgement judgeBranchFromLiveTip(
      List<BranchBlock> branch,
      List<BranchClosures.Certified> closures,
      MultiPeerGateTiming timing) {
    return judgeLeg(liveView, branch, closures, null, timing).judgement();
  }

  /**
   * WS57 L2a: a judgement that stops early once {@code branch}'s pin goes stale. {@code
   * judgeBranch}/{@code judgeBranchFromLiveTip} check staleness once, before the whole chunk is
   * judged; an async MONITOR chunk can be up to a quarter of the network's k blocks, and judging it
   * takes real time, so a flush can move the settled frontier past the pin WHILE this loop runs.
   * From that point on, a lazy reward/cert-history lookup this validator makes silently falls
   * through to whatever the moved settled store now answers — the wrong state, with no exception to
   * catch it by. Re-checking {@code staleBeforeBlock} before EVERY block (not just once) bounds the
   * exposure to at most one block's worth of state movement: the moment it reports stale, judging
   * stops and every remaining block is left unjudged (the caller counts it {@link
   * MultiPeerBranchLedgerGate#MONITOR_STALE}, not a divergence). Blocks already threaded are
   * unaffected — the pin was still fresh when each of them read it.
   */
  record StaleAwareJudgement(BranchJudgement judgement, int blocksJudged) {}

  StaleAwareJudgement judgeBranchFromLiveTip(
      List<BranchBlock> branch, BooleanSupplier staleBeforeBlock, MultiPeerGateTiming timing) {
    return judgeLeg(liveView, branch, null, staleBeforeBlock, timing);
  }

  /**
   * X20: as above, with the closures of {@link #judgeBranchFromLiveTip(List, List,
   * MultiPeerGateTiming)}.
   */
  StaleAwareJudgement judgeBranchFromLiveTip(
      List<BranchBlock> branch,
      List<BranchClosures.Certified> closures,
      BooleanSupplier staleBeforeBlock,
      MultiPeerGateTiming timing) {
    return judgeLeg(liveView, branch, closures, staleBeforeBlock, timing);
  }

  /**
   * Judge the LEADING LEG of {@code branch} (see {@link #epochLegLength}) against {@code
   * ancestorView}, block {@code i+1} against the state block {@code i} left behind for every piece
   * of state the validator reads (see {@link #openLeg}). The blocks after the first epoch boundary
   * are not judged and are reported in {@link BranchJudgement#pastBoundary}: their state needs the
   * epoch transition, which only the fold of the blocks before them can supply. Phase-2 reads the
   * UTxO and the epoch's parameters only (Phase2Validator.evaluateScripts takes the transaction,
   * its witnesses, the parameters, the UTxO view, the slot clock and the major), so threading the
   * UTxO is all it needs.
   *
   * <p><b>Endorser Block closures</b> (X20). With {@code closures} ({@link
   * BranchClosures#forward}), a block that certifies an Endorser Block is two steps, as adopting it
   * is (ouroboros-consensus {@code 7db3f7c02b} {@code Forker.hs:596-664}: the closure onto the
   * parent's state, then the block onto the state after it). The closure's transactions are judged
   * at the announce slot, as the voters judge them ({@code LeiosVoting.hs:436-477, 514}), and the
   * closure is then folded into the threaded UTxO by the diff the adopting fold applies ({@link
   * BranchClosures#foldInto}). It is judged in the leg's validator, so its account, certificate and
   * governance effects carry to the blocks after it. One exception: the closure of the first block,
   * when its announce slot lies in the epoch before that block ({@link
   * BranchClosures#announcedInEpochBefore}). It was voted on in that epoch and is applied on the
   * parent's state, before the epoch transition the block's fold makes, so it is judged as a leg of
   * its own in that epoch, before the block's leg is opened. Null {@code closures} is the walk of
   * ranking blocks alone, operation for operation.
   *
   * <p>The closure's UTxO effect reaches the block's leg through the threaded UTxO; for the first
   * block's closure judged on its own, its account, certificate and treasury effects reach the
   * leg's views too (Q8: the ticked view applies the closure before the transition, as the fold
   * does). When the view cannot resolve a fact only the adopting fold supplies (the forfeited
   * collateral fee of a phase-2-invalid closure entry), or the validator is pinned (the D12 handle
   * is not used with a closure to show), the leg gets no view and abstains. The views of a closure
   * judged inside the leg, and of the blocks after the first, are our tip's, or derived from them
   * across the boundary ({@link #boundaryViews}), and hold none of a later closure's registrations,
   * drains, certificates or governance effects. So a synchronous judge does not judge past that
   * first block. The executor and the settled catch-up stage cut the chunk after it ({@link
   * MultiPeerBranchLedgerGate#judgeablePrefix(List)}), a direct ENFORCE call of a longer chunk is
   * refused as unavailable ({@link #firstClosureAlone}), and the blocks after it are judged next
   * round on the state its adoption leaves. The certifying block's own body is still judged on
   * those views; on the prototype's wire it carries no transactions ({@code Forker.hs:605-606}).
   * <b>Limitation, MONITOR only:</b> the asynchronous worker and a direct MONITOR call judge an
   * adopted chunk past that block on those views, so a transaction after it that depends on a
   * non-UTxO effect of the closure can be counted as a divergence ENFORCE would not refuse.
   */
  private StaleAwareJudgement judgeLeg(
      Map<Transaction.Input, UtxoEntry> ancestorView,
      List<BranchBlock> branch,
      List<BranchClosures.Certified> closures,
      BooleanSupplier staleBeforeBlock,
      MultiPeerGateTiming timing) {
    OverlayUtxoMap threaded = OverlayUtxoMap.forBlockValidation(ancestorView);
    List<String> phase1 = new ArrayList<>();
    List<String> phase2 = new ArrayList<>();
    int legLength = epochLegLength(branch);
    int judgedCount = 0;
    int abstained = 0;
    String unjudgeable = null;
    LedgerValidator validator = null;
    BlockHierarchyJudge hierarchies = null;
    try {
      walk:
      for (int i = 0; i < legLength; i++) {
        BranchBlock b = branch.get(i);
        if (staleBeforeBlock != null && staleBeforeBlock.getAsBoolean()) {
          break;
        }
        for (LegStep step : stepsOf(branch, closures, i)) {
          BranchBlock s = step.shown();
          boolean closure = step.fold() != null;
          int redeemers = timing != null ? redeemerCount(s.body()) : 0;
          long phase2Start = timing != null ? System.nanoTime() : 0L;
          PreDecodedHierarchy[] preDecoded =
              new PreDecodedHierarchy[s.body().transactions().size()];
          LedgerValidator.PrevalidatedPhase2[] prevalidated =
              new LedgerValidator.PrevalidatedPhase2[s.body().transactions().size()];
          for (String d :
              phase2DivergencesOver(threaded, s.slot(), s.body(), preDecoded, prevalidated)) {
            phase2.add(where(s) + ": " + d);
          }
          long phase2Nanos = timing != null ? System.nanoTime() - phase2Start : 0L;
          long phase1Start = timing != null ? System.nanoTime() : 0L;
          if (step.alone()) {
            // X20: a leg of its own, in the epoch of its announce slot (see above).
            for (String d :
                divergencesOver(threaded, s.slot(), s.body(), closure, preDecoded, prevalidated)) {
              phase1.add(where(s) + ": " + d);
            }
          } else {
            if (validator == null) {
              // Opened at the first block actually judged, after the staleness check above, so a
              // pin that has gone stale is never read to build the leg.
              Leg leg =
                  openLeg(
                      threaded,
                      b.slot(),
                      legBodies(branch, legLength, closures),
                      aloneClosureEntries(branch, closures));
              if (leg.unjudgeable() != null) {
                // FS-J2: no verdict can be formed for this leg. Nothing of it counts as judged,
                // the phase-2 result of its first block included.
                unjudgeable = leg.unjudgeable();
                phase1.clear(); // AD4: alone-closure steps may have added to it
                phase2.clear();
                break walk;
              }
              validator = leg.validator();
              abstained = leg.abstained();
              hierarchies = leg.hierarchies();
            }
            for (String d :
                divergencesInAccountsPass(
                    validator,
                    hierarchies,
                    s.body(),
                    s.slot(),
                    closure,
                    preDecoded,
                    prevalidated)) {
              phase1.add(where(s) + ": " + d);
            }
          }
          if (step.fold() != null) {
            BranchClosures.foldInto(threaded, step.fold());
          }
          if (timing != null) {
            long phase1Nanos = System.nanoTime() - phase1Start;
            timing.recordBlock(s.slot(), redeemers, phase1Nanos, phase2Nanos);
          }
        }
        judgedCount++;
      }
    } finally {
      if (validator != null) {
        closeLeg(validator);
      }
    }
    if (unjudgeable != null) {
      return unjudgeableJudgement(phase1, phase2, branch.size(), unjudgeable);
    }
    // C5-PP: a divergence that would refuse, found under parameters that may not be the chain's,
    // is not a verdict on the block: the leg is unjudged (the gate holds it), never refused as
    // invalid. A clean leg passes whatever the parameters: it broke no rule under them.
    boolean refusable = !phase1.isEmpty() || (phase2Enforce && !phase2.isEmpty());
    String uncertain =
        refusable && !branch.isEmpty() ? legParamsUncertainty(branch.get(0).slot()) : null;
    if (uncertain != null) {
      paramsUncertainUnjudged.increment();
      String first = !phase1.isEmpty() ? phase1.get(0) : "phase-2 " + phase2.get(0);
      String why =
          "the protocol parameters this leg would be judged under may not be the chain's ("
              + uncertain
              + "); "
              + (phase1.size() + phase2.size())
              + " divergence(s) under them are not a verdict, the first: "
              + first;
      return new StaleAwareJudgement(
          new BranchJudgement(new ArrayList<>(), new ArrayList<>(), branch.size(), 0, why), 0);
    }
    return new StaleAwareJudgement(
        new BranchJudgement(phase1, phase2, branch.size() - legLength, abstained, null),
        judgedCount);
  }

  /**
   * AD4: the judgement of a leg no verdict can be formed for. The {@link BranchJudgement} contract
   * is that the lists are then empty: divergences collected before the leg opened (an alone-closure
   * step) are not a verdict, and carrying them beside {@code unjudgeable} would flip the gate from
   * hold to refused-with-divergences. Clears the caller's lists too.
   */
  static StaleAwareJudgement unjudgeableJudgement(
      List<String> phase1, List<String> phase2, int branchSize, String unjudgeable) {
    phase1.clear();
    phase2.clear();
    return new StaleAwareJudgement(
        new BranchJudgement(phase1, phase2, branchSize, 0, unjudgeable), 0);
  }

  /**
   * X20: one step of judging a leg's block (see {@link #judgeLeg}).
   *
   * @param shown what is judged: the block, or the judged transactions of its closure as a block at
   *     the announce slot (named by the certifying block's hash in a divergence line)
   * @param alone the closure is judged as a leg of its own, in the epoch before the leg's
   * @param fold the closure entries folded into the threaded state after the step; null for the
   *     block itself
   */
  private record LegStep(BranchBlock shown, boolean alone, List<byte[]> fold) {}

  /** X20: block {@code i}'s steps: its folded closure, when it has one, then the block. */
  private List<LegStep> stepsOf(
      List<BranchBlock> branch, List<BranchClosures.Certified> closures, int i) {
    BranchBlock block = branch.get(i);
    LegStep blockStep = new LegStep(block, false, null);
    BranchClosures.Certified closure = closureOf(closures, i);
    if (closure == null) {
      if (block.closureOnly()) {
        // A closure-only leg re-judged as a singleton branch (the fork path replays each
        // AnchoredBranchLedger leg through judgeBranchFromLiveTip without its Certified): judge
        // the closure's transactions with closure context — the ranking block's block-level caps
        // (reference-script cap, block ex-units) never apply to an Endorser Block's transactions
        // (upstream measures txSeqBlockBodyL only). The empty fold applies nothing: the leg's
        // fold already ran when the leg was expanded.
        return List.of(new LegStep(block, false, List.of()));
      }
      return List.of(blockStep);
    }
    BranchBlock shown =
        new BranchBlock(closure.eb().announceSlot(), block.hash(), closure.judged());
    return List.of(
        new LegStep(shown, closureAlone(closure, block, i), closure.toApply()), blockStep);
  }

  /** The closure folded before block {@code i}: null when it has none, or nothing to apply. */
  private static BranchClosures.Certified closureOf(
      List<BranchClosures.Certified> closures, int i) {
    if (closures == null || i >= closures.size()) {
      return null;
    }
    BranchClosures.Certified closure = closures.get(i);
    return closure == null || closure.toApply().isEmpty() ? null : closure;
  }

  /** The first block's closure, announced in the epoch before the block (see {@link #judgeLeg}). */
  private boolean closureAlone(BranchClosures.Certified closure, BranchBlock block, int i) {
    return i == 0
        && BranchClosures.announcedInEpochBefore(
            closure.eb().announceSlot(), block.slot(), epochOfSlot);
  }

  /**
   * X20: whether {@link #judgeLeg} judges the closure of {@code branch}'s first block as a leg of
   * its own, so that the blocks after it would be judged without that closure's account,
   * certificate and governance effects (see there). An enforcing caller does not judge past that
   * block.
   */
  boolean firstClosureAlone(List<BranchBlock> branch, List<BranchClosures.Certified> closures) {
    BranchClosures.Certified closure = closureOf(closures, 0);
    return closure != null && !branch.isEmpty() && closureAlone(closure, branch.get(0), 0);
  }

  /**
   * Q8: the entries of the first block's closure when it is judged as a leg of its own, for the
   * ticked view of the block's leg; otherwise empty.
   */
  private List<byte[]> aloneClosureEntries(
      List<BranchBlock> branch, List<BranchClosures.Certified> closures) {
    BranchClosures.Certified closure = closures == null ? null : closureOf(closures, 0);
    return closure != null && !branch.isEmpty() && closureAlone(closure, branch.get(0), 0)
        ? closure.toApply()
        : List.of();
  }

  /** The bodies the leg's validator is opened for: every step judged in it, in order. */
  private List<ConwayBlockBody> legBodies(
      List<BranchBlock> branch, int count, List<BranchClosures.Certified> closures) {
    if (closures == null) {
      return bodiesOf(branch, count);
    }
    List<ConwayBlockBody> bodies = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      BranchClosures.Certified closure = closureOf(closures, i);
      if (closure != null && !closureAlone(closure, branch.get(i), i)) {
        bodies.add(closure.judged());
      }
      bodies.add(branch.get(i).body());
    }
    return bodies;
  }

  private static int redeemerCount(ConwayBlockBody body) {
    int count = 0;
    for (ConwayBlockBody.BlockTransaction transaction : body.transactions()) {
      if (!transaction.decoded()) {
        continue;
      }
      WitnessSet witnesses = transaction.witnessSet();
      if (witnesses != null && witnesses.redeemers() != null) {
        count += witnesses.redeemers().size();
      }
    }
    return count;
  }

  /**
   * Whether {@code bt} is a transaction {@link ConwayBlockBody} contained because this era's
   * decoder refused it — in which case every check in this validator must SKIP it, loudly.
   *
   * <p><b>Skip, not reject.</b> This validator is the accept/reject authority for an adopted block:
   * in enforce mode a divergence it reports throws, and the follower refuses the block. An
   * undecodable transaction has no decoded content, so the placeholder {@code tx()} would fail
   * essentially every rule (no inputs, no witnesses, no fee) and manufacture a divergence — which
   * in enforce mode would reject a block the whole network accepted, re-creating the very wedge the
   * containment exists to end (magic-164, 2026-09-16). bean cannot judge what it cannot read, so it
   * says so and judges the rest of the block normally.
   *
   * <p>Skipping here is not a licence to forge: the σ fold counts the same transaction into the
   * {@code SigmaFoldCensus}, which keeps {@code sigmaDependentStateReady()} false and leadership
   * vetoed for as long as the node runs.
   *
   * <p><b>Not a hierarchy (P8) or a rc-2026w41 guard (J4).</b> A Dijkstra {@code sub_transactions}
   * hierarchy, and from rc-2026w41 a single-level transaction whose witness set carries a guarding
   * redeemer or PlutusV4 key 8, are kept as raw parts too, but the folds apply them, so the phase-1
   * pass judges them by the Dijkstra rules ({@link BlockHierarchyJudge}) and never reaches this
   * skip. Under the w36 line a single-level guarded transaction is folded here without phase-1
   * judgement. The GOV-state monitor still skips them. The phase-2 pass skips script evaluation
   * before rc-2026w41 (whilst still folding outputs into the working view) and evaluates them from
   * that generation on ({@link #dijkstraPhase2}, J4).
   */
  private static boolean undecodableSkipped(ConwayBlockBody.BlockTransaction bt, long slot) {
    if (bt.decoded()) {
      return false;
    }
    LOG.log(
        System.Logger.Level.WARNING,
        "⚠ slot "
            + slot
            + ": NOT validating transaction "
            + HEX.formatHex(bt.tx().txId())
            + " — bean cannot decode its body/witness set, so it is neither approved nor rejected"
            + " here; the σ-fold census counts it and quarantines forging. Cause: "
            + bt.decodeFailure());
    return true;
  }

  /**
   * The per-transaction divergence loop, inside the block's reward-account pass.
   *
   * @param hierarchies P8: the leg's judge of Dijkstra transaction hierarchies, or null when the
   *     leg carries none
   */
  private List<String> divergencesInAccountsPass(
      LedgerValidator validator,
      BlockHierarchyJudge hierarchies,
      ConwayBlockBody body,
      long slot,
      boolean closure) {
    return divergencesInAccountsPass(validator, hierarchies, body, slot, closure, null);
  }

  private List<String> divergencesInAccountsPass(
      LedgerValidator validator,
      BlockHierarchyJudge hierarchies,
      ConwayBlockBody body,
      long slot,
      boolean closure,
      PreDecodedHierarchy[] preDecodedHierarchies) {
    return divergencesInAccountsPass(
        validator, hierarchies, body, slot, closure, preDecodedHierarchies, null);
  }

  private List<String> divergencesInAccountsPass(
      LedgerValidator validator,
      BlockHierarchyJudge hierarchies,
      ConwayBlockBody body,
      long slot,
      boolean closure,
      PreDecodedHierarchy[] preDecodedHierarchies,
      LedgerValidator.PrevalidatedPhase2[] prevalidated) {
    validator.beginBlock();
    validator.noteBlockSlot(slot); // NDC-B18: committee divergences are attributed to their slot
    // T2: verify every transaction's vkey witnesses in ONE parallel batch up front. Witness
    // verification is pure (a signature over the txid), independent of the sequential UTxO
    // application, and CPU-heavy at block scale (hundreds–thousands of Ed25519 verifies). When all
    // pass, the per-tx UTXOW path skips the redundant serial re-verify (~4× faster on a busy block;
    // WitnessVerifyBench). When any fails, this stays false and the per-tx loop below runs the
    // verify itself, recording exactly which transaction diverged — so behaviour is unchanged.
    List<Witnessing.TxWitnesses> witnessBatch = new ArrayList<>(body.transactions().size());
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      if (!bt.decoded()) {
        // No decoded transaction to witness-check. A hierarchy's levels are witness-checked by its
        // judge, level by level (P8) — see #undecodableSkipped.
        continue;
      }
      witnessBatch.add(new Witnessing.TxWitnesses(bt.tx(), bt.witnessSet()));
    }
    validator.setVkeyWitnessesPreVerified(Witnessing.allVkeyWitnessesValid(witnessBatch));
    List<String> out = new ArrayList<>();
    String deferredBlockExUnits = null; // CN146: the enforced block ExUnits line, appended last
    if (!closure) {
      // ISVALID-GAPS item 4: the BBODY reference-script cap, over the parent UTxO the validator
      // still holds (no transaction applied yet). Monitor-only unless its rule is enforced.
      try {
        // DJK27-1: measure the block's raw-parts Dijkstra transactions too, through the same
        // projection the leg folds with. The hierarchy judge (when present) was built from
        // TxLevelProjection.active() in openLeg, so the armed projection IS its levels — there is
        // no second projection to thread, and a null judge still means the armed (CONWAY) one.
        validator.checkBlockRefScriptSize(body.transactions(), TxLevelProjection.active());
      } catch (ValidationException rejected) {
        out.add("block: " + rejected.getMessage());
      }
      String blockExUnits =
          checkBlockExUnits(rulesForSlot(slot).params(), body, judgedGeneration());
      recordMonitored(
          MonitoredRule.BLOCK_EX_UNITS,
          1,
          blockExUnits == null ? 0 : 1,
          blockExUnits == null ? List.of() : List.of(blockExUnits));
      if (blockExUnits != null) {
        boolean enforceBlockExUnits =
            System.getProperty(MonitoredRule.BLOCK_EX_UNITS.property()) != null
                ? MonitoredRule.BLOCK_EX_UNITS.enforcementConfigured()
                : (this.enforce && (this.ratifyEnact || Enact.ratifyEnactConfigured()));
        if (enforceBlockExUnits) {
          // CN146: upstream runs LEDGERS before validateExUnits (Alonzo Bbody.hs), so a bad tx
          // reports its LedgersFailure first and TooManyExUnits is reached only when every tx
          // passes. The verdict is unchanged (still rejected); only the order/attribution moves:
          // the per-tx loop runs, then the block-level line is appended.
          deferredBlockExUnits = blockExUnits;
        }
      }
    }
    final int blockLevelLines = out.size(); // CN146: lines before the per-tx loop
    List<ConwayBlockBody.BlockTransaction> transactions = body.transactions();
    for (int txIndex = 0; txIndex < transactions.size(); txIndex++) {
      ConwayBlockBody.BlockTransaction bt = transactions.get(txIndex);
      if (hierarchies != null && hierarchies.claims(bt)) {
        // P8: a Dijkstra transaction hierarchy is judged by the Dijkstra rules, and what it
        // accepts is applied to the state the next transaction meets.
        String refused =
            hierarchies.judge(
                bt,
                slot,
                validator,
                preDecodedHierarchies != null ? preDecodedHierarchies[txIndex] : null);
        if (refused != null) {
          out.add(HEX.formatHex(bt.tx().txId()) + ": " + refused);
        }
        continue;
      }
      if (undecodableSkipped(bt, slot)) {
        continue;
      }
      Set<Credential> guards;
      try {
        guards = guardsRead(bt);
      } catch (RuntimeException unreadable) {
        out.add(
            HEX.formatHex(bt.tx().txId())
                + ": NOT JUDGED: its native scripts read its guards (body key 14), and the"
                + " Dijkstra decoder does not read its body: "
                + unreadable);
        continue;
      }
      validator.setGuards(guards);
      try {
        validator.applyBlockTransaction(
            bt, slot, prevalidated == null ? null : prevalidated[txIndex]);
        if (hierarchies != null) {
          hierarchies.conwayAccepted(bt);
        }
      } catch (ValidationException rejected) {
        out.add(HEX.formatHex(bt.tx().txId()) + ": " + rejected.getMessage());
      } finally {
        validator.setGuards(Set.of());
      }
    }
    if (deferredBlockExUnits != null) {
      boolean ledgersFirst = out.size() > blockLevelLines;
      out.add(deferredBlockExUnits);
      if (!ledgersFirst) {
        lastMonitoredEnforcedCause = MonitoredRule.BLOCK_EX_UNITS.name();
      }
    }
    validator.endBlock();
    return out;
  }

  /**
   * T14: the guards (Dijkstra body key 14) a single-level transaction's native scripts are judged
   * against. A {@code script_require_guard = (6, credential)} arm is satisfied when its credential
   * is one of the guards of the transaction being judged: {@code RequireGuard cred -> cred
   * `OSet.member` guards}, evaluated by {@code validateDijkstraNativeScript} with {@code tx ^.
   * bodyTxL . guardsTxBodyL} (cardano-ledger {@code a8202cd7f3}, {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:598}, {@code Dijkstra/Tx.hs:343-352};
   * {@code cardano-ledger-conway-1.22.1.0} {@code :496}, {@code :304-312}; the Leios testnet's
   * {@code d93c6546} the same).
   *
   * <p>The arm types only where a Dijkstra block's witness sets are decoded (version 12), and a
   * single-level transaction is not claimed by {@link BlockHierarchyJudge}, so the leg's Conway
   * validator judges it and must be handed that transaction's guards. The Conway projection of key
   * 14 keeps only the key-hash guards, as required signers, so they are read here by the Dijkstra
   * decoder, as {@code DijkstraLedgerValidator} reads them. A transaction none of whose native
   * scripts has the arm reads no guards, so its body is not decoded a second time: empty.
   *
   * @throws RuntimeException when the arm occurs and the Dijkstra decoder refuses the body
   */
  private static Set<Credential> guardsRead(ConwayBlockBody.BlockTransaction bt) {
    boolean readsGuards = false;
    for (WitnessSet.NativeScriptWitness witness : bt.witnessSet().nativeScripts()) {
      if (witness.script() != null && witness.script().readsGuards()) {
        readsGuards = true;
        break;
      }
    }
    if (!readsGuards) {
      return Set.of();
    }
    return DijkstraTx.decodeBody(bt.bodyBytes())
        .guardsDecoded()
        .<Set<Credential>>map(guards -> Set.copyOf(guards.credentials()))
        .orElse(Set.of());
  }

  /**
   * The <b>phase-2</b> divergences in {@code body}: for each transaction carrying Plutus
   * scripts/redeemers, bean evaluates the scripts ({@link Phase2Validator}) and compares its
   * verdict to the chain's {@code is_valid} flag; a mismatch (bean would accept a tx the chain
   * failed, or vice versa) is the M5.5 cross-check signal — it pinpoints where bean's {@code
   * ScriptContext} / evaluation diverges from the node. This method itself only measures (it
   * returns the divergences and never throws); scripts are evaluated over an evolving working
   * overlay that folds each transaction's outputs in turn, so intra-block Plutus spends resolve
   * against the producing transaction rather than the pre-block view. Enforcement — rejecting the
   * block on a non-empty result — is the separately configured {@link #check} path (see {@link
   * #setPhase2Enforce}).
   */
  public List<String> phase2Divergences(ConwayBlockBody body) {
    return phase2DivergencesOver(liveView, liveRules(), OptionalLong.empty(), body);
  }

  /**
   * As {@link #phase2Divergences}, for the block at {@code slot}: under the rules of its epoch
   * (WS74, see {@link #rulesForSlot}), resolving scripts against {@code view} (never mutated).
   */
  List<String> phase2DivergencesOver(
      Map<Transaction.Input, UtxoEntry> view, long slot, ConwayBlockBody body) {
    return phase2DivergencesOver(view, slot, body, null);
  }

  List<String> phase2DivergencesOver(
      Map<Transaction.Input, UtxoEntry> view,
      long slot,
      ConwayBlockBody body,
      PreDecodedHierarchy[] preDecodedHierarchies) {
    return phase2DivergencesOver(view, slot, body, preDecodedHierarchies, null);
  }

  List<String> phase2DivergencesOver(
      Map<Transaction.Input, UtxoEntry> view,
      long slot,
      ConwayBlockBody body,
      PreDecodedHierarchy[] preDecodedHierarchies,
      LedgerValidator.PrevalidatedPhase2[] prevalidated) {
    return phase2DivergencesOver(
        view, rulesForSlot(slot), OptionalLong.of(slot), body, preDecodedHierarchies, prevalidated);
  }

  private List<String> phase2DivergencesOver(
      Map<Transaction.Input, UtxoEntry> view,
      Rules rules,
      OptionalLong blockSlot,
      ConwayBlockBody body) {
    return phase2DivergencesOver(view, rules, blockSlot, body, null);
  }

  private List<String> phase2DivergencesOver(
      Map<Transaction.Input, UtxoEntry> view,
      Rules rules,
      OptionalLong blockSlot,
      ConwayBlockBody body,
      PreDecodedHierarchy[] preDecodedHierarchies) {
    return phase2DivergencesOver(view, rules, blockSlot, body, preDecodedHierarchies, null);
  }

  private List<String> phase2DivergencesOver(
      Map<Transaction.Input, UtxoEntry> view,
      Rules rules,
      OptionalLong blockSlot,
      ConwayBlockBody body,
      PreDecodedHierarchy[] preDecodedHierarchies,
      LedgerValidator.PrevalidatedPhase2[] prevalidated) {
    List<String> out = new ArrayList<>();
    // P1-PAR pass 1 (the loop below) stays sequential: it resolves each transaction's inputs
    // against the evolving working overlay and records that transaction's Phase-2 job; pass 2
    // evaluates the recorded jobs in parallel, and pass 3 folds each outcome back in exact
    // transaction order. Messages buffer per transaction so a block mixing Dijkstra and Conway
    // transactions reports byte-identically to the sequential loop.
    List<ConwayBlockBody.BlockTransaction> transactions = body.transactions();
    List<List<String>> perTx = new ArrayList<>(transactions.size());
    for (int i = 0; i < transactions.size(); i++) {
      perTx.add(new ArrayList<>());
    }
    List<ConwayPhase2Job> phase2Jobs = new ArrayList<>();
    ConwayPhase2Job[] phase2JobForTx = new ConwayPhase2Job[transactions.size()];
    // Evolve a working view across the block so an intra-block Plutus spend — a tx spending an
    // output created by an EARLIER tx in the same block — resolves its script. Against the static
    // pre-block liveView such a spent input is absent, so findScript yields "no Plutus script found
    // (tag=SPEND)". OverlayUtxoMap overlays liveView without mutating it.
    OverlayUtxoMap working = OverlayUtxoMap.forBlockValidation(view);
    LeiosPrototype generation = judgedGeneration();
    long[] blockExUnits = new long[2];
    boolean[] blockExUnitsOverflow = new boolean[1];
    boolean blockExUnitsExceeded = false;
    // The working view is read only by a transaction that resolves inputs against it: an undecoded
    // (Dijkstra) one, or a Conway one that is phase2Relevant. Updates made after the last such
    // transaction are never read, so skip them (-1: no transaction reads the view at all).
    int lastNeedingWorking = -1;
    for (int i = transactions.size() - 1; i >= 0; i--) {
      ConwayBlockBody.BlockTransaction t = transactions.get(i);
      if (!t.decoded() || isPhase2Relevant(t, generation)) {
        lastNeedingWorking = i;
        break;
      }
    }
    for (int txIndex = 0; txIndex < transactions.size(); txIndex++) {
      ConwayBlockBody.BlockTransaction bt = transactions.get(txIndex);
      // R5-S2-02: decode each undecoded Dijkstra transaction once here; dijkstraPhase2 reuses
      // the decoded form (plus any decode failure) instead of decoding a second time. When the
      // caller shares hierarchy decodes with the accounts pass, the decode is stored for the
      // hierarchy judge instead of being decoded again there.
      DijkstraTx.DecodedTransaction undecoded = null;
      RuntimeException undecodedError = null;
      List<WitnessSet.Redeemer> btRedeemers;
      if (bt.decoded()) {
        btRedeemers = bt.witnessSet().redeemers();
      } else {
        if (preDecodedHierarchies != null && preDecodedHierarchies[txIndex] == null) {
          preDecodedHierarchies[txIndex] = PreDecodedHierarchy.decode(bt, generation);
        }
        PreDecodedHierarchy pre =
            preDecodedHierarchies != null
                ? preDecodedHierarchies[txIndex]
                : PreDecodedHierarchy.decode(bt, generation);
        try {
          undecoded = pre.decodedOrThrow();
          btRedeemers = redeemersOf(undecoded, generation);
        } catch (RuntimeException undecodable) {
          undecodedError = undecodable;
          btRedeemers = List.of();
        }
      }
      accumulateExUnits(btRedeemers, blockExUnits, blockExUnitsOverflow);
      if (exceedsMaxBlockExUnits(
          rules.params(), blockExUnits[0], blockExUnits[1], blockExUnitsOverflow[0])) {
        blockExUnitsExceeded = true;
      }
      if (!bt.decoded()) {
        // Before rc-2026w41 nothing decoded to evaluate (see #undecodableSkipped); from it, the
        // Dijkstra transaction is evaluated by the Dijkstra rules (J4).
        dijkstraPhase2(
            bt,
            undecoded,
            undecodedError,
            btRedeemers,
            rules,
            blockSlot,
            working,
            perTx.get(txIndex),
            blockExUnitsExceeded);
        continue;
      }
      // Z-P2DECL: Alonzo/Rules/Utxo.hs:361-379 validateExUnitsTooBigUTxO runs in Phase-1 UTXO
      // BEFORE UTXOS invokes the Plutus CEK machine. When declared ExUnits already exceed
      // maxTxExUnits, skip Phase-2 CEK evaluation so an adversarial redeemer budget cannot force
      // billions of CEK steps before Phase-1 rejects the block with ExUnitsTooBigUTxO.
      // W42-3: a scriptless is_valid=false disagrees with evaluation (every script passed). The
      // Plutus arm below covers a transaction that has scripts. Below W42 this stays unreported,
      // as the ranking-block monitor already left it.
      boolean phase2Relevant = isPhase2Relevant(bt, generation);
      TxInputPlan.Resolved resolved =
          phase2Relevant
              ? new TxInputPlan(
                      List.of(TxLevelProjection.TxLevel.of(bt.tx())),
                      bt.tx().collateral() == null
                          ? Transaction.Collateral.NONE
                          : bt.tx().collateral())
                  .resolve(input -> Optional.ofNullable(working.get(input)))
              : null;
      boolean missingInputs = resolved != null && !resolved.missing().isEmpty();
      if (!missingInputs && runsOnDijkstraPhase2(bt, working, generation)) {
        // A decoded transaction that can run a PlutusV4 reference script: the Conway evaluator
        // has no PlutusV4 context, so the Dijkstra rules judge it, as they judge a V4 witness
        // script (tx 6d9361fd, block 90becbee, slot 1310571: a V4 MINT the network adopted).
        PreDecodedHierarchy pre = PreDecodedHierarchy.decode(bt, generation);
        dijkstraPhase2(
            bt,
            pre.decoded(),
            pre.decodeError(),
            btRedeemers,
            rules,
            blockSlot,
            working,
            perTx.get(txIndex),
            blockExUnitsExceeded);
        continue;
      }
      if (missingInputs) {
        // P1-PAR: recorded for pass 3 so refusal lines and messages keep transaction order.
        phase2JobForTx[txIndex] =
            ConwayPhase2Job.immediate(
                bt,
                null,
                HEX.formatHex(bt.tx().txId())
                    + ": phase-2 NOT JUDGED: input state is incomplete (resolved=false)");
      } else if (generation.atLeast(LeiosPrototype.W42)
          && !bt.valid()
          && !bt.witnessSet().hasPlutus()) {
        phase2JobForTx[txIndex] =
            ConwayPhase2Job.immediate(
                bt,
                "declared validity mismatch",
                HEX.formatHex(bt.tx().txId()) + ": bean phase-2 VALID but is_valid=false");
      }
      boolean txExceeded = exceedsMaxTxExUnits(rules.params(), bt.witnessSet().redeemers());
      if (!missingInputs && bt.witnessSet().hasPlutus() && !txExceeded && !blockExUnitsExceeded) {
        // P1-PAR: pass 1 records the job — the input resolution above is the only sequential
        // dependency. Pass 2 evaluates it in parallel; pass 3 folds the verdict in order.
        // The judging era for era-indexed rules is the birth-era floor above the enacted major
        // (Conway-born at major 8 judges as Conway). Without a birth era this is the enacted
        // major, preserving the legacy behavior. The job wires the floor into its validator, so
        // the plan and cost-model variant match the enforcing path (BEAN-AR-20260818-26: cost
        // under the ENACTED protocol major).
        ConwayPhase2Job job =
            new ConwayPhase2Job(
                bt,
                resolved.scriptInputs(),
                rules.params(),
                rules.major(),
                eraFloorMajor,
                slotTime,
                blockSlot,
                (this.enforce && this.scriptPlanEnforce)
                    || ScriptPurposePlan.enforcementConfigured(),
                guardsRead(bt),
                this.phase2Reuse);
        phase2JobForTx[txIndex] = job;
        phase2Jobs.add(job);
      }
      // Update the working view for later txs in the block (Z-P2DECL + N30):
      // - valid (is_valid=true): remove spent inputs and produce regular outputs.
      // - invalid (is_valid=false): remove collateral inputs and produce only the collateral
      //   return at index |outputs| (cardano-ledger a8202cd7f3, Babbage/Collateral.hs:43-60
      //   collOuts, applied by Babbage/Rules/Utxo.hs:488-497).
      if (txIndex >= lastNeedingWorking) {
        continue; // no later transaction reads the working view
      }
      if (bt.valid()) {
        for (Transaction.Input in : bt.tx().inputs()) {
          working.remove(in);
        }
        List<Transaction.Output> outs = bt.tx().outputs();
        for (int i = 0; i < outs.size(); i++) {
          working.putFresh(
              new Transaction.Input(bt.tx().txId(), i), LedgerValidator.entryOf(outs.get(i)));
        }
      } else if (bt.tx().collateral() != null) {
        for (Transaction.Input in : bt.tx().collateral().inputs()) {
          working.remove(in);
        }
        if (bt.tx().collateral().returnOutput() != null) {
          working.putFresh(
              new Transaction.Input(
                  bt.tx().txId(),
                  com.zw3rk.bean.node.replay.CollateralReturnIndex.of(bt.tx().outputs().size())),
              LedgerValidator.entryOf(bt.tx().collateral().returnOutput()));
        }
      }
    }
    // P1-PAR pass 2: the CEK-heavy evaluations run in parallel (the common ForkJoinPool, the
    // same executor the vkey batch above uses — CPU-bound work, so fork/join, not virtual
    // threads). Each job writes only its own outcome fields, and the stream join happens-before
    // pass 3 reads them back in transaction order. Below the parallel threshold the loop stays
    // sequential, exactly as before.
    if (phase2Jobs.size() >= 2 && Runtime.getRuntime().availableProcessors() >= 2) {
      phase2Jobs.parallelStream().forEach(ConwayPhase2Job::evaluate);
    } else {
      for (ConwayPhase2Job job : phase2Jobs) {
        job.evaluate();
      }
    }
    // P1-PAR pass 3 (sequential): fold every recorded outcome — and every refusal log line — in
    // exact transaction order, so messages, counts and verdicts are byte-identical to the
    // sequential loop however the block mixes Dijkstra and Conway transactions.
    for (int txIndex = 0; txIndex < transactions.size(); txIndex++) {
      ConwayPhase2Job job = phase2JobForTx[txIndex];
      if (job != null) {
        foldConwayPhase2Outcome(job, perTx.get(txIndex));
        if (prevalidated != null) prevalidated[txIndex] = job.prevalidated;
      }
    }
    for (List<String> messages : perTx) {
      out.addAll(messages);
    }
    return out;
  }

  /** A decoded transaction whose inputs phase 2 resolves: it has Plutus, or (W42+) is_valid=false. */
  private static boolean isPhase2Relevant(
      ConwayBlockBody.BlockTransaction bt, LeiosPrototype generation) {
    return bt.witnessSet().hasPlutus()
        || (generation.atLeast(LeiosPrototype.W42) && !bt.valid());
  }

  /**
   * P1-PAR: one Conway transaction's Phase-2 work. Pass 1 resolves {@link #scriptInputs} against
   * the evolving working overlay and records the job; pass 2 calls {@link #evaluate} off the
   * sequential path; pass 3 folds the outcome (see {@link BlockValidator#foldConwayPhase2Outcome}).
   * A job with a non-null {@link #immediateMessage} needs no script evaluation (missing inputs, or
   * a scriptless {@code is_valid=false}); its message — and its refusal, if any — is still emitted
   * in pass 3 so refusal log lines keep transaction order.
   */
  private static final class ConwayPhase2Job {
    final ConwayBlockBody.BlockTransaction bt;
    final Map<Transaction.Input, UtxoEntry> scriptInputs;
    final ProtocolParams params;
    final int major;
    final int eraFloorMajor;
    final SlotTime slotTime;
    final OptionalLong slot;
    final boolean planEnforce;
    final Set<Credential> guards;
    final Phase2ReuseCache reuse;
    final String immediateRefusal;
    final String immediateMessage;
    // Written once by evaluate() on at most one worker thread; read after the pass-2 join.
    Phase2Validator.Result result;
    LedgerValidator.PrevalidatedPhase2 prevalidated;
    RuntimeException thrown;

    ConwayPhase2Job(
        ConwayBlockBody.BlockTransaction bt,
        Map<Transaction.Input, UtxoEntry> scriptInputs,
        ProtocolParams params,
        int major,
        int eraFloorMajor,
        SlotTime slotTime,
        OptionalLong slot,
        boolean planEnforce,
        Set<Credential> guards,
        Phase2ReuseCache reuse) {
      this.bt = bt;
      this.scriptInputs = scriptInputs;
      this.params = params;
      this.major = major;
      this.eraFloorMajor = eraFloorMajor;
      this.slotTime = slotTime;
      this.slot = slot;
      this.planEnforce = planEnforce;
      this.guards = guards;
      this.reuse = reuse;
      this.immediateRefusal = null;
      this.immediateMessage = null;
    }

    private ConwayPhase2Job(
        ConwayBlockBody.BlockTransaction bt, String immediateRefusal, String immediateMessage) {
      this.bt = bt;
      this.scriptInputs = null;
      this.params = null;
      this.major = 0;
      this.eraFloorMajor = 0;
      this.slotTime = null;
      this.slot = OptionalLong.empty();
      this.planEnforce = false;
      this.guards = null;
      this.reuse = null;
      this.immediateRefusal = immediateRefusal;
      this.immediateMessage = immediateMessage;
    }

    static ConwayPhase2Job immediate(
        ConwayBlockBody.BlockTransaction bt, String immediateRefusal, String immediateMessage) {
      return new ConwayPhase2Job(bt, immediateRefusal, immediateMessage);
    }

    void evaluate() {
      if (immediateMessage != null) {
        return;
      }
      try {
        LedgerValidator evaluator = new LedgerValidator(scriptInputs, params, -1, null, slotTime);
        evaluator.setProtocolMajor(major);
        evaluator.setEraFloorMajor(eraFloorMajor);
        evaluator.setScriptPlanEnforce(planEnforce);
        evaluator.setGuards(guards);
        if (reuse != null) {
          // Peer-adoption fast path: reuse the verdict the mempool already verified at admission
          // when every fail-closed check matches. Any miss — or any surprise — falls through to
          // the full evaluation below, so the cache can only skip redundant work, never change a
          // verdict.
          try {
            prevalidated = evaluator.adoptMempoolPhase2(reuse, bt, slot);
          } catch (RuntimeException e) {
            prevalidated = null;
          }
          if (prevalidated != null) {
            result = prevalidated.result();
            return;
          }
        }
        prevalidated = evaluator.prevalidatePhase2(bt.tx(), bt.witnessSet(), slot);
        if (prevalidated == null) {
          throw new IllegalStateException("phase-2 input state is incomplete");
        }
        result = prevalidated.result();
      } catch (RuntimeException e) {
        thrown = e;
      }
    }
  }

  /**
   * P1-PAR pass 3: the per-transaction Phase-2 fold for one recorded job — the sequential loop's
   * branches verbatim, reading the pass-2 outcome instead of evaluating inline.
   */
  private void foldConwayPhase2Outcome(ConwayPhase2Job job, List<String> messages) {
    if (job.immediateMessage != null) {
      if (job.immediateRefusal != null) {
        recordConwayPhase2Refusal(job.immediateRefusal);
      }
      messages.add(job.immediateMessage);
      return;
    }
    // Codex R9: the 64-char tx-id hex is formatted only when a Phase-2 check actually
    // fails — each branch below runs at most once, so this formats at most once per tx.
    if (job.thrown != null) {
      messages.add(
          HEX.formatHex(job.bt.tx().txId())
              + ": phase-2 threw "
              + job.thrown
              + " (is_valid="
              + job.bt.valid()
              + ")");
      return;
    }
    Phase2Validator.Result r = job.result;
    if (!r.planValid()) {
      recordConwayPhase2Refusal("script collection incomplete");
      messages.add(
          HEX.formatHex(job.bt.tx().txId())
              + ": bean CollectErrors (phase 1, whatever is_valid="
              + job.bt.valid()
              + ") — "
              + String.join("; ", r.errors()));
    } else if (r.valid() != job.bt.valid()) {
      recordConwayPhase2Refusal("declared validity mismatch");
      messages.add(
          HEX.formatHex(job.bt.tx().txId())
              + ": bean phase-2 "
              + (r.valid() ? "VALID" : "INVALID")
              + " but is_valid="
              + job.bt.valid()
              + (r.errors().isEmpty() ? "" : " — " + String.join("; ", r.errors())));
    }
  }

  /**
   * J4, Plutus V4 step L6: the phase-2 divergence of a Dijkstra transaction the Conway decoder
   * keeps as raw parts — a {@code sub_transactions} hierarchy, or a witness set with a guarding
   * redeemer or PlutusV4 key 8 — under {@link LeiosPrototype#W42} or later. Before that generation
   * it is skipped, as before: no PlutusV4 script runs on the w36 line (owner's ruling of
   * 2026-10-14), and the J4 deferral stays.
   *
   * <p>The rule: UTXOS collects the top-level transaction's Plutus scripts and runs them; a
   * collection failure is {@code CollectErrors} whatever {@code is_valid}, a script failure under
   * {@code is_valid = true} is {@code ValidationTagMismatch FailedUnexpectedly}, all scripts
   * passing under {@code is_valid = false} is {@code ValidationTagMismatch PassedUnexpectedly}
   * (cardano-ledger pin {@code a8202cd7f3}, {@code
   * eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxos.hs:143-156, :206-216}, called for
   * Dijkstra by {@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxos.hs:248}; {@code
   * cardano-ledger-conway-1.22.1.0} {@code Babbage/Rules/Utxos.hs:177-193, :245-267}, {@code
   * Conway/Rules/Utxos.hs:254-258, :282}). Under W42 the scripts collected are the whole batch, the
   * top and then each sub-transaction ({@code plutusScriptsWithContextDijkstraStAnnTx}, {@code
   * 9df9f98c} {@code Dijkstra/UTxO.hs:266-276}). The pin {@code a8202cd7f3} collected the top only
   * ({@code :238-250}; {@code 505fa722} {@code :258-270}), which a generation below W42 keeps,
   * because this method returns before evaluation there. {@link DijkstraPhase2} is the W42 rule.
   *
   * <p>Like the Conway arm above it is monitor-only unless {@link #phase2Enforce}; a collection
   * failure is reported here as well. Then the transaction's outputs enter the working view, as the
   * Conway arm's do: valid, every level's outputs under its own id ({@link
   * DijkstraLedgerValidator#conwayLevels}); invalid, the top level's collateral return.
   */
  private void dijkstraPhase2(
      ConwayBlockBody.BlockTransaction bt,
      DijkstraTx.DecodedTransaction decoded,
      RuntimeException decodeError,
      List<WitnessSet.Redeemer> btRedeemers,
      Rules rules,
      OptionalLong blockSlot,
      Map<Transaction.Input, UtxoEntry> working,
      List<String> out,
      boolean blockExUnitsExceeded) {
    LeiosPrototype generation = judgedGeneration();
    // R5-S2-02: the caller decoded once per undecoded transaction; never decode twice.
    if (decodeError != null) {
      if (!generation.atLeast(LeiosPrototype.W42)) {
        // Cannot fold an undecodable transaction into the working view.
        return;
      }
      out.add(
          HEX.formatHex(bt.tx().txId())
              + ": phase-2 NOT JUDGED: the Dijkstra decoder refuses it under "
              + generation
              + ": "
              + decodeError
              + " (is_valid="
              + bt.valid()
              + ")");
      return;
    }
    if (!generation.atLeast(LeiosPrototype.W42)) {
      try {
        produceLevels(decoded, bt.valid(), working);
      } catch (RuntimeException undecodable) {
        // Cannot fold an undecodable transaction into the working view.
      }
      return;
    }
    TxInputPlan.Resolved resolved;
    try {
      resolved =
          new TxInputPlan(
                  DijkstraLedgerValidator.conwayLevels(decoded),
                  decoded.body().conway().collateral())
              .resolve(input -> java.util.Optional.ofNullable(working.get(input)));
    } catch (RuntimeException cannotResolve) {
      out.add(
          HEX.formatHex(bt.tx().txId())
              + ": phase-2 NOT JUDGED: input roles could not be resolved");
      return;
    }
    if (!resolved.missing().isEmpty()) {
      out.add(HEX.formatHex(bt.tx().txId()) + ": phase-2 NOT JUDGED: input state is incomplete");
      produceLevels(decoded, bt.valid(), working);
      return;
    }
    // Each refusal formats the transaction id at most once.
    if (!blockExUnitsExceeded && !exceedsMaxTxExUnits(rules.params(), decoded, generation)) {
      try {
        SlotTime effectiveSt = slotTime;
        if (slotTime != null && blockSlot != null && blockSlot.isPresent()) {
          boolean explicitHorizon = slotTime.horizon() != null;
          boolean enforceAutoHorizon = LedgerValidator.pastHorizonBlockEnforceEnabled();
          if (explicitHorizon || enforceAutoHorizon) {
            effectiveSt = slotTime.forValidationAtSlot(blockSlot.getAsLong(), true);
          } else if (!btRedeemers.isEmpty()) {
            monitorDijkstraHorizon(
                decoded, slotTime.forValidationAtSlot(blockSlot.getAsLong(), true));
          }
        }
        DijkstraPhase2.Result r =
            DijkstraPhase2.evaluate(
                decoded, resolved.scriptInputs(), rules.params(), effectiveSt, rules.major());
        if (!r.collected()) {
          recordDijkstraPhase2Refusal("script collection incomplete");
          List<String> errors = new ArrayList<>();
          for (DijkstraPhase2.CollectError e : r.collectErrors()) {
            errors.add(
                e.failure()
                    + " "
                    + e.tag()
                    + "#"
                    + e.index()
                    + (e.contextErrorTag().isPresent()
                        ? " (context error " + e.contextErrorTag().getAsInt() + ")"
                        : "")
                    + ": "
                    + e.detail());
          }
          out.add(
              HEX.formatHex(bt.tx().txId())
                  + ": bean CollectErrors (phase 1, whatever is_valid="
                  + bt.valid()
                  + ") — "
                  + String.join("; ", errors));
        } else if (r.valid() != bt.valid()) {
          recordDijkstraPhase2Refusal("declared validity mismatch");
          List<String> failed = new ArrayList<>();
          for (DijkstraPhase2.ScriptRun run : r.runs()) {
            if (!run.passed()) {
              failed.add(
                  run.tag() + "#" + run.index() + " Plutus" + run.language() + ": " + run.error());
            }
          }
          out.add(
              HEX.formatHex(bt.tx().txId())
                  + ": bean phase-2 "
                  + (r.valid() ? "VALID" : "INVALID")
                  + " but is_valid="
                  + bt.valid()
                  + (failed.isEmpty() ? "" : " — " + String.join("; ", failed)));
        }
      } catch (RuntimeException e) {
        out.add(
            HEX.formatHex(bt.tx().txId())
                + ": phase-2 threw "
                + e
                + " (is_valid="
                + bt.valid()
                + ")");
      }
    }
    produceLevels(decoded, bt.valid(), working);
  }

  /**
   * Whether a transaction the Conway decoder read is judged by {@link DijkstraPhase2} all the same:
   * from {@link LeiosPrototype#W42}, one with redeemers that can run a PlutusV4 reference script
   * resolved in {@code utxo} ({@link Phase2Validator#hasPlutusV4ReferenceScript}). Upstream runs
   * every script of a Dijkstra transaction under the Dijkstra context, whether the script is a
   * witness or a reference script, for every purpose ({@code 7e72138b4b} {@code
   * Dijkstra/TxInfo.hs:292-324, :567-620, :955-990}); bean's Conway evaluator has no PlutusV4
   * context. Below W42 no PlutusV4 script runs on the chain this node judges.
   */
  static boolean runsOnDijkstraPhase2(
      ConwayBlockBody.BlockTransaction bt,
      Map<Transaction.Input, UtxoEntry> utxo,
      LeiosPrototype generation) {
    return bt.decoded()
        && generation.atLeast(LeiosPrototype.W42)
        && !bt.witnessSet().redeemers().isEmpty()
        && Phase2Validator.hasPlutusV4ReferenceScript(bt.tx(), utxo);
  }

  /**
   * The leg validator's era phase 2 ({@link LedgerValidator#setEraPhase2}): the {@link
   * DijkstraPhase2} verdict on a decoded transaction that can run a PlutusV4 reference script, in
   * the {@link Phase2Validator.Result} form that phase 1's is_valid binding reads. A transaction
   * the Dijkstra decoder refuses, or whose evaluation throws, is a collection failure (never
   * valid), so is_valid = true is refused, as {@link #dijkstraPhase2} reports it.
   */
  static Phase2Validator.Result dijkstraPhase2Verdict(
      ConwayBlockBody.BlockTransaction bt,
      Map<Transaction.Input, UtxoEntry> utxo,
      ProtocolParams params,
      SlotTime slotTime,
      int protocolMajor,
      LeiosPrototype generation) {
    DijkstraPhase2.Result r;
    try {
      r =
          DijkstraPhase2.evaluate(
              BlockHierarchyJudge.decode(bt, generation), utxo, params, slotTime, protocolMajor);
    } catch (RuntimeException e) {
      return Phase2Validator.Result.planInvalid("Dijkstra phase 2 not judged: " + e, e);
    }
    if (!r.collected()) {
      List<String> errors = new ArrayList<>();
      BitSet failed = new BitSet();
      for (DijkstraPhase2.CollectError e : r.collectErrors()) {
        errors.add(e.failure() + " " + e.tag() + "#" + e.index() + ": " + e.detail());
      }
      failed.set(0);
      return Phase2Validator.Result.planInvalid(errors, failed);
    }
    List<String> errors = new ArrayList<>();
    BitSet failed = new BitSet();
    long cpu = 0;
    long mem = 0;
    List<DijkstraPhase2.ScriptRun> runs = r.runs();
    for (int i = 0; i < runs.size(); i++) {
      DijkstraPhase2.ScriptRun run = runs.get(i);
      if (run.budget() != null) {
        cpu = saturatingAdd(cpu, run.budget().cpu());
        mem = saturatingAdd(mem, run.budget().memory());
      }
      if (!run.passed()) {
        failed.set(i);
        errors.add(run.tag() + "#" + run.index() + " Plutus" + run.language() + ": " + run.error());
      }
    }
    return new Phase2Validator.Result(r.valid(), true, errors, new ExBudget(cpu, mem), failed);
  }

  private static long saturatingAdd(long a, long b) {
    long sum = a + b;
    return ((a ^ sum) & (b ^ sum)) < 0 ? Long.MAX_VALUE : sum;
  }

  private static void monitorDijkstraHorizon(
      DijkstraTx.DecodedTransaction decoded, SlotTime monitorSlotTime) {
    if (monitorSlotTime == null || monitorSlotTime.horizon() == null) {
      return;
    }
    List<TxLevelProjection.TxLevel> levels;
    try {
      levels = DijkstraLedgerValidator.conwayLevels(decoded);
    } catch (RuntimeException unfoldable) {
      return;
    }
    for (TxLevelProjection.TxLevel level : levels) {
      try {
        ScriptContextBuilder.guardValidityIntervalHorizon(
            level.tx().validityInterval(), monitorSlotTime);
      } catch (ScriptContextBuilder.ContextError e) {
        LedgerValidator.recordPastHorizonMonitored(HEX.formatHex(level.txId()), e.getMessage());
        return;
      }
    }
  }

  /**
   * Z-BLOCKEXU: {@code Cardano.Ledger.Alonzo.Rules.Bbody.validateExUnits} ({@code
   * Alonzo/Rules/Bbody.hs:158-176, 221}, re-used in Conway and Dijkstra {@code Bbody.hs:370})
   * enforces {@code pointWiseExUnits (<=) totalExUnits maxBlockExUnits} across all transactions in
   * the block.
   */
  private static String checkBlockExUnits(
      ProtocolParams params, ConwayBlockBody body, LeiosPrototype generation) {
    // PLT-1: no early skip on non-positive maxima. An explicit zero cap is a real budget —
    // upstream rejects any redeeming block against it — so the totals are always accumulated
    // and judged by {@link #exceedsMaxBlockExUnits}. A negative cap (absent/unbounded,
    // ProtocolParams.MAX_BLOCK_EX_UNITS_UNSET) skips that dimension, which keeps pre-Alonzo
    // eras and legacy constructor forms (which carry no maxima) green.
    if (params == null || body == null) {
      return null;
    }
    long[] totals = new long[2];
    boolean[] overflow = new boolean[1];
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      accumulateExUnits(redeemersOf(bt, generation), totals, overflow);
    }
    if (!exceedsMaxBlockExUnits(params, totals[0], totals[1], overflow[0])) {
      return null;
    }
    return "block: TooManyExUnits: block exUnits ("
        + (overflow[0] ? "overflow" : totals[0] + ", " + totals[1])
        + ") exceed maxBlockExUnits ("
        + params.maxBlockExUnitsMem()
        + ", "
        + params.maxBlockExUnitsSteps()
        + ")";
  }

  private static void accumulateExUnits(
      List<WitnessSet.Redeemer> redeemers, long[] totals, boolean[] overflow) {
    if (redeemers == null) {
      return;
    }
    for (WitnessSet.Redeemer r : redeemers) {
      if (r.exUnitsMem() < 0 || r.exUnitsSteps() < 0) {
        overflow[0] = true;
        return;
      }
      try {
        totals[0] = Math.addExact(totals[0], r.exUnitsMem());
        totals[1] = Math.addExact(totals[1], r.exUnitsSteps());
      } catch (ArithmeticException e) {
        overflow[0] = true;
        return;
      }
    }
  }

  private static boolean exceedsMaxBlockExUnits(
      ProtocolParams params, long totalMem, long totalSteps, boolean overflow) {
    if (params == null) {
      return false;
    }
    if (overflow) {
      return true;
    }
    // PLT-1: an explicit zero cap is zero budget, not "no rule": any positive total exceeds it.
    // (Upstream's pointwise (<=) against maxBlockExUnits rejects the same way.) A negative cap
    // means the params form does not carry block-level caps
    // (ProtocolParams.MAX_BLOCK_EX_UNITS_UNSET) — that dimension is unbounded.
    long memCap = params.maxBlockExUnitsMem();
    long stepsCap = params.maxBlockExUnitsSteps();
    return (memCap >= 0 && totalMem > memCap) || (stepsCap >= 0 && totalSteps > stepsCap);
  }

  private static List<WitnessSet.Redeemer> redeemersOf(
      ConwayBlockBody.BlockTransaction bt, LeiosPrototype generation) {
    if (bt.decoded()) {
      return bt.witnessSet().redeemers();
    }
    try {
      return redeemersOf(BlockHierarchyJudge.decode(bt, generation), generation);
    } catch (RuntimeException undecodable) {
      return List.of();
    }
  }

  /**
   * R5-S2-02: the redeemers of an already-decoded Dijkstra transaction — the per-undecoded-tx
   * decode lives with the caller, so {@link #dijkstraPhase2} never decodes the same transaction
   * twice.
   */
  private static List<WitnessSet.Redeemer> redeemersOf(
      DijkstraTx.DecodedTransaction decoded, LeiosPrototype generation) {
    if (generation.atLeast(LeiosPrototype.W42)) {
      return DijkstraExUnits.total(decoded);
    }
    return witnessSetOf(decoded.witnessSet(), decoded.rawWitnessSet(), generation).redeemers();
  }

  private static WitnessSet witnessSetOf(
      Optional<WitnessSet> typed, byte[] rawWitnessSet, LeiosPrototype generation) {
    if (typed.isPresent()) {
      return typed.get();
    }
    if (generation.atLeast(LeiosPrototype.W42)) {
      return DijkstraPhase2.Witnesses.of(rawWitnessSet, generation).typed();
    }
    return ConwayTx.decodeWitnessSet(
        rawWitnessSet, TxEnvelope.DIJKSTRA_DECODER_VERSION, generation);
  }

  /**
   * True when the declared redeemer {@code ExUnits} sum exceeds {@code maxTxExUnits} ({@code
   * Alonzo/Rules/Utxo.hs:361-379 validateExUnitsTooBigUTxO}). Checked before invoking the Plutus
   * CEK machine so an over-budget redeemer cannot consume unbounded CPU in {@link
   * #phase2DivergencesOver} before Phase-1 rejects the transaction with {@code ExUnitsTooBigUTxO}.
   */
  private static boolean exceedsMaxTxExUnits(
      ProtocolParams params, List<WitnessSet.Redeemer> redeemers) {
    if (params == null
        || redeemers == null
        || redeemers.isEmpty()
        || (!txExUnitsMemEnforced(params) && !txExUnitsStepsEnforced(params))) {
      return false;
    }
    long totalMem = 0;
    long totalSteps = 0;
    for (WitnessSet.Redeemer r : redeemers) {
      if (r.exUnitsMem() < 0 || r.exUnitsSteps() < 0) {
        return true;
      }
      try {
        totalMem = Math.addExact(totalMem, r.exUnitsMem());
        totalSteps = Math.addExact(totalSteps, r.exUnitsSteps());
      } catch (ArithmeticException overflow) {
        return true;
      }
      if ((txExUnitsMemEnforced(params) && totalMem > params.maxTxExUnitsMem())
          || (txExUnitsStepsEnforced(params) && totalSteps > params.maxTxExUnitsSteps())) {
        return true;
      }
    }
    return false;
  }

  /**
   * LED36-1: a governed {@code maxTxExUnits} dimension binds even when it is {@code 0} (upstream
   * {@code ExUnitsTooBigUTxO} enforces {@code 0} limits); only a defaulted (presence-unset) cap
   * skips the dimension.
   */
  private static boolean txExUnitsMemEnforced(ProtocolParams params) {
    return params.maxTxExUnitsMem() != 0 || params.maxTxExUnitsPresent();
  }

  /** As {@link #txExUnitsMemEnforced} for the steps dimension. */
  private static boolean txExUnitsStepsEnforced(ProtocolParams params) {
    return params.maxTxExUnitsSteps() != 0 || params.maxTxExUnitsPresent();
  }

  private static boolean exceedsMaxTxExUnits(
      ProtocolParams params, DijkstraTx.DecodedTransaction decoded, LeiosPrototype generation) {
    if (params == null || (!txExUnitsMemEnforced(params) && !txExUnitsStepsEnforced(params))) {
      return false;
    }
    try {
      if (generation.atLeast(LeiosPrototype.W42)) {
        return exceedsMaxTxExUnits(params, DijkstraExUnits.total(decoded));
      }
      WitnessSet topWitnesses =
          decoded
              .witnessSet()
              .orElseGet(
                  () -> DijkstraPhase2.Witnesses.of(decoded.rawWitnessSet(), generation).typed());
      return exceedsMaxTxExUnits(params, topWitnesses.redeemers());
    } catch (RuntimeException malformedWitnessSet) {
      return false;
    }
  }

  /**
   * The UTxO transition a Dijkstra transaction leaves in the phase-2 working view: valid, every
   * level removes its spent inputs and produces its outputs under its own id; invalid, the top
   * level removes its collateral inputs and produces its collateral return at the index after its
   * outputs (Babbage {@code collOuts}). A hierarchy the level projection will not fold changes
   * nothing.
   */
  private static void produceLevels(
      DijkstraTx.DecodedTransaction decoded,
      boolean valid,
      Map<Transaction.Input, UtxoEntry> working) {
    List<TxLevelProjection.TxLevel> levels;
    try {
      levels = DijkstraLedgerValidator.conwayLevels(decoded);
    } catch (RuntimeException unfoldable) {
      return;
    }
    if (valid) {
      for (TxLevelProjection.TxLevel level : levels) {
        for (Transaction.Input in : level.tx().inputs()) {
          working.remove(in);
        }
        List<Transaction.Output> outputs = level.tx().outputs();
        for (int i = 0; i < outputs.size(); i++) {
          working.put(
              new Transaction.Input(level.txId(), i), LedgerValidator.entryOf(outputs.get(i)));
        }
      }
      return;
    }
    TxLevelProjection.TxLevel top = levels.get(levels.size() - 1);
    if (top.tx().collateral() != null) {
      for (Transaction.Input in : top.tx().collateral().inputs()) {
        working.remove(in);
      }
      Transaction.Output collateralReturn = top.tx().collateral().returnOutput();
      if (collateralReturn != null) {
        working.put(
            new Transaction.Input(
                top.txId(),
                com.zw3rk.bean.node.replay.CollateralReturnIndex.of(top.tx().outputs().size())),
            LedgerValidator.entryOf(collateralReturn));
      }
    }
  }

  /**
   * The HE-B3 governance-state divergences in {@code body}: {@code GovActionsDoNotExist}, a vote on
   * an action that is neither tabled in the parent {@link GovState} nor proposed by the same or an
   * EARLIER valid transaction of this block (CN12; {@code Conway/Rules/Gov.hs:592}, run per
   * transaction in block order, proposals before votes). A vote on a proposal of a LATER
   * transaction is a divergence, as is one on a proposal of a transaction with {@code
   * is_valid=false} (its governance never applies).
   *
   * <p>Count-first: {@link #check} counts every divergence under {@link
   * MonitoredRule#GOV_VOTE_ORDER} and refuses the block only when that rule is enforced
   * (default-off, {@code -Dcardano.bean.govVoteOrder.blockEnforce=true}). An empty parent proposal
   * table disables the check (fail-open before the live GovState is seeded). Proposal return-
   * account membership is an enforced phase-1 rule in {@link #divergences}; {@code
   * VotingOnExpiredGovAction} and {@code InvalidPrevGovActionId} live in {@link GovStateChecks}
   * and the {@link MonitoredRule} rules.
   */
  public List<String> governanceDivergences(ConwayBlockBody body) {
    GovState gov = govStateSource == null ? null : govStateSource.get();
    if (gov == null) {
      return List.of(); // nothing wired → fail-open
    }
    java.util.Set<Governance.GovActionId> parent = gov.tabledProposals().keySet();
    if (parent.isEmpty()) {
      return List.of(); // not seeded → fail-open (as GovStateChecks.votesOnUnknownActions)
    }
    // The parent table plus the proposals of the transactions judged so far, in block order.
    java.util.Set<Governance.GovActionId> known = new java.util.HashSet<>(parent);
    List<String> out = new ArrayList<>();
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      if (!bt.decoded() || !bt.valid()) {
        continue; // undecodable: unknown, not empty (#undecodableSkipped); invalid: never applied
      }
      Governance.TxGovernance txGov = bt.tx().governance();
      if (txGov.isEmpty()) {
        continue;
      }
      for (int i = 0; i < txGov.proposals().size(); i++) {
        known.add(new Governance.GovActionId(bt.tx().txId(), i));
      }
      // Codex R9: the 64-char tx-id hex is formatted only when a governance check actually
      // fails — an empty divergence list formats nothing.
      List<GovStateChecks.Divergence> divergences =
          GovStateChecks.votesOnUnknownActions(txGov, known);
      if (divergences.isEmpty()) {
        continue;
      }
      String id = HEX.formatHex(bt.tx().txId());
      for (GovStateChecks.Divergence d : divergences) {
        out.add(id + ": " + d.rule() + " — " + d.detail());
      }
    }
    return out;
  }

  /**
   * As {@link #check(long, byte[], ConwayBlockBody)}, with no block hash — kept for every existing
   * caller/test that judges a block out of chain context (no hash to report). WS64: the live follow
   * path uses the 3-argument overload below so a rejection's forensics line can name the block.
   */
  public boolean check(long slot, ConwayBlockBody body) {
    return check(slot, null, body);
  }

  /**
   * As {@link #check(long, ConwayBlockBody)}, judging a closure-only leg (an Endorser Block's
   * transactions shown as its certifying block) with closure context: the ranking block's
   * block-level caps never apply to it (upstream measures {@code txSeqBlockBodyL} only).
   */
  public boolean check(long slot, ConwayBlockBody body, boolean closureOnly) {
    return check(slot, null, body, closureOnly);
  }

  /**
   * WS64 item 1: the block identity + era every rejection message below carries, so a human (or an
   * automated Koios cross-check) can find the exact block without re-deriving it from the slot
   * alone. {@code blockHash} is {@code null} for every pre-WS64 caller — reported as {@code
   * "unknown"} rather than silently omitted, so its absence is itself visible.
   */
  private String rejectionContext(long slot, byte[] blockHash) {
    String era = Era.forProtocolMajor(rulesForSlot(slot).major()).map(Enum::name).orElse("UNKNOWN");
    return "block="
        + (blockHash == null ? "unknown" : HEX.formatHex(blockHash))
        + " slot="
        + slot
        + " era="
        + era;
  }

  /** CN147: the phase-1 text of {@code BadInputsUTxO} (LedgerValidator#requireInputs). */
  private static final String BAD_INPUTS_MARKER = "input not found in UTxO";

  /** CN147: whether every phase-2 line is the "input state is incomplete" NOT JUDGED line. */
  private static boolean allIncompleteInputState(List<String> phase2) {
    for (String line : phase2) {
      if (!line.contains("phase-2 NOT JUDGED: input state is incomplete")) {
        return false;
      }
    }
    return true;
  }

  /**
   * Check an adopted block: in monitor mode, log any divergences and return {@code true} (allow
   * adoption); in enforce mode, throw {@link ValidationException} on the first divergence so the
   * follower rejects the block. Returns {@code true} when bean's phase-1 agrees with the network.
   * Phase-2 divergences are always logged; they additionally reject the block when phase-2
   * enforcement is configured (see {@link #setPhase2Enforce}), while a monitor-only construction
   * keeps trusting the chain's {@code is_valid} flag.
   *
   * @param blockHash the rejected/judged block's header hash, for the WS64 rejection forensics line
   *     — {@code null} when the caller has no block identity in scope (every pre-WS64 call site)
   */
  public boolean check(long slot, byte[] blockHash, ConwayBlockBody body) {
    return check(slot, blockHash, body, false);
  }

  /**
   * As {@link #check(long, byte[], ConwayBlockBody)}, judging a closure-only leg with closure
   * context when {@code closureOnly} (see {@link #check(long, ConwayBlockBody, boolean)}).
   */
  public boolean check(long slot, byte[] blockHash, ConwayBlockBody body, boolean closureOnly) {
    // PERF-ALLOC-R3-10: rejectionContext formats + rules-lookup only on the throwing paths below.
    blocksChecked++;
    int decoded = 0;
    int proposals = 0;
    int votes = 0;
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      if (bt.decoded()) {
        decoded++;
        Governance.TxGovernance gov = bt.tx().governance();
        proposals += gov.proposals().size();
        votes += gov.votes().size();
      }
    }
    transactionsChecked += decoded;
    PreDecodedHierarchy[] preDecodedHierarchies =
        new PreDecodedHierarchy[body.transactions().size()];
    LedgerValidator.PrevalidatedPhase2[] prevalidated =
        new LedgerValidator.PrevalidatedPhase2[body.transactions().size()];
    List<String> phase2 =
        phase2DivergencesOver(liveView, slot, body, preDecodedHierarchies, prevalidated);
    if (!phase2.isEmpty()) {
      LOG.log(
          System.Logger.Level.WARNING,
          "⚠ block phase-2 divergence at slot "
              + slot
              + " ("
              + phase2.size()
              + " tx"
              + (phase2.size() == 1 ? "" : "s")
              + (phase2Enforce ? ", REJECTING" : ", monitor-only")
              + "): "
              + String.join("; ", phase2));
    }
    // HE-C6: in phase-2 enforce mode, a recomputed-validity disagreement with the chain's is_valid
    // flag rejects the block (stop trusting the flag). Default-off (gated on HE-C5); the mempool
    // enforces phase-2 independently.
    // CN147: a transaction with a missing input is judged BadInputsUTxO in UTXO, before UTXOS is
    // reachable (Babbage Utxow.hs:381-404, Conway Utxo.hs:253). Phase 2 can only say "NOT JUDGED:
    // input state is incomplete" for it. The block is rejected either way (the PHASE2 refusal
    // below stays the verdict); when phase 1 itself refuses on the missing input, attribute the
    // rejection to phase 1 instead — judged first, as upstream. Same verdict, different cause.
    List<String> divergences = null;
    boolean phase1Leads = false;
    if (phase2Enforce && !phase2.isEmpty() && allIncompleteInputState(phase2)) {
      divergences = divergences(slot, body, preDecodedHierarchies, closureOnly, prevalidated);
      phase1Leads =
          enforce && divergences.stream().anyMatch(d -> d.contains(BAD_INPUTS_MARKER));
    }
    if (phase2Enforce && !phase2.isEmpty() && !phase1Leads) {
      holdIfParamsUnknown(slot, blockHash, phase2); // C5-PP B2: not a verdict, never "invalid"
      countPhase2BlockRefusal(body, phase2);
      lastRejectionCause = PHASE2_CAUSE; // WS64 — read by the follow loop's catch
      throw new ValidationException(
          "[rejection] cause="
              + PHASE2_CAUSE
              + " "
              + rejectionContext(slot, blockHash)
              + " switch=-D"
              + PHASE2_ENFORCE_PROPERTY
              + "=true (or the general "
              + GENERAL_KILL_SWITCH
              + ") (is_valid disagrees with bean's recomputed verdict): "
              + String.join("; ", phase2));
    }
    if (divergences == null) {
      divergences = divergences(slot, body, preDecodedHierarchies, closureOnly, prevalidated);
    }
    // GOV observability: governance txs are rare, so positively confirm bean's GOV rules actually
    // exercised real on-chain data and agreed — otherwise "no divergence" could merely mean no gov
    // tx flowed. This is the early-warning signal for the live verification of the GOV checks.
    // (Counted in the single pass above — see #undecodableSkipped.)
    if (proposals > 0 || votes > 0) {
      LOG.log(
          System.Logger.Level.WARNING,
          (divergences.isEmpty() ? "✓ GOV agree" : "⚠ GOV diverge")
              + " at slot "
              + slot
              + " ("
              + proposals
              + " proposal(s), "
              + votes
              + " voter(s))");
    }
    // HE-B3 / CN12: the state-dependent GOV check (a vote's action must exist when its transaction
    // runs, earlier transactions of the block included). Counted always under GOV_VOTE_ORDER;
    // refuses the block only when that default-off rule is enforced.
    List<String> govState = governanceDivergences(body);
    recordMonitored(MonitoredRule.GOV_VOTE_ORDER, votes, govState.size(), govState);
    if (!govState.isEmpty()) {
      boolean refuse = MonitoredRule.GOV_VOTE_ORDER.enforcementConfigured();
      LOG.log(
          System.Logger.Level.WARNING,
          "⚠ block GOV-state divergence at slot "
              + slot
              + " ("
              + govState.size()
              + (refuse ? ", REJECTING" : ", monitor-only")
              + "): "
              + String.join("; ", govState));
      if (refuse) {
        lastRejectionCause = MonitoredRule.GOV_VOTE_ORDER.name(); // WS64 — read by the follow loop
        throw new ValidationException(
            "[rejection] cause="
                + MonitoredRule.GOV_VOTE_ORDER.name()
                + " "
                + rejectionContext(slot, blockHash)
                + " switch=-D"
                + MonitoredRule.GOV_VOTE_ORDER.property()
                + "=false: "
                + String.join("; ", govState));
      }
    }
    phase1DivergenceTxs += divergences.size();
    if (divergences.isEmpty()) {
      return true;
    }
    // ProposalDepositIncorrect is excluded from phase-1 enforcement only when recurring
    // enactment (ratifyEnact) is disabled, when the served govActionDeposit may be stale; it is
    // enforced normally, like every other phase-1 rule, when ratifyEnact is enabled.
    List<String> enforceable =
        ratifyEnact
            ? divergences
            : divergences.stream().filter(d -> !d.contains("ProposalDepositIncorrect")).toList();
    boolean rejecting = enforce && !enforceable.isEmpty();
    LOG.log(
        System.Logger.Level.WARNING,
        "⚠ block phase-1 divergence at slot "
            + slot
            + " ("
            + divergences.size()
            + " tx"
            + (divergences.size() == 1 ? "" : "s")
            + (rejecting ? ", REJECTING" : ", monitor-only")
            + "): "
            + String.join("; ", divergences));
    if (rejecting) {
      holdIfParamsUnknown(slot, blockHash, enforceable); // C5-PP B2: not a verdict
      // WS64 item 1: this used to be a bare "adopted block fails phase-1 at slot N" — every tx id,
      // declared/computed value and rule name computed just above (into `enforceable`, already in
      // the WARNING log) was discarded before it reached the follow loop's catch, which is the only
      // place a human (or Koios cross-check) ever sees the exception's own message. Carry it, plus
      // the specific rule last known to have fired (lastMonitoredEnforcedCause — set a few lines up
      // in divergences() -> absorbMonitored, from the per-block LedgerValidator this call used)
      // when the divergence came from an opt-in MonitoredRule/L-SDH rather than an always-on
      // baseline phase-1 rule.
      String cause =
          lastMonitoredEnforcedCause != null ? lastMonitoredEnforcedCause : PHASE1_BASELINE_CAUSE;
      lastRejectionCause = cause; // WS64 — read by the follow loop's catch
      Optional<String> property = killSwitchPropertyFor(cause);
      throw new ValidationException(
          "[rejection] cause="
              + cause
              + " "
              + rejectionContext(slot, blockHash)
              + " switch="
              + (property.isPresent() ? "-D" + property.get() + "=false, or the general " : "")
              + GENERAL_KILL_SWITCH
              + ": "
              + String.join("; ", enforceable));
    }
    return false;
  }

  /**
   * C5-PP B2: the linear follow path's twin of {@link #judgeLeg}'s rule. {@link #check} is about to
   * refuse the block at {@code slot} for {@code divergences}; when the parameters of its epoch may
   * not be the chain's, that is not a verdict. The block is HELD: this throws with cause {@link
   * #PARAMS_UNKNOWN_CAUSE}, so it is not persisted and the follower fetches it again (as for any
   * refusal), but it is counted and reported as unjudged, never as invalid. Returns when the
   * parameters are known.
   */
  private void holdIfParamsUnknown(long slot, byte[] blockHash, List<String> divergences) {
    String uncertain = legParamsUncertainty(slot);
    if (uncertain == null) {
      return;
    }
    paramsUncertainUnjudged.increment();
    lastRejectionCause = PARAMS_UNKNOWN_CAUSE;
    throw new ValidationException(
        "[rejection] cause="
            + PARAMS_UNKNOWN_CAUSE
            + " "
            + rejectionContext(slot, blockHash)
            + " HELD, not a verdict: the protocol parameters this block is judged under may not be"
            + " the chain's ("
            + uncertain
            + "); the block is fetched again and stays held while the mark stands. A mark clears"
            + " on a rollback below its epoch. To adopt anyway: "
            + GENERAL_KILL_SWITCH
            + " (this path), -Dcardano.bean.multipeer.ledgerGate=monitor (the multi-peer gate)."
            + " Deleting "
            + StorageStage.PPARAMS_UNKNOWN_FILE
            + " does NOT adopt it: the same parameters then refuse it. "
            + divergences.size()
            + " divergence(s) under them, the first: "
            + divergences.get(0));
  }

  /** Blocks passed to {@link #check}. */
  public long blocksChecked() {
    return blocksChecked;
  }

  /** Decoded transactions in those blocks. Undecodable transactions are not counted. */
  public long transactionsChecked() {
    return transactionsChecked;
  }

  /**
   * Phase-1 divergence strings {@link #check} logged. Separate from the monitored-rule counters.
   */
  public long phase1DivergenceCount() {
    return phase1DivergenceTxs;
  }

  /**
   * Times {@code rule} actually compared a value on the block path, across every {@link #check}.
   */
  public synchronized long monitoredJudged(MonitoredRule rule) {
    return monitoredJudged.getOrDefault(rule, 0L);
  }

  /** Count-mode failures of {@code rule} across every {@link #check}. */
  public synchronized long monitoredDivergenceCount(MonitoredRule rule) {
    return monitoredDivergences.getOrDefault(rule, 0L);
  }

  /**
   * The first {@link #DIVERGENCE_DETAIL_CAP} count-mode failures of {@code rule}. The message
   * carries the tx id, or is block-scoped. Later failures are counted and not stored.
   */
  public synchronized List<String> monitoredDivergenceDetails(MonitoredRule rule) {
    return List.copyOf(monitoredDetails.getOrDefault(rule, List.of()));
  }

  public synchronized long scriptIntegrityJudged() {
    return scriptIntegrityJudged;
  }

  public synchronized long scriptIntegrityDivergenceCount() {
    return scriptIntegrityDivergences;
  }

  /** The first {@link #DIVERGENCE_DETAIL_CAP} integrity mismatches. The count is not capped. */
  public synchronized List<String> scriptIntegrityDivergenceDetails() {
    return List.copyOf(scriptIntegrityDetails);
  }

  public synchronized long scriptPlanJudged() {
    return scriptPlanJudged;
  }

  public synchronized long scriptPlanDivergenceCount() {
    return scriptPlanDivergences;
  }

  /** The first {@link #DIVERGENCE_DETAIL_CAP} script-plan failures. The count is not capped. */
  public synchronized List<String> scriptPlanDivergenceDetails() {
    return List.copyOf(scriptPlanDetails);
  }

  private void absorbMonitored(LedgerValidator validator) {
    // WS64: which individually-enforced MonitoredRule (or SCRIPT_INTEGRITY) last rejected a
    // transaction in the block pass that just ran — read BEFORE the per-block LedgerValidator is
    // discarded (see LedgerValidator#lastEnforcedCause). Overwritten on every divergencesOver call,
    // i.e. once per check(); check() reads it only on the path where it is about to reject, so a
    // rule enforced-but-not-ultimately-rejecting (general enforce off) is simply never read.
    validator
        .lastEnforcedBlockRejectionCause()
        .ifPresent(cause -> lastMonitoredEnforcedCause = cause);
    for (MonitoredRule rule : MonitoredRule.values()) {
      recordMonitored(
          rule,
          validator.monitoredJudged(rule),
          validator.monitoredDivergenceCount(rule),
          validator.monitoredDivergenceDetails(rule));
    }
    recordScriptIntegrity(
        validator.scriptIntegrityJudgedCount(),
        validator.scriptIntegrityDivergenceCount(),
        validator.scriptIntegrityDivergenceDetails());
    recordScriptPlan(
        validator.scriptPlanJudgedCount(),
        validator.scriptPlanDivergenceCount(),
        validator.scriptPlanDivergenceDetails());
  }

  /**
   * Lifetime fold of one rule. Package-visible so a test can feed 10k samples without a block.
   * Synchronized, with the readers above: D-BSIZE folds from the fetch thread while the ledger
   * gate's monitor worker folds the per-block rules.
   */
  synchronized void recordMonitored(
      MonitoredRule rule, long judged, long divergences, List<String> details) {
    if (judged == 0 && divergences == 0 && details.isEmpty()) {
      return;
    }
    monitoredJudged.merge(rule, judged, Long::sum);
    monitoredDivergences.merge(rule, divergences, Long::sum);
    if (!details.isEmpty()) {
      appendCapped(monitoredDetails.computeIfAbsent(rule, ignored -> new ArrayList<>()), details);
    }
  }

  synchronized void recordScriptIntegrity(long judged, long divergences, List<String> details) {
    scriptIntegrityJudged += judged;
    scriptIntegrityDivergences += divergences;
    appendCapped(scriptIntegrityDetails, details);
  }

  synchronized void recordScriptPlan(long judged, long divergences, List<String> details) {
    scriptPlanJudged += judged;
    scriptPlanDivergences += divergences;
    appendCapped(scriptPlanDetails, details);
  }

  /** Keep the first {@link #DIVERGENCE_DETAIL_CAP} samples. Later samples are dropped. */
  private static void appendCapped(List<String> dest, List<String> incoming) {
    if (incoming.isEmpty()) {
      return;
    }
    int room = DIVERGENCE_DETAIL_CAP - dest.size();
    if (room <= 0) {
      return;
    }
    dest.addAll(incoming.size() <= room ? incoming : incoming.subList(0, room));
  }
}
