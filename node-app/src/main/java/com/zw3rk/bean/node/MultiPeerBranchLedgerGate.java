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

import com.zw3rk.bean.consensus.ConsensusConstants;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * The multi-peer path's ledger gate on a candidate branch (finding <b>A1</b> of the 2026-09-08
 * adversarial review).
 *
 * <p><b>What A1 was.</b> {@code FullNodeMain} built and configured a {@link BlockValidator} and
 * handed it only to the <em>single-peer</em> follow, where it genuinely enforces — in enforce mode
 * {@code check()} throws and the block is never persisted. {@code followMultiPeer} took no
 * validator at all. Its branch builder checks fetched-block identity, body commitment, size and
 * wire strictness, and none of those establish transaction authorization or value conservation. A
 * candidate whose header and body commitments were sound but whose transactions broke a ledger rule
 * therefore reached {@code ReorgCoordinator.reorg} and changed canonical state unchecked.
 *
 * <p><b>What it judges.</b> Phase-1 and phase-2 (F-P2MULTI: bean recomputes each script verdict and
 * compares it with the block's {@code is_valid}), block by block through one threaded state,
 * exactly as the chain would apply the branch. Against which state:
 *
 * <ul>
 *   <li><b>Forward extension</b> — the candidate's common ancestor IS our current tip, so the live
 *       view is the ancestor view. The overwhelmingly common case.
 *   <li><b>A fork below the tip, or the bootstrap branch</b> (L-A1) — judged against the exact
 *       ancestor state reconstructed by {@link AnchoredBranchLedger}, the same machinery the
 *       single-peer window uses. On bootstrap the ancestor is the point the ledger is applied at
 *       (the snapshot anchor), and only when the branch names it as parent. When any state the
 *       branch needs is not retained at exactly that point — or no reconstruction is wired — the
 *       gate does <b>not</b> guess: it reports {@link Decision#STATE_UNAVAILABLE}, and enforce
 *       refuses rather than adopts unchecked. Known limit: a fork validator carries the protocol
 *       major enacted <em>now</em>, not at the ancestor (L-A4r).
 * </ul>
 *
 * <p>A block this gate cannot decode into a Conway-shaped body is likewise reported unavailable
 * rather than waved through as "no divergences found".
 *
 * <p><b>Posture.</b> {@code -Dcardano.bean.multipeer.ledgerGate=off|monitor|enforce}, default
 * {@code enforce} (C5, owner decision of 2026-11-14: "fix and flip everything"). Under enforce the
 * branch is judged on the follow thread <em>before</em> {@code ReorgCoordinator} publishes it, as
 * upstream's chain selection validates a candidate through the LedgerDB before it switches to it
 * (ouroboros-consensus {@code Storage/ChainDB/Impl/ChainSel.hs} at {@code
 * release-ouroboros-consensus-4.2.0.0}: {@code validateCandidate}, lines 1287-1347, runs {@code
 * LedgerDB.validateFork} and {@code switchTo} is its success action, line 898). A phase-1
 * divergence refuses; a phase-2 divergence refuses only when the phase-2 posture ({@code
 * -Dcardano.bean.phase2.enforce}, resolved into {@link BlockValidator#phase2Enforce}) enforces too.
 * A branch the gate cannot judge ({@link Decision#STATE_UNAVAILABLE}) is <em>held</em>, not
 * adopted; it is not a verdict on the branch: the executor reports it as {@link
 * ChainSelection.Outcome#HELD_UNJUDGED}, no peer is banned for it, nothing records it as invalid,
 * and the same branch is judged again when it is next a candidate. {@code monitor} (an explicit
 * opt-in now) logs the verdict and adopts anyway; that is persist-only, and is explicitly
 * <em>not</em> the same claim as having validated the branch. Before C5 monitor was the default,
 * so any peer could make a header-bound block that fails phase-1 canonical (it was judged only
 * after adoption, by the async worker below).
 *
 * <p><b>Why the default is NOT tied to {@code --enforce-validation}.</b> That flag is
 * <em>default-ON</em> ({@code NodeConfig}: {@code enforceValidation =
 * !isEnvFalse(BEAN_ENFORCE_VALIDATION)}; {@code --monitor} is the kill-switch). The gate mode is
 * its own property, so its escape hatch stays the one it always had ({@code =monitor}). An
 * operator who explicitly asks for {@code enforce} on a node with no {@link BlockValidator} never
 * has that request silently dropped — see {@link #requireValidatorUnderEnforce} and {@link
 * #requestedMode()}; the shipped default on such a node degrades with the loud "NOT INSTALLED"
 * line instead of refusing to boot, because there is then no ledger stage to enforce with in any
 * mode.
 *
 * <p><b>Adoption-latency samples.</b> {@code -Dcardano.bean.multipeer.ledgerGate.timing=true}
 * records gate total, phase-1, phase-2, and ancestor-state reconstruction. The property is
 * default-off. Unset, {@link #configure} installs no recorder and the judge calls are the untimed
 * ones. The samples never change a verdict.
 *
 * <p><b>Ancestor diagnostic.</b> {@code
 * -Dcardano.bean.multipeer.ledgerGate.ancestorDiag=true} names, on one {@code ancestorDiag} log
 * line per held fork, exactly which ancestor lookup failed ({@code utxo.handleAt}, {@code
 * accounts.lookupAt}, {@code governance.govStateAt}, {@code certs.certStateAt}, {@code
 * params.protocolParamsForEpoch}, {@code validator.forkForEpoch}, {@code params.uncertain}, the
 * slot→epoch schedule, or the wiring) and the retained range of every store at that moment (see
 * {@link AncestorDiag}). Default-off. Unset, no carrier is allocated and no store range is read;
 * the verdict detail is unchanged either way. Only {@code STATE_UNAVAILABLE} failures are
 * named: a branch held for another reason (an unjudgeable leg, a missing Endorser Block
 * closure, or blocks past the epoch boundary) logs no {@code ancestorDiag} line.
 *
 * <p><b>MONITOR is asynchronous.</b> The executor does not call {@link #validate} for MONITOR. It
 * pins the parent state, adopts, then {@link #enqueueMonitor} hands the chunk to one daemon worker.
 * The queue holds at most a quarter of this network's k blocks ({@link #monitorQueueBlockBudget()};
 * mainnet's via {@link #MONITOR_QUEUE_BLOCK_BUDGET} unless {@link #configure} is given the actual
 * network k), so a pin cannot sit until the settled frontier has passed it. Past that budget the
 * chunk is dropped and counted under {@link #MONITOR_DROPPED}. The follow thread never waits. A pin
 * whose settled frontier has moved past its parent by the time the worker gets to it is not judged:
 * that is {@link #MONITOR_STALE}, not a divergence — a flush that settles layers strictly below the
 * pin does not, by itself, make it stale. The same skip covers the live-copied DRep delegator
 * index, which has no historical snapshot. ENFORCE still calls {@link #validate} on the follow
 * thread, and a direct {@link #validate} stays synchronous in every mode so a caller that asks for
 * a verdict still gets one on this thread. OFF is not a gate: {@link #configure} returns null.
 *
 * <p><b>By design: a whole catch-up chunk can exceed the MONITOR budget.</b> {@code
 * ChainDbReorgExecutor.DEFAULT_MAX_ADOPT_CHUNK} bounds one forward catch-up adoption at 512 blocks
 * — sized for the follow's fetch budget, not for this queue. On preview (k=432, so {@link
 * #monitorQueueBlockBudget()} is 108), a 512-block catch-up chunk is already bigger than the WHOLE
 * queue budget, so {@link #offerWithinBudget} refuses it outright and it is dropped in full ({@link
 * #MONITOR_DROPPED}) — MONITOR judges nothing for that catch-up. This is accepted, not a defect:
 * the MONITOR queue exists to bound memory and lag behind the settled frontier during ordinary
 * following, not to guarantee soak coverage of a bulk catch-up; ENFORCE (synchronous, unbounded by
 * this queue) is unaffected, and a steady-state follow chunk is far below the budget.
 */
public final class MultiPeerBranchLedgerGate implements ChainDbReorgExecutor.BranchLedgerValidator {

  private static final System.Logger LOG =
      System.getLogger(MultiPeerBranchLedgerGate.class.getName());

  /** How the gate behaves when it disagrees, or cannot judge. */
  public enum Mode {
    /** Not consulted at all — the pre-A1 behaviour, for a path that deliberately wants it. */
    OFF,
    /** Judge and log; adopt regardless. Persist-only, not "validated". An explicit opt-in. */
    MONITOR,
    /**
     * The default (C5). Judge before adopting: a divergent candidate is refused, and one the gate
     * cannot judge is held (not adopted now, not a verdict, judged again when next a candidate).
     */
    ENFORCE;

    /**
     * Parse the {@code -D} property; unset, blank or unrecognised falls back to the safe default,
     * {@link #ENFORCE} (C5). Only {@code monitor} and {@code off} (or {@code false}) relax it.
     */
    public static Mode parse(String raw) {
      if (raw == null || raw.isBlank()) {
        return ENFORCE;
      }
      return switch (raw.trim().toLowerCase(Locale.ROOT)) {
        case "off", "false" -> OFF;
        case "monitor" -> MONITOR;
        default -> ENFORCE;
      };
    }
  }

  public static final String MODE_PROPERTY = "cardano.bean.multipeer.ledgerGate";

  /** Prometheus-free counter name. A full worker queue drops the chunk's blocks under this name. */
  public static final String MONITOR_DROPPED = "multipeer_gate_monitor_dropped";

  /**
   * Prometheus-free counter name. A pin whose settled frontier moved is not judged. Counted in
   * blocks, same as {@link #MONITOR_DROPPED}.
   */
  public static final String MONITOR_STALE = "multipeer_gate_monitor_stale";

  /**
   * Prometheus-free counter name. Blocks of a forward chunk that lie past the first epoch boundary
   * of the chunk and were therefore NOT judged by a caller that had already adopted them (MONITOR,
   * async or direct). Their state needs the epoch transition (reward payout, snapshot rotation,
   * enactment) applied to the state the blocks before them leave, which only the fold of those
   * blocks supplies. Counted in blocks. An enforcing caller never produces this: it judges the
   * chunk in legs ({@link #judgeablePrefix}) and a direct ENFORCE {@link #validate} of a chunk that
   * crosses refuses it instead.
   *
   * <p>FS-J2: a chunk that STARTS with the first block of an epoch is not this case. Its parent
   * state is the state the ledger holds, and the judge is shown that state after the transition
   * ({@link BlockValidator#setTickedLedger}); see {@link #boundaryAbstained()} for what stays
   * unjudged there. One exception is counted here, in blocks: a first leg of an epoch for which no
   * verdict can be formed at all (a judge without a view of the state after the transition, on a
   * leg that registers a pool whose registration the transition changes; see {@link
   * BlockValidator.BranchJudgement#unjudgeable}).
   */
  public static final String BOUNDARY_UNJUDGED = "multipeer_gate_boundary_unjudged";

  /**
   * Prometheus-free counter name. Chunks and branches that came back clean but had blocks left
   * unjudged by an epoch boundary ({@link #BOUNDARY_UNJUDGED}). They are NOT counted in {@link
   * #validatedBranches()}: a branch with unjudged blocks was not validated, and the owner reads the
   * validated count as the C5 evidence. Counted in chunks/branches, not blocks.
   */
  public static final String VALIDATED_PARTIAL = "multipeer_gate_validated_partial";

  /**
   * The default budget: mainnet k ({@link ConsensusConstants#MAINNET_SECURITY_PARAM_K}) over four.
   * Used only by the overloads and constructors that are not told the network's actual k (tests,
   * and a harness with no genesis). K-KPARAM (WS33 stale-pin review): production installs the queue
   * through the 5-arg {@link #configure(BlockValidator, Mode, boolean, AnchoredBranchLedger, int)}
   * overload with THIS network's resolved k instead — mainnet's k/4 (540) exceeds preview's whole k
   * (432), so a mainnet-sized budget on preview could hold more than the entire volatile window.
   */
  static final int MONITOR_QUEUE_BLOCK_BUDGET = ConsensusConstants.MAINNET_SECURITY_PARAM_K / 4;

  private final BlockValidator validator;
  private final Mode mode;
  private final boolean strictWireEnforce;
  private final AnchoredBranchLedger ancestors;

  /** Null unless {@link MultiPeerGateTiming#PROPERTY} was true at {@link #configure}. */
  private final MultiPeerGateTiming timing;

  /**
   * Blocks allowed to wait: a quarter of the network k this gate was configured with (never less
   * than 1). One waiting chunk still takes one queue slot; this is what rejects a large chunk.
   */
  private final int queueBlockBudget;

  private final AtomicLong validated = new AtomicLong();
  private final AtomicLong validatedPartial = new AtomicLong();
  private final AtomicLong divergent = new AtomicLong();
  private final AtomicLong phase2Divergent = new AtomicLong();
  private final AtomicLong unavailable = new AtomicLong();
  private final AtomicLong refused = new AtomicLong();
  private final AtomicLong dropped = new AtomicLong();
  private final AtomicLong stale = new AtomicLong();
  private final AtomicLong boundaryUnjudged = new AtomicLong();
  private final AtomicLong boundaryAbstained = new AtomicLong();
  private final AtomicLong closureHeldBack = new AtomicLong();

  /** Blocks the worker actually judged. Not incremented for a stale pin or a drop. */
  private final AtomicLong judged = new AtomicLong();

  private final AtomicLong workerFaults = new AtomicLong();

  /**
   * T2: set once when the MONITOR worker hit an {@link Error} that is not a fatal JVM fault. The
   * monitor is a diagnostic; a bug in it must not cost leader slots. Once set, nothing more is
   * captured or judged (adoption goes on unjudged) until a restart.
   */
  private volatile boolean monitorDisabled;

  /**
   * Jobs accepted onto the queue. Paired with {@link #finished} so a test can wait for the drain.
   */
  private final AtomicLong accepted = new AtomicLong();

  private final AtomicLong finished = new AtomicLong();

  private final ArrayBlockingQueue<MonitorJob> queue;
  private final Object budgetLock = new Object();

  /** Blocks currently in {@link #queue}. Guarded by {@link #budgetLock}. */
  private int queuedBlocks;

  /**
   * Short-lived memo of {@link BlockView}s decoded by {@link #judgeablePrefix(List)} for the
   * current forward chunk so {@link #decodeBranch} consumes and removes them without decoding each
   * {@link ReorgCoordinator.ForkBlock#rawBlock()} a second time (S8-R5-C1).
   */
  private final Map<ReorgCoordinator.ForkBlock, BlockView> prefixDecodedViews =
      new IdentityHashMap<>();

  private final AtomicBoolean workerStarted = new AtomicBoolean();
  private volatile Thread worker;
  private volatile boolean closed;

  /** Null in production. A harness may observe verdicts; the gate itself keeps none. */
  private volatile Consumer<Verdict> asyncVerdictSink;

  private record MonitorJob(
      LedgerPoint ancestor,
      boolean forwardExtend,
      List<ReorgCoordinator.ForkBlock> branch,
      BlockValidator pinned,
      BooleanSupplier stale) {}

  public MultiPeerBranchLedgerGate(BlockValidator validator, Mode mode, boolean strictWireEnforce) {
    this(validator, mode, strictWireEnforce, null);
  }

  /**
   * @param ancestors reconstructs the exact ancestor state for a fork below the tip or a bootstrap
   *     branch (L-A1); null keeps those branches {@link Decision#STATE_UNAVAILABLE}
   */
  public MultiPeerBranchLedgerGate(
      BlockValidator validator,
      Mode mode,
      boolean strictWireEnforce,
      AnchoredBranchLedger ancestors) {
    this(validator, mode, strictWireEnforce, ancestors, null);
  }

  private MultiPeerBranchLedgerGate(
      BlockValidator validator,
      Mode mode,
      boolean strictWireEnforce,
      AnchoredBranchLedger ancestors,
      MultiPeerGateTiming timing) {
    this(
        validator,
        mode,
        strictWireEnforce,
        ancestors,
        timing,
        ConsensusConstants.MAINNET_SECURITY_PARAM_K);
  }

  /**
   * @param securityParamK this network's resolved k (K-KPARAM); bounds the MONITOR queue to k/4
   */
  private MultiPeerBranchLedgerGate(
      BlockValidator validator,
      Mode mode,
      boolean strictWireEnforce,
      AnchoredBranchLedger ancestors,
      MultiPeerGateTiming timing,
      int securityParamK) {
    this.validator = validator;
    this.mode = mode;
    this.strictWireEnforce = strictWireEnforce;
    this.ancestors = ancestors;
    this.timing = timing;
    this.queueBlockBudget = Math.max(1, securityParamK / 4);
    this.queue = new ArrayBlockingQueue<>(queueBlockBudget);
  }

  /** The configured mode, read once from {@link #MODE_PROPERTY}. */
  public static Mode configuredMode() {
    return Mode.parse(System.getProperty(MODE_PROPERTY));
  }

  /**
   * The mode the operator asked for by name, or null when {@link #MODE_PROPERTY} is unset or blank
   * (the shipped default applies). Only an explicit request is held to {@link
   * #requireValidatorUnderEnforce}: with the default now {@link Mode#ENFORCE}, a node that wires no
   * {@link BlockValidator} at all (a pure relay with no UTxO view) degrades with the "NOT INSTALLED"
   * line as it did under the old default, instead of refusing to boot.
   */
  public static Mode requestedMode() {
    return requestedMode(System.getProperty(MODE_PROPERTY));
  }

  /** {@link #requestedMode()} over an explicit raw value (the test seam). */
  static Mode requestedMode(String raw) {
    return raw == null || raw.isBlank() ? null : Mode.parse(raw);
  }

  /**
   * The fatal-boot message for an {@code enforce} request that cannot be installed. Mirrors {@link
   * EnforcementPosture#unwiredUnderEnforceMessage}: a safety gate that is silently not installed is
   * the same class of defect as a monitor that reads as enforce.
   */
  public static String enforceRequestedButUninstallableMessage() {
    return "-D"
        + MODE_PROPERTY
        + "=enforce was requested, but no BlockValidator is wired on the follow path, so the"
        + " multi-peer branch ledger gate cannot be installed at all and EVERY candidate branch"
        + " would be adopted with no ledger stage whatsoever — refusing to boot rather than"
        + " silently dropping an enforcement request. Boot without it on purpose with -D"
        + MODE_PROPERTY
        + "=monitor (or =off).";
  }

  /**
   * Fail closed on an {@code enforce} request the wiring cannot honour. {@link Mode#MONITOR} and
   * {@link Mode#OFF} degrade quietly (the boot log and the posture banner both report it); only an
   * explicit {@code enforce} aborts the boot. The boot passes {@link #requestedMode()}, not {@link
   * #configuredMode()}: since C5 enforce is also the default, and the default degrades like the old
   * one did (no validator means no ledger stage in any mode).
   *
   * @param mode the gate mode the operator asked for by name (null when none was)
   * @param validatorWired whether a {@link BlockValidator} exists to judge branches with
   */
  public static void requireValidatorUnderEnforce(Mode mode, boolean validatorWired) {
    if (mode == Mode.ENFORCE && !validatorWired) {
      throw new IllegalStateException(enforceRequestedButUninstallableMessage());
    }
  }

  /**
   * The production install decision, factored out of {@code FullNodeMain} so that a test drives the
   * same code the node boots with rather than a re-implementation of it. Returns the gate to
   * install, or {@code null} when none is installed (no validator, or {@link Mode#OFF}). It does
   * not decide whether a missing validator aborts the boot: an explicit {@code enforce} request is
   * held to {@link #requireValidatorUnderEnforce} at the boot site ({@code
   * MultiPeerFollowBoot#configuredGate}, {@code BootServices#printEnforcementPosture}), because the
   * mode passed here is the resolved one and, since C5, the default resolves to enforce too.
   */
  public static MultiPeerBranchLedgerGate configure(
      BlockValidator validator, Mode mode, boolean strictWireEnforce) {
    return configure(validator, mode, strictWireEnforce, null);
  }

  /**
   * As {@link #configure(BlockValidator, Mode, boolean)}, with ancestor-state reconstruction.
   * Bounds the MONITOR queue to mainnet k / 4 ({@link #MONITOR_QUEUE_BLOCK_BUDGET}) — a caller that
   * does not know the network (every existing test, and a harness with no genesis) gets mainnet's,
   * never a smaller network's, so it never under-bounds a network it cannot name. A production
   * install should use the {@code securityParamK} overload below with the network's own resolved k
   * instead.
   */
  public static MultiPeerBranchLedgerGate configure(
      BlockValidator validator,
      Mode mode,
      boolean strictWireEnforce,
      AnchoredBranchLedger ancestors) {
    return configure(
        validator, mode, strictWireEnforce, ancestors, ConsensusConstants.MAINNET_SECURITY_PARAM_K);
  }

  /**
   * As {@link #configure(BlockValidator, Mode, boolean, AnchoredBranchLedger)}, with the network's
   * OWN resolved Ouroboros k (K-KPARAM; see {@link SecurityParam#resolve}) bounding the MONITOR
   * queue to a quarter of it. WS33 stale-pin review: mainnet's k/4 (540) exceeds preview's whole k
   * (432), so a fixed mainnet-sized budget would let the queue on preview hold more than the entire
   * volatile window — install this overload, not the mainnet-defaulted one, wherever the network is
   * known.
   *
   * @param securityParamK this network's k, resolved the same way {@code
   *     MultiPeerConfig.Builder#securityParamK} is (e.g. read back off {@code
   *     ChainDb#maxRollbackDepth()} rather than re-derived, so the gate's budget cannot drift from
   *     the store's own bound)
   */
  public static MultiPeerBranchLedgerGate configure(
      BlockValidator validator,
      Mode mode,
      boolean strictWireEnforce,
      AnchoredBranchLedger ancestors,
      int securityParamK) {
    if (validator == null || mode == Mode.OFF) {
      return null;
    }
    MultiPeerGateTiming samples = MultiPeerGateTiming.enabled() ? new MultiPeerGateTiming() : null;
    return new MultiPeerBranchLedgerGate(
        validator, mode, strictWireEnforce, ancestors, samples, securityParamK);
  }

  /**
   * The boot line for {@link #configure}'s outcome. Every outcome gets one, including the two that
   * used to be silent (no validator ⇒ no gate; {@code off} ⇒ no gate): an operator must be able to
   * see from the log alone whether any ledger stage stands between a fetched branch and canonical
   * publication on this path.
   */
  public static String installReport(Mode mode, boolean validatorWired) {
    if (!validatorWired) {
      return "⚠ multi-peer branch ledger gate NOT INSTALLED (A1): no BlockValidator is wired on the"
          + " follow path, so every candidate branch is adopted with NO ledger stage at all."
          + " -D"
          + MODE_PROPERTY
          + "="
          + mode.name().toLowerCase(Locale.ROOT)
          + " is inert here.";
    }
    return switch (mode) {
      case OFF ->
          "⚠ multi-peer branch ledger gate OFF by -D"
              + MODE_PROPERTY
              + "=off (A1): candidate branches are adopted with no ledger stage.";
      case MONITOR ->
          "⚠ multi-peer branch ledger gate: MONITOR (A1) by -D"
              + MODE_PROPERTY
              + "=monitor — judges each branch it holds the state"
              + " for (phase-1 + phase-2) and LOGS divergences, then ADOPTS it anyway."
              + " Persist-only; this is not a claim"
              + " that the branch was validated. Unset it (or =enforce) to judge before adopting.";
      case ENFORCE ->
          "🔒 multi-peer branch ledger gate: ENFORCE (A1, the default since C5) — judges each"
              + " branch before adopting it and refuses a divergent one; a branch it cannot judge"
              + " (a fork or bootstrap branch whose exact ancestor ledger state is not retained, an"
              + " Endorser Block closure not held) is HELD — not adopted, not marked invalid, no"
              + " peer banned — and judged again when it is next a candidate."
              + " -D"
              + MODE_PROPERTY
              + "=monitor restores adopt-then-judge.";
    };
  }

  public Mode mode() {
    return mode;
  }

  /** Samples for this gate, or null when the timing flag was off at {@link #configure}. */
  public MultiPeerGateTiming timing() {
    return timing;
  }

  /** Round 11 item 3: the executor's hook for the per-interval gate summary line. */
  @Override
  public MultiPeerGateTiming gateTiming() {
    return timing;
  }

  public long validatedBranches() {
    return validated.get();
  }

  /**
   * Clean verdicts that left blocks unjudged past an epoch boundary; excluded from {@link
   * #validatedBranches()}. The counter name is {@link #VALIDATED_PARTIAL}.
   */
  public long validatedPartialBranches() {
    return validatedPartial.get();
  }

  public long divergentBranches() {
    return divergent.get();
  }

  /** Branches with at least one phase-2 ({@code is_valid}) divergence — soak evidence. */
  public long phase2DivergentBranches() {
    return phase2Divergent.get();
  }

  public long unavailableBranches() {
    return unavailable.get();
  }

  public long refusedBranches() {
    return refused.get();
  }

  /**
   * Blocks dropped because the monitor queue was full. The counter name is {@link
   * #MONITOR_DROPPED}.
   */
  public long monitorDropped() {
    return dropped.get();
  }

  /**
   * Blocks not judged because the pin's settled store moved after the hand-off. The counter name is
   * {@link #MONITOR_STALE}.
   */
  public long monitorStale() {
    return stale.get();
  }

  /**
   * Blocks not judged because they lie past the first epoch boundary of their chunk. The counter
   * name is {@link #BOUNDARY_UNJUDGED}.
   */
  public long boundaryUnjudged() {
    return boundaryUnjudged.get();
  }

  /**
   * FS-J2: rule judgements left out, in the chunks this gate judged, because they read state an
   * epoch transition changes and that state was not known after the transition (see {@link
   * BlockValidator#boundaryAbstained()}, whose log line names them; the counter name is {@link
   * BlockValidator#BOUNDARY_ABSTAINED}). A synchronous judge leaves out only what the boundary's
   * governance outcome can still move. The async MONITOR worker judges after the tip has moved and
   * cannot be shown the state after the transition, so for the first leg of an epoch it leaves out
   * every withdrawal amount too.
   */
  public long boundaryAbstained() {
    return boundaryAbstained.get();
  }

  /**
   * P10: branches not judged because a block of theirs certifies an Endorser Block whose closure
   * was not held ({@link AnchoredBranchLedger.Outcome#CLOSURE_NOT_HELD}). Each is also counted in
   * {@link #unavailableBranches()}, and under ENFORCE in {@link #refusedBranches()}. A branch that
   * waits for its closure is counted once per attempt.
   *
   * <p>X20: also forward chunks whose blocks after such a block were handed to this gate and not
   * judged: by a direct caller that did not cut the chunk ({@link #judgeablePrefix(List)}; ENFORCE
   * then refuses, and counts it in those two counters as well), or after adoption by the MONITOR
   * worker. A chunk the executor or the settled stage cut at that block is not counted: its rest is
   * judged next round. Exported on {@code /metrics}. A direct ENFORCE call refused because its
   * first block certifies a closure of the epoch before is not counted here either: that closure is
   * held.
   */
  public long closureHeldBackBranches() {
    return closureHeldBack.get();
  }

  /**
   * The leading blocks of a forward chunk that can be judged in one piece: those in the epoch of
   * the first block (see {@link BlockValidator#epochLegLength}). The executor and the settled
   * catch-up stage cut a chunk here when the gate enforces, fold the leg, and judge the rest
   * against the real state after the boundary. A fork below the tip is judged block by block from a
   * reconstructed ancestor and is not cut.
   */
  @Override
  public int judgeablePrefix(boolean forwardExtend, long[] slots) {
    if (!forwardExtend || validator == null || slots.length < 2) {
      return slots.length;
    }
    return Math.max(1, validator.epochLegLength(slots));
  }

  /**
   * X20: the leading blocks of a fetched forward chunk this gate can judge in one piece: those of
   * {@link #judgeablePrefix(boolean, long[])}, and on a node that folds certified Endorser Block
   * closures, at most up to and including the first block whose effect on the state depends on what
   * its adoption obtains, chiefly one that certifies a closure bean does not hold ({@link
   * BranchClosures#forward}). Owner ruling of 2026-10-14: the executor and the settled catch-up
   * stage adopt that leg, the adopting fold obtains the closure, and the rest is judged next round
   * on the state it leaves; the live fold is never held. A first block that certifies a held
   * closure announced in the epoch before it is such a leg too (see {@link
   * BlockValidator#firstClosureAlone}). Without closures this is the slot cut.
   */
  @Override
  public int judgeablePrefix(List<ReorgCoordinator.ForkBlock> chunk) {
    long[] slots = new long[chunk.size()];
    for (int i = 0; i < slots.length; i++) {
      slots[i] = chunk.get(i).point().slot();
    }
    int leg = judgeablePrefix(true, slots);
    BranchClosures leios = forwardClosures();
    if (leios == null || leg < 2) {
      return leg;
    }
    List<BlockValidator.BranchBlock> links = new ArrayList<>(leg);
    List<BlockView> views = new ArrayList<>(leg);
    for (int i = 0; i < leg; i++) {
      ReorgCoordinator.ForkBlock fb = chunk.get(i);
      BlockView view;
      try {
        view = BlockView.decode(fb.rawBlock());
      } catch (RuntimeException undecodable) {
        return leg; // validate reports the chunk unavailable; the cut adds nothing to that
      }
      views.add(view);
      links.add(
          new BlockValidator.BranchBlock(
              fb.point().slot(), fb.point().hash(), null, BranchClosures.linkOf(view)));
    }
    int cut =
        Math.max(
            1,
            Math.min(
                leg,
                leios.forwardJudgeable(
                    forwardAnchor(null, chunk),
                    links,
                    validator == null ? null : validator.epochOfSlot())));
    synchronized (prefixDecodedViews) {
      if (prefixDecodedViews.size() > 4096) {
        prefixDecodedViews.clear();
      }
      for (int i = 0; i < cut; i++) {
        prefixDecodedViews.put(chunk.get(i), views.get(i));
      }
    }
    return cut;
  }

  int prefixDecodedViewCountForTest() {
    synchronized (prefixDecodedViews) {
      return prefixDecodedViews.size();
    }
  }

  private void evictPrefixDecodedViews(List<ReorgCoordinator.ForkBlock> branch) {
    synchronized (prefixDecodedViews) {
      for (ReorgCoordinator.ForkBlock fb : branch) {
        prefixDecodedViews.remove(fb);
      }
    }
  }

  /**
   * X20: the closures the forward judge folds. The same object the fork judge folds with ({@link
   * AnchoredBranchLedger#closures}): present exactly where adoption folds certified closures.
   */
  private BranchClosures forwardClosures() {
    return ancestors == null ? null : ancestors.closures();
  }

  /**
   * The parent of a forward chunk: {@code ancestor}, our tip, when the caller named it; otherwise
   * the first block's parent hash, at the slot before that block. The slot reads the work-reuse set
   * as of the parent: every mark on our chain lies at or below it, and none of the chunk's does.
   */
  private static LedgerPoint forwardAnchor(
      LedgerPoint ancestor, List<ReorgCoordinator.ForkBlock> chunk) {
    if (ancestor != null) {
      return ancestor;
    }
    ReorgCoordinator.ForkBlock first = chunk.get(0);
    return new LedgerPoint(first.point().slot() - 1, first.stored().prevHash());
  }

  /** Log, once per chunk, the blocks past a closure that is not held which were not judged. */
  private void noteClosureUnjudged(int unjudged, int chunkSize) {
    closureHeldBack.incrementAndGet();
    LOG.log(
        System.Logger.Level.WARNING,
        "multi-peer gate: "
            + unjudged
            + " of "
            + chunkSize
            + " block(s) of a forward chunk were not judged: they follow a block that certifies"
            + " an Endorser Block whose closure bean does not hold, so their state is not known"
            + " here. Not judged, not a divergence.");
  }

  /**
   * The verdict for a direct forward call whose chunk goes on past a block whose closure is not
   * held: ENFORCE does not adopt what it did not judge.
   */
  private static final String CLOSURE_CUT_DETAIL =
      "the chunk goes on past a block that certifies an Endorser Block whose closure bean does not"
          + " hold, so the blocks after it cannot be judged before that block is adopted (judge the"
          + " chunk up to that block, adopt it, then judge the rest; a bounded fetch of the closure"
          + " was started)";

  /**
   * The verdict for a direct forward call whose first block certifies a closure announced in the
   * epoch before it (see {@link BlockValidator#firstClosureAlone}): ENFORCE does not adopt blocks
   * judged on a state that lacks that closure's account, certificate and governance effects.
   */
  private static final String CLOSURE_OF_EPOCH_BEFORE_DETAIL =
      "the chunk's first block certifies an Endorser Block announced in the epoch before it, whose"
          + " closure is applied before that block's fold crosses the epoch boundary, so the"
          + " account, certificate and governance state the blocks after it are judged on exists"
          + " only once that block is adopted (judge the first block alone, adopt it, then judge"
          + " the rest)";

  /** Blocks the worker judged. A stale or dropped block is not included. */
  public long monitorJudged() {
    return judged.get();
  }

  /** This instance's queue budget in blocks: a quarter of the network k it was configured with. */
  public int monitorQueueBlockBudget() {
    return queueBlockBudget;
  }

  /** True after the MONITOR worker disabled itself on a non-VM Error (T2). */
  public boolean monitorDisabled() {
    return monitorDisabled;
  }

  /** Throws on the worker. Counted and logged, never handed back to the follow thread. */
  public long monitorWorkerFaults() {
    return workerFaults.get();
  }

  @Override
  public boolean judgesAfterAdopt() {
    return mode == Mode.MONITOR;
  }

  @Override
  public Object captureForMonitor(
      LedgerPoint ancestor, boolean forwardExtend, List<ReorgCoordinator.ForkBlock> branch) {
    if (closed
        || monitorDisabled
        || mode != Mode.MONITOR
        || validator == null
        || branch == null
        || branch.isEmpty()) {
      return null;
    }
    // Forward: pin the parent now, while it is still the tip. The staleness supplier is snapshotted
    // at the same moment. A rollback keeps the raw blocks; the worker reconstructs the anchored
    // state and does not read the live tip. WS57 L2c: without a real UTxO pin wired,
    // captureParentFork falls back to the live view (a target that keeps moving until the worker
    // gets to it) and now says so loudly (a WARNING), instead of silently — see its javadoc.
    if (forwardExtend
        && ancestor != null
        && ancestors != null
        && !ancestors.liveStateAt(ancestor)) {
      publishVerdict(unavailableVerdict("derived ledger has not applied the monitor parent", true));
      return null;
    }
    BooleanSupplier pinStale = forwardExtend ? validator.parentPinStaleAt(ancestor) : null;
    BlockValidator pinned = forwardExtend ? validator.captureParentFork(ancestor) : null;
    if (forwardExtend
        && ancestor != null
        && ancestors != null
        && !ancestors.liveStateAt(ancestor)) {
      publishVerdict(unavailableVerdict("derived ledger moved while pinning the monitor parent", true));
      return null;
    }
    return new MonitorJob(ancestor, forwardExtend, List.copyOf(branch), pinned, pinStale);
  }

  @Override
  public void enqueueMonitor(Object capture) {
    if (closed || monitorDisabled || !(capture instanceof MonitorJob job)) {
      return;
    }
    ensureWorker();
    // Count the job before the offer so a worker that finishes it cannot look "drained" early.
    accepted.incrementAndGet();
    if (closed || !offerWithinBudget(job)) {
      accepted.decrementAndGet();
      evictPrefixDecodedViews(job.branch());
      if (!closed) {
        dropped.addAndGet(job.branch().size());
        LOG.log(
            System.Logger.Level.WARNING,
            MONITOR_DROPPED
                + " "
                + job.branch().size()
                + " (queue full; the follow thread did not wait)");
      }
      return;
    }
    // T2: the worker may have disabled the monitor between the guard and the offer, after its
    // final drain; re-check like `closed`, so the job is not stranded in a dead queue.
    if ((closed || monitorDisabled) && queue.remove(job)) {
      releaseBudget(job);
      evictPrefixDecodedViews(job.branch());
      dropped.addAndGet(job.branch().size());
      finished.incrementAndGet();
    }
  }

  /** False when {@code job} would push the waiting blocks past {@link #queueBlockBudget}. */
  private boolean offerWithinBudget(MonitorJob job) {
    int blocks = job.branch().size();
    synchronized (budgetLock) {
      if (blocks > queueBlockBudget || queuedBlocks + blocks > queueBlockBudget) {
        return false;
      }
      if (!queue.offer(job)) {
        return false;
      }
      queuedBlocks += blocks;
      return true;
    }
  }

  private void releaseBudget(MonitorJob job) {
    synchronized (budgetLock) {
      queuedBlocks -= job.branch().size();
      if (queuedBlocks < 0) {
        queuedBlocks = 0;
      }
    }
  }

  /**
   * Wait until every accepted chunk has been judged or dropped. A timeout returns false and does
   * not change the counters. ENFORCE never enqueues, so this returns immediately.
   */
  public boolean awaitMonitor(Duration timeout) throws InterruptedException {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (accepted.get() != finished.get()) {
      if (System.nanoTime() >= deadline) {
        return false;
      }
      Thread.sleep(10);
    }
    return true;
  }

  /** Observe worker verdicts. Production leaves this unset and retains no verdict text. */
  public void setAsyncVerdictSink(Consumer<Verdict> sink) {
    this.asyncVerdictSink = sink;
  }

  /**
   * Stop the worker. The current chunk may finish; anything still queued is dropped and counted. A
   * worker that does not stop within 200 ms is left as a daemon — shutdown abandons it.
   */
  public void close() {
    closed = true;
    Thread running = worker;
    if (running != null) {
      running.interrupt();
      try {
        running.join(200);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
    }
    MonitorJob job;
    while ((job = queue.poll()) != null) {
      releaseBudget(job);
      evictPrefixDecodedViews(job.branch());
      dropped.addAndGet(job.branch().size());
      finished.incrementAndGet();
    }
    synchronized (prefixDecodedViews) {
      prefixDecodedViews.clear();
    }
  }

  private void ensureWorker() {
    if (!workerStarted.compareAndSet(false, true)) {
      return;
    }
    Thread thread = new Thread(this::runWorker, MONITOR_WORKER_NAME);
    thread.setDaemon(true);
    // WS78/T2: the async MONITOR worker is node-wide. A RuntimeException in a job is counted and
    // the worker goes on (below); a VirtualMachineError other than StackOverflowError is counted
    // and then halts the node; any other Error is counted and disables the monitor (a diagnostic
    // must not cost leader slots; same policy as RatifyEnactShadow).
    thread.setUncaughtExceptionHandler(NodeFatal.HANDLER);
    worker = thread;
    thread.start();
  }

  /** The MONITOR worker's thread name (thread dumps, {@link StrayInterrupt}'s count). */
  static final String MONITOR_WORKER_NAME = "multipeer-gate-monitor";

  private void runWorker() {
    // The worker stops on `closed` ({@link #close} sets it, then interrupts the poll). It used to
    // stop on ANY interrupt too (an isInterrupted() loop guard), and nothing restarts it, so a
    // stray interrupt (lode/postmortem/2026-11-21-lsm-shared-arena-close-interrupts-reader.md)
    // ended MONITOR judging for good with no log line. Absorbed now (cleared, counted, logged).
    while (!closed) {
      if (!StrayInterrupt.absorbPending(MONITOR_WORKER_NAME, !closed)) {
        break;
      }
      MonitorJob job;
      try {
        job = queue.poll(200, TimeUnit.MILLISECONDS);
      } catch (InterruptedException interrupted) {
        if (!StrayInterrupt.absorb(MONITOR_WORKER_NAME, !closed)) {
          break; // close(): the queue is drained there
        }
        continue;
      }
      if (job == null) {
        continue;
      }
      releaseBudget(job);
      try {
        judgeJob(job);
      } catch (Throwable thrown) {
        workerFaults.incrementAndGet();
        evictPrefixDecodedViews(job.branch()); // the job that threw leaves no decoded views behind
        if (thrown instanceof VirtualMachineError fatal
            && !(thrown instanceof StackOverflowError)) {
          throw fatal; // WS78: counted, then the thread's NodeFatal handler halts the node
        }
        if (thrown instanceof Error broken) {
          disableMonitor(broken);
          break;
        }
        LOG.log(
            System.Logger.Level.WARNING,
            "multi-peer branch ledger gate async worker fault (counted, not propagated): " + thrown,
            thrown);
      } finally {
        finished.incrementAndGet();
      }
    }
  }

  /** T2: switch the monitor off for good, once, and keep the node running. */
  private void disableMonitor(Throwable cause) {
    if (monitorDisabled) {
      return;
    }
    monitorDisabled = true;
    LOG.log(
        System.Logger.Level.ERROR,
        "multi-peer branch ledger gate MONITOR disabled: the async worker threw "
            + cause
            + "; nothing more is judged until a restart (the node itself carries on)",
        cause);
    MonitorJob job;
    while ((job = queue.poll()) != null) {
      releaseBudget(job);
      evictPrefixDecodedViews(job.branch());
      dropped.addAndGet(job.branch().size());
      finished.incrementAndGet();
    }
  }

  private void judgeJob(MonitorJob job) {
    if (!job.forwardExtend()) {
      // Fork below the tip / bootstrap: AnchoredBranchLedger reconstructs the exact ancestor state
      // itself (no live pin to go stale), so the once-per-chunk shape stays correct here.
      judged.addAndGet(job.branch().size());
      long started = System.nanoTime();
      try {
        publishVerdict(validateNow(job.ancestor(), false, job.branch(), job.pinned(), true));
      } finally {
        if (timing != null) {
          timing.addGateTotal(System.nanoTime() - started);
        }
      }
      return;
    }
    judgeForwardExtendAsync(job);
  }

  /**
   * WS57 L2a: forward-extend MONITOR judging, re-checking {@code job.stale()} before EVERY block
   * instead of once for the whole chunk (see {@link BlockValidator#judgeBranchFromLiveTip(List,
   * BooleanSupplier, MultiPeerGateTiming)}). A chunk can be up to a quarter of the network's k
   * blocks, and judging it takes real time on this one worker thread; re-checking per block bounds
   * how much state movement a stale pin can hide inside a single chunk to at most one block's
   * worth, instead of the whole chunk's.
   */
  private void judgeForwardExtendAsync(MonitorJob job) {
    List<ReorgCoordinator.ForkBlock> branch = job.branch();
    BranchClosures leios = forwardClosures();
    List<BlockValidator.BranchBlock> blocks;
    try {
      blocks = decodeBranch(branch, leios != null);
    } catch (UndecodableBranch undecodable) {
      judged.addAndGet(branch.size());
      publishVerdict(unavailableVerdict(undecodable.getMessage(), true));
      return;
    }
    BlockValidator use = job.pinned();
    long started = System.nanoTime();
    BlockValidator.StaleAwareJudgement result;
    List<BlockValidator.BranchBlock> chunk = blocks;
    try {
      // X20: the closures the chunk certifies, as the adopting fold applied them. Blocks after one
      // whose closure is not held (now, after adoption: the fold applied it body-only) are not
      // judged; there is no next round for a chunk that is already adopted.
      List<BranchClosures.Certified> certified = null;
      if (leios != null) {
        BranchClosures.Forward forward =
            leios.forward(forwardAnchor(job.ancestor(), branch), blocks);
        certified = forward.byBlock();
        if (forward.judgeable() < blocks.size()) {
          chunk = blocks.subList(0, forward.judgeable());
          noteClosureUnjudged(blocks.size() - chunk.size(), blocks.size());
        }
      }
      result = use.judgeBranchFromLiveTip(chunk, certified, job.stale(), timing);
    } catch (RuntimeException thrown) {
      // An enforcing BlockValidator signals by throwing. That is a definite rejection, not an
      // inability to judge (staleness is a SEPARATE, earlier check inside judgeBranchFromLiveTip),
      // so the whole chunk maps to INVALID rather than a partial credit.
      judged.addAndGet(branch.size());
      publishVerdict(invalidVerdict("validation threw: " + thrown, true, true));
      return;
    } finally {
      if (timing != null) {
        timing.addGateTotal(System.nanoTime() - started);
      }
    }
    int judgedCount = result.blocksJudged();
    int pastBoundary = result.judgement().pastBoundary();
    boundaryAbstained.addAndGet(result.judgement().boundaryAbstained());
    if (pastBoundary > 0) {
      noteBoundaryUnjudged(pastBoundary, blocks.size(), result.judgement().unjudgeable());
    }
    int staleCount = chunk.size() - judgedCount - pastBoundary;
    if (staleCount > 0) {
      stale.addAndGet(staleCount);
      LOG.log(
          System.Logger.Level.WARNING,
          MONITOR_STALE
              + " "
              + staleCount
              + " (settled frontier passed the pinned parent during judging; not judged)");
    }
    if (judgedCount == 0) {
      // The pin was already stale before the first block — nothing else to report, exactly as
      // before this per-block recheck existed.
      return;
    }
    judged.addAndGet(judgedCount);
    publishVerdict(verdictOf(result.judgement(), use, true, pastBoundary > 0));
  }

  private void publishVerdict(Verdict verdict) {
    Consumer<Verdict> sink = asyncVerdictSink;
    if (sink != null) {
      sink.accept(verdict);
    }
  }

  @Override
  public Verdict validate(boolean forwardExtend, List<ReorgCoordinator.ForkBlock> branch) {
    return validate(null, forwardExtend, branch);
  }

  @Override
  public Verdict validate(
      LedgerPoint ancestor, boolean forwardExtend, List<ReorgCoordinator.ForkBlock> branch) {
    if (mode == Mode.ENFORCE && forwardExtend && ancestor != null && ancestors == null) {
      return unavailableVerdict(
          "no derived ledger applied point is wired for the candidate parent", false);
    }
    boolean checkLive =
        mode != Mode.OFF && forwardExtend && ancestor != null && ancestors != null;
    if (checkLive && !ancestors.liveStateAt(ancestor)) {
      return unavailableVerdict("derived ledger has not applied the candidate parent", false);
    }
    long started = timing == null ? 0L : System.nanoTime();
    try {
      Verdict verdict = validateNow(ancestor, forwardExtend, branch, null, false);
      // A forge can move the sinks while the judge reads them. Such a judgement says nothing
      // about this branch, including when it reports a missing input: retry after the sinks settle.
      if (checkLive && !ancestors.liveStateAt(ancestor)) {
        return unavailableVerdict("derived ledger moved while judging the candidate parent", false);
      }
      return verdict;
    } finally {
      if (timing != null) {
        timing.addGateTotal(System.nanoTime() - started);
      }
    }
  }

  private Verdict validateNow(
      LedgerPoint ancestor,
      boolean forwardExtend,
      List<ReorgCoordinator.ForkBlock> branch,
      BlockValidator judgeWith,
      boolean async) {
    BlockValidator use = judgeWith != null ? judgeWith : validator;
    if (mode == Mode.OFF || use == null || branch == null || branch.isEmpty()) {
      return Verdict.valid();
    }
    if (!forwardExtend && ancestor == null && extendsUnappliedOrigin(branch)) {
      // C5: the bootstrap branch of a snapshot-less boot (an empty chain store whose ledger has
      // applied nothing) starts at the genesis successor, whose parent is the origin (an empty
      // prev_hash). The ledger's applied point is then bean's LedgerPoint.GENESIS, a 32-zero-byte
      // stand-in that no header names, so the anchored judge below would never match it and an
      // enforcing gate would hold the first block of the chain for ever. Nothing has been applied,
      // so the live view IS the state the branch extends — the forward-extension case exactly.
      forwardExtend = true;
    }
    if (!forwardExtend && ancestors == null) {
      return unavailableVerdict(
          "candidate forks below our tip (or is the bootstrap branch) and no ancestor-state "
              + "reconstruction is wired; judging it against live-tip state would be the wrong "
              + "state",
          async);
    }

    // X20: a forward chunk is judged with the certified closures of its blocks where adoption folds
    // them, and so needs each Dijkstra header's Leios fields too.
    BranchClosures leios = forwardExtend ? forwardClosures() : null;
    List<BlockValidator.BranchBlock> blocks;
    try {
      blocks = decodeBranch(branch, !forwardExtend || leios != null);
    } catch (UndecodableBranch undecodable) {
      return unavailableVerdict(undecodable.getMessage(), async);
    }

    // R3 C-1: branch-scoped Peras cert monotonicity, PRE-COMMIT — before either judging path
    // below and long before ReorgCoordinator can switch ChainDb/sinks. Anchored at the branch's
    // common ancestor (never the adopted tip): a cert at or below the running branch latest
    // refuses the branch here, leaving canonical state and HeaderMonitor untouched. The folded
    // check in LedgerStateTracker remains defense-in-depth.
    Verdict monotonicity = perasBranchMonotonicityVerdict(ancestor, forwardExtend, branch, async);
    if (monotonicity != null) {
      return monotonicity;
    }
    if (!forwardExtend) {
      return judgeFromAncestor(ancestor, branch.get(0).stored().prevHash(), blocks, async);
    }
    BlockValidator.BranchJudgement judgement;
    List<BlockValidator.BranchBlock> chunk = blocks;
    try {
      List<BranchClosures.Certified> certified = null;
      if (leios != null) {
        BranchClosures.Forward forward = leios.forward(forwardAnchor(ancestor, branch), blocks);
        certified = forward.byBlock();
        if (forward.judgeable() < blocks.size()) {
          // The executor and the settled stage cut the chunk at that block (judgeablePrefix), so
          // this is a direct caller that did not, or the closure left the store in between.
          if (mode == Mode.ENFORCE) {
            closureHeldBack.incrementAndGet();
            return unavailableVerdict(CLOSURE_CUT_DETAIL, async);
          }
          chunk = blocks.subList(0, forward.judgeable());
          noteClosureUnjudged(blocks.size() - chunk.size(), blocks.size());
        } else if (mode == Mode.ENFORCE
            && blocks.size() > 1
            && use.firstClosureAlone(blocks, certified)) {
          // The executor and the settled stage cut the chunk after that block as well.
          return unavailableVerdict(CLOSURE_OF_EPOCH_BEFORE_DETAIL, async);
        }
      }
      judgement = use.judgeBranchFromLiveTip(chunk, certified, timing);
    } catch (RuntimeException thrown) {
      // An enforcing BlockValidator signals by throwing. That is a definite rejection, not an
      // inability to judge, so it maps to INVALID rather than STATE_UNAVAILABLE.
      return invalidVerdict("validation threw: " + thrown, true, async);
    } catch (StackOverflowError deep) {
      if (async) {
        throw deep; // T2: on the async MONITOR worker it disables the monitor (runWorker)
      }
      return invalidVerdict(overflowDetail(deep), true, async); // DEEP-STACK
    }
    boundaryAbstained.addAndGet(judgement.boundaryAbstained());
    if (judgement.pastBoundary() > 0) {
      // The leading leg is judged. The rest of the chunk lies past an epoch boundary and was not.
      // A caller that enforces must not take a block it has not judged: the executor and the stage
      // cut the chunk with judgeablePrefix, so this is a direct caller that did not. A divergence
      // already found in the leading leg is reported as such; otherwise the chunk is refused as
      // unjudgeable, never passed.
      if (mode == Mode.ENFORCE && judgement.phase1().isEmpty()) {
        return unavailableVerdict(
            judgement.unjudgeable() != null
                ? judgement.unjudgeable()
                : "the chunk crosses an epoch boundary after "
                    + (chunk.size() - judgement.pastBoundary())
                    + " of "
                    + chunk.size()
                    + " block(s); the blocks past it need the state after the boundary and cannot"
                    + " be judged before the blocks before them are folded (judge the leading leg,"
                    + " fold it, then judge the rest)",
            async);
      }
      noteBoundaryUnjudged(judgement.pastBoundary(), blocks.size(), judgement.unjudgeable());
      return verdictOf(judgement, use, async, true);
    }
    return verdictOf(judgement, use, async, false);
  }

  /**
   * True when {@code branch} starts at the genesis successor (its first block names the origin as
   * parent: an empty prev_hash, {@code BlockHeader}'s convention) and the ledger this gate judges
   * against has applied nothing yet (its applied point is {@link LedgerPoint#GENESIS}, the
   * point a snapshot-less live UTxO reports before its first block). Needs the reconstruction to
   * read the applied point; without it the branch stays unjudgeable, as before.
   */
  /**
   * R3 C-1: the pre-commit branch-scoped cert-monotonicity verdict, or null when the branch passes
   * (or no tracker is wired / tracking is off — the folded check then remains the only guard, as
   * before R3). The running latest is anchored at the branch ancestor: for a fork below the tip
   * that is {@code ancestor} (or the applied bootstrap point, or Origin); for a forward extension
   * it is the ancestor point when given, else the live tip's latest. Each candidate block's
   * in-body Peras cert (in branch order) must be strictly greater; on a pass the cert becomes the
   * running latest for the next block of the SAME branch.
   */
  private Verdict perasBranchMonotonicityVerdict(
      LedgerPoint ancestor,
      boolean forwardExtend,
      List<ReorgCoordinator.ForkBlock> branch,
      boolean async) {
    if (ancestors == null || ancestors.tracker() == null) {
      return null;
    }
    var tracker = ancestors.tracker();
    if (!tracker.perasTrackingEnabled()) {
      return null;
    }
    java.util.Optional<com.zw3rk.bean.consensus.peras.PerasRoundNo> branchLatest;
    if (ancestor != null) {
      branchLatest = tracker.latestPerasCertRoundNoAt(ancestor);
    } else if (forwardExtend) {
      branchLatest = tracker.latestPerasCertOnChainRound();
    } else {
      LedgerPoint anchor = ancestors.appliedPoint().orElse(LedgerPoint.ORIGIN);
      branchLatest = tracker.latestPerasCertRoundNoAt(anchor);
    }
    for (ReorgCoordinator.ForkBlock forkBlock : branch) {
      java.util.Optional<com.zw3rk.bean.consensus.peras.PerasRoundNo> cert;
      try {
        cert =
            com.zw3rk.bean.consensus.runtime.LedgerStateTracker.perasCertRoundOfBlock(
                BlockView.decode(forkBlock.rawBlock()));
      } catch (RuntimeException undecodable) {
        return null; // decodeBranch already passed shape checks; an extraction failure abstains
      }
      if (cert.isPresent()
          && branchLatest.isPresent()
          && cert.get().compareTo(branchLatest.get()) <= 0) {
        return invalidVerdict(
            "Peras branch cert monotonicity violated pre-commit: cert round "
                + cert.get().unsignedValue()
                + " <= branch latest on-chain round "
                + branchLatest.get().unsignedValue()
                + " at the branch ancestor (PerasCertValidationFailed)",
            true,
            async);
      }
      if (cert.isPresent()) {
        branchLatest = cert;
      }
    }
    return null;
  }

  private boolean extendsUnappliedOrigin(List<ReorgCoordinator.ForkBlock> branch) {
    if (ancestors == null || branch.get(0).stored().prevHash().length != 0) {
      return false;
    }
    return ancestors.appliedPoint().map(LedgerPoint.GENESIS::equals).orElse(false);
  }

  /**
   * Count and log, once per chunk, the blocks an epoch boundary kept from being judged: those past
   * the first boundary inside the chunk, or (FS-J2, {@code unjudgeable} non-null) the whole first
   * leg of an epoch when no verdict could be formed for it (see {@link
   * BlockValidator.BranchJudgement#unjudgeable}).
   */
  private void noteBoundaryUnjudged(int pastBoundary, int chunkSize, String unjudgeable) {
    boundaryUnjudged.addAndGet(pastBoundary);
    LOG.log(
        System.Logger.Level.WARNING,
        BOUNDARY_UNJUDGED
            + " "
            + pastBoundary
            + " of "
            + chunkSize
            + " block(s): "
            + (unjudgeable != null
                ? unjudgeable
                : "they lie past an epoch boundary inside the chunk, and their state (reward"
                    + " payout, snapshot rotation, enactment) exists only once the blocks before"
                    + " them are folded; judging them against the chunk's parent state would report"
                    + " false divergences")
            + ". Not judged, not a divergence.");
  }

  /** Signals a branch block this gate could not shape-decode — {@link #decodeBranch}. */
  private static final class UndecodableBranch extends RuntimeException {
    UndecodableBranch(String detail) {
      super(detail, null, false, false);
    }
  }

  /**
   * Decode every block of {@code branch} for validation, oldest first. Shared by every judging path
   * (sync and async, forward and ancestor). Throws {@link UndecodableBranch} — never "no
   * divergences found" — for a block this gate cannot shape-decode: we could not form the question,
   * so we must not answer it.
   *
   * @param fromAncestor the branch's judge folds certified Endorser Block closures and so needs
   *     each Dijkstra header's Leios fields: a branch judged from a reconstructed ancestor (a fork
   *     below the tip or the bootstrap branch, P10), or a forward chunk on a node whose adoption
   *     folds closures (X20)
   */
  private List<BlockValidator.BranchBlock> decodeBranch(
      List<ReorgCoordinator.ForkBlock> branch, boolean fromAncestor) {
    List<BlockValidator.BranchBlock> blocks = new ArrayList<>(branch.size());
    for (ReorgCoordinator.ForkBlock fb : branch) {
      ConwayBlockBody body;
      BlockView view;
      try {
        synchronized (prefixDecodedViews) {
          view = prefixDecodedViews.remove(fb);
        }
        if (view == null) {
          view = BlockView.decode(fb.rawBlock());
        }
        if (!view.isConway() && !view.isDijkstra()) {
          throw new UndecodableBranch("branch carries a block this gate cannot shape-decode");
        }
        body = ConwayShapedBody.of(view, strictWireEnforce);
      } catch (UndecodableBranch rethrow) {
        throw rethrow;
      } catch (RuntimeException undecodable) {
        throw new UndecodableBranch(
            "branch block at slot "
                + fb.point().slot()
                + " could not be decoded for validation: "
                + undecodable);
      }
      // WS64 item 1: carry the block hash through so a divergence/rejection line can name it.
      // P10: and what a Dijkstra header says about Endorser Blocks (null for a Conway block).
      blocks.add(
          new BlockValidator.BranchBlock(
              fb.point().slot(),
              fb.point().hash(),
              body,
              fromAncestor ? BranchClosures.linkOf(view) : null));
    }
    return blocks;
  }

  /**
   * L-A1: judge a fork below the tip, or the bootstrap branch, against the state at its exact
   * ancestor. On bootstrap ({@code ancestor == null}) the ancestor is the point the ledger is
   * applied at — the snapshot anchor — and only if the branch's first block names it as parent.
   * Anything not retained at exactly that point is {@link Decision#STATE_UNAVAILABLE}.
   */
  private Verdict judgeFromAncestor(
      LedgerPoint ancestor,
      byte[] firstParent,
      List<BlockValidator.BranchBlock> blocks,
      boolean async) {
    LedgerPoint anchor = ancestor != null ? ancestor : ancestors.appliedPoint().orElse(null);
    if (anchor == null || !Arrays.equals(anchor.hash(), firstParent)) {
      return unavailableVerdict(
          "branch does not descend from a known ancestor"
              + (ancestor == null
                  ? " (bootstrap: it does not extend the applied ledger point)"
                  : ""),
          async);
    }
    List<String> phase1 = new ArrayList<>();
    List<String> phase2 = new ArrayList<>();
    // C5-PP: why a block of the branch could not be judged (its epoch's parameters may not be the
    // chain's, BlockValidator#protocolParamsUncertainty); the walk stops there.
    String[] unjudged = new String[1];
    AnchoredBranchLedger.Outcome outcome;
    try {
      AnchoredBranchLedger.BlockJudge perBlock =
          (fork, block) -> {
            BlockValidator.BranchJudgement j =
                timing == null
                    ? fork.judgeBranchFromLiveTip(List.of(block))
                    : fork.judgeBranchFromLiveTip(List.of(block), timing);
            if (j.unjudgeable() != null) {
              unjudged[0] = j.unjudgeable(); // not a verdict, and never "no divergences found"
              return false;
            }
            phase1.addAll(j.phase1());
            phase2.addAll(j.phase2());
            return true; // record every block, as the forward path does
          };
      AncestorDiag diag = AncestorDiag.enabled() ? new AncestorDiag() : null;
      outcome =
          ancestors.judge(anchor, blocks, validator.epochOfSlot(), perBlock, timing, diag);
      if (diag != null && outcome == AnchoredBranchLedger.Outcome.STATE_UNAVAILABLE) {
        LOG.log(
            System.Logger.Level.WARNING,
            "ancestorDiag anchor slot "
                + anchor.slot()
                + " ("
                + blocks.size()
                + " block(s)): "
                + diag.render());
      }
    } catch (RuntimeException thrown) {
      return invalidVerdict("validation threw: " + thrown, true, async);
    } catch (StackOverflowError deep) {
      if (async) {
        throw deep; // T2: on the async MONITOR worker it disables the monitor (runWorker)
      }
      return invalidVerdict(overflowDetail(deep), true, async); // DEEP-STACK
    }
    if (unjudged[0] != null) {
      return unavailableVerdict(unjudged[0], async); // C5-PP: held, judged again next round
    }
    if (outcome == AnchoredBranchLedger.Outcome.CLOSURE_NOT_HELD) {
      // P10, owner ruling of 2026-10-13: hold the switch. The branch was not judged, so nothing
      // that was recorded above is a verdict. ENFORCE refuses now and judges the same branch again
      // when it is next a candidate; the fetch of the closure is already running.
      closureHeldBack.incrementAndGet();
      return unavailableVerdict(
          "a block of the branch certifies an Endorser Block whose closure bean does not hold, so"
              + " the branch cannot be judged in full yet (a bounded fetch of the closure was"
              + " started; the branch is judged when it is next a candidate)",
          async);
    }
    if (outcome == AnchoredBranchLedger.Outcome.STATE_UNAVAILABLE) {
      return unavailableVerdict(
          "the ledger state at ancestor slot "
              + anchor.slot()
              + " is not retained (UTxO handle, accounts/certs/governance history, per-epoch"
              + " parameters, or the slot→epoch schedule); judging against live-tip state would be"
              + " the wrong state",
          async);
    }
    boolean partial = outcome == AnchoredBranchLedger.Outcome.BOUNDARY_UNJUDGED;
    if (partial) {
      // The transition is not run on a reconstructed candidate, so only the leading blocks
      // were judged. Keep that evidence, but never admit the unjudged suffix under ENFORCE:
      // verdictOf holds it as unavailable unless the judged prefix already proves it invalid.
      java.util.function.LongUnaryOperator epochs = validator.epochOfSlot();
      long anchorEpoch = epochs.applyAsLong(anchor.slot());
      int past = 0;
      for (BlockValidator.BranchBlock b : blocks) {
        if (epochs.applyAsLong(b.slot()) > anchorEpoch) {
          past++;
        }
      }
      noteBoundaryUnjudged(
          past,
          blocks.size(),
          "the branch crosses the epoch boundary after its ancestor (slot "
              + anchor.slot()
              + "); the blocks past it need the state after the transition, which is not run on a"
              + " candidate");
    }
    return verdictOf(
        new BlockValidator.BranchJudgement(phase1, phase2), validator, async, partial);
  }

  /**
   * Map a judgement to a verdict (F-P2MULTI). The gate mode is the outer authority: MONITOR never
   * refuses. Under ENFORCE a phase-1 divergence refuses, and a phase-2 divergence refuses only when
   * the validator's phase-2 posture enforces — the single-peer semantics, so {@code
   * -Dcardano.bean.phase2.enforce=false} is the phase-2 kill-switch here too.
   */
  private Verdict verdictOf(
      BlockValidator.BranchJudgement judgement,
      BlockValidator judged,
      boolean async,
      boolean partial) {
    if (partial
        && mode == Mode.ENFORCE
        && judgement.phase1().isEmpty()
        && (!judged.phase2Enforce() || judgement.phase2().isEmpty())) {
      // S6-1: neither an empty examined prefix nor a clean prefix validates the suffix.
      // Even a monitor-only phase-2 divergence in the prefix cannot authorize that suffix.
      return unavailableVerdict(
          "the branch has an unjudged suffix past an epoch boundary; the state after the"
              + " transition is required before the whole branch can be adopted",
          async);
    }
    if (judgement.clean()) {
      // A clean verdict over a branch with blocks left unjudged by an epoch boundary is not a
      // validation: it has its own counter (VALIDATED_PARTIAL).
      (partial ? validatedPartial : validated).incrementAndGet();
      return Verdict.valid();
    }
    if (!judgement.phase2().isEmpty()) {
      phase2Divergent.incrementAndGet();
    }
    List<String> detail = new ArrayList<>(judgement.phase1());
    for (String d : judgement.phase2()) {
      detail.add("phase-2 " + d);
    }
    boolean refusable =
        !judgement.phase1().isEmpty() || (judged.phase2Enforce() && !judgement.phase2().isEmpty());
    return invalidVerdict(String.join("; ", detail), refusable, async);
  }

  /**
   * DEEP-STACK: judging a branch overflowed the thread stack. The judge reads the candidate against
   * scratch overlays of the tip's state. The one exception, a leg that crosses an epoch boundary,
   * runs the real transition on the live state and undoes it ({@code
   * LedgerStateTracker.tickedView}); an Error there is reported to NodeFatal at its source, which
   * halts the node before this catch matters. Otherwise the overflow is that branch's: it is judged
   * INVALID (refused under ENFORCE, logged under MONITOR) as a throwing validator's branch is,
   * instead of the {@link StackOverflowError} reaching fork selection, which halts the node for any
   * Error. Only the synchronous judge does this: on the async MONITOR worker the overflow is
   * rethrown and keeps its T2 handling (it disables the monitor, the node carries on). The
   * validation walks are iterative (CBOR-DEPTH), so this names a bean defect, not a bad block.
   */
  private static String overflowDetail(StackOverflowError deep) {
    StackTraceElement[] frames = deep.getStackTrace();
    return "validation overflowed the thread stack (StackOverflowError at "
        + (frames.length > 0 ? frames[0] : "an unknown frame")
        + "): a bean defect, report it with the block";
  }

  private Verdict invalidVerdict(String detail, boolean refusable, boolean async) {
    divergent.incrementAndGet();
    boolean refuse = refusable && mode == Mode.ENFORCE;
    if (refuse) {
      refused.incrementAndGet();
    }
    LOG.log(
        System.Logger.Level.WARNING,
        "⚠ multi-peer branch ledger divergence ("
            + (refuse
                ? "REFUSING adoption"
                : mode == Mode.ENFORCE
                    ? "phase-2 monitor-only, adopting anyway"
                    : async
                        ? "async, monitor-only, adopting anyway"
                        : "monitor-only, adopting anyway")
            + "): "
            + detail);
    return new Verdict(Decision.INVALID, refuse, detail);
  }

  private Verdict unavailableVerdict(String detail, boolean async) {
    unavailable.incrementAndGet();
    boolean refuse = mode == Mode.ENFORCE;
    if (refuse) {
      refused.incrementAndGet();
    }
    LOG.log(
        System.Logger.Level.WARNING,
        "⚠ multi-peer branch NOT ledger-validated ("
            + (refuse
                ? "REFUSING adoption — enforce will not adopt what it cannot check"
                : async ? "async, monitor-only, adopting anyway" : "monitor-only, adopting anyway")
            + "): "
            + detail);
    return new Verdict(Decision.STATE_UNAVAILABLE, refuse, detail);
  }
}
