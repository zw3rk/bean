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
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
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
 * {@code monitor}. Monitor logs the verdict and adopts anyway; that is persist-only, and is
 * explicitly <em>not</em> the same claim as having validated the branch. Under enforce a phase-1
 * divergence refuses; a phase-2 divergence refuses only when the phase-2 posture ({@code
 * -Dcardano.bean.phase2.enforce}, resolved into {@link BlockValidator#phase2Enforce}) enforces too.
 * Every live bean follower runs the multi-peer path, so enforcing by default would change consensus
 * admission on every deployment at once; the soak-then-flip discipline used for the header and
 * phase-2 gates applies here too.
 *
 * <p><b>Why the default is NOT tied to {@code --enforce-validation}.</b> That flag is
 * <em>default-ON</em> ({@code NodeConfig}: {@code enforceValidation =
 * !isEnvFalse(BEAN_ENFORCE_VALIDATION)}; {@code --monitor} is the kill-switch). Resolving this gate
 * from it would not be "enforce when the operator asks for enforce" — it would be an unconditional
 * default flip on every deployment, with no soak evidence behind it. What is fail-closed here is
 * the narrower promise: an operator who explicitly asks for {@code enforce} must never have that
 * request silently dropped — see {@link #requireValidatorUnderEnforce}.
 *
 * <p><b>Adoption-latency samples.</b> {@code -Dcardano.bean.multipeer.ledgerGate.timing=true}
 * records gate total, phase-1, phase-2, and ancestor-state reconstruction. The property is
 * default-off. Unset, {@link #configure} installs no recorder and the judge calls are the untimed
 * ones. The samples never change a verdict.
 *
 * <p><b>MONITOR is asynchronous.</b> The executor does not call {@link #validate} for MONITOR. It
 * pins the parent state, adopts, then {@link #enqueueMonitor} hands the chunk to one daemon
 * worker. The queue holds at most {@link #MONITOR_QUEUE_BLOCK_BUDGET} blocks, a quarter of k, so a
 * pin cannot sit until the settled frontier has passed it. Past that budget the chunk is dropped
 * and counted under {@link #MONITOR_DROPPED}. The follow thread never waits. A pin whose settled
 * store was flushed after the hand-off is not judged: that is {@link #MONITOR_STALE}, not a
 * divergence. The same skip covers the live-copied DRep delegator index, which has no historical
 * snapshot. ENFORCE still calls {@link #validate} on the follow thread, and a direct {@link
 * #validate} stays synchronous in every mode so a caller that asks for a verdict still gets one on
 * this thread. OFF is not a gate: {@link #configure} returns null.
 */
public final class MultiPeerBranchLedgerGate implements ChainDbReorgExecutor.BranchLedgerValidator {

  private static final System.Logger LOG =
      System.getLogger(MultiPeerBranchLedgerGate.class.getName());

  /** How the gate behaves when it disagrees, or cannot judge. */
  public enum Mode {
    /** Not consulted at all — the pre-A1 behaviour, for a path that deliberately wants it. */
    OFF,
    /** Judge and log; adopt regardless. Persist-only, not "validated". */
    MONITOR,
    /** Judge and refuse: a divergent OR unjudgeable candidate is not adopted. */
    ENFORCE;

    /** Parse the {@code -D} property; anything unrecognised falls back to the safe default. */
    public static Mode parse(String raw) {
      if (raw == null || raw.isBlank()) {
        return MONITOR;
      }
      return switch (raw.trim().toLowerCase(Locale.ROOT)) {
        case "off", "false" -> OFF;
        case "enforce", "true" -> ENFORCE;
        default -> MONITOR;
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
   * Blocks allowed to wait. Mainnet k is {@link ConsensusConstants#MAINNET_SECURITY_PARAM_K}. A
   * quarter of that stays inside the volatile window: a fetch chunk is at most 512 blocks, and two
   * of those already exceed this budget, so the old 32-chunk queue (up to ~16k blocks) cannot form.
   */
  static final int MONITOR_QUEUE_BLOCK_BUDGET = ConsensusConstants.MAINNET_SECURITY_PARAM_K / 4;

  /** One waiting chunk takes one slot. The block budget above is what rejects a large chunk. */
  static final int MONITOR_QUEUE_CAPACITY = MONITOR_QUEUE_BLOCK_BUDGET;

  private final BlockValidator validator;
  private final Mode mode;
  private final boolean strictWireEnforce;
  private final AnchoredBranchLedger ancestors;
  /** Null unless {@link MultiPeerGateTiming#PROPERTY} was true at {@link #configure}. */
  private final MultiPeerGateTiming timing;

  private final AtomicLong validated = new AtomicLong();
  private final AtomicLong divergent = new AtomicLong();
  private final AtomicLong phase2Divergent = new AtomicLong();
  private final AtomicLong unavailable = new AtomicLong();
  private final AtomicLong refused = new AtomicLong();
  private final AtomicLong dropped = new AtomicLong();
  private final AtomicLong stale = new AtomicLong();
  private final AtomicLong workerFaults = new AtomicLong();
  /** Jobs accepted onto the queue. Paired with {@link #finished} so a test can wait for the drain. */
  private final AtomicLong accepted = new AtomicLong();
  private final AtomicLong finished = new AtomicLong();

  private final ArrayBlockingQueue<MonitorJob> queue =
      new ArrayBlockingQueue<>(MONITOR_QUEUE_CAPACITY);
  private final Object budgetLock = new Object();
  /** Blocks currently in {@link #queue}. Guarded by {@link #budgetLock}. */
  private int queuedBlocks;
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
    this.validator = validator;
    this.mode = mode;
    this.strictWireEnforce = strictWireEnforce;
    this.ancestors = ancestors;
    this.timing = timing;
  }

  /** The configured mode, read once from {@link #MODE_PROPERTY}. */
  public static Mode configuredMode() {
    return Mode.parse(System.getProperty(MODE_PROPERTY));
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
   * explicit {@code enforce} — which is never the default — aborts the boot.
   *
   * @param mode the resolved gate mode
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
   * install, or {@code null} when none is installed (no validator, or {@link Mode#OFF}).
   *
   * @throws IllegalStateException under an explicit {@code enforce} request with no validator
   */
  public static MultiPeerBranchLedgerGate configure(
      BlockValidator validator, Mode mode, boolean strictWireEnforce) {
    return configure(validator, mode, strictWireEnforce, null);
  }

  /** As {@link #configure(BlockValidator, Mode, boolean)}, with ancestor-state reconstruction. */
  public static MultiPeerBranchLedgerGate configure(
      BlockValidator validator,
      Mode mode,
      boolean strictWireEnforce,
      AnchoredBranchLedger ancestors) {
    requireValidatorUnderEnforce(mode, validator != null);
    if (validator == null || mode == Mode.OFF) {
      return null;
    }
    MultiPeerGateTiming samples = MultiPeerGateTiming.enabled() ? new MultiPeerGateTiming() : null;
    return new MultiPeerBranchLedgerGate(validator, mode, strictWireEnforce, ancestors, samples);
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
          "🔒 multi-peer branch ledger gate: MONITOR (A1) — judges each branch it holds the state"
              + " for (phase-1 + phase-2) and LOGS divergences, then ADOPTS it anyway."
              + " Persist-only; this is not a claim"
              + " that the branch was validated. Arm with -D"
              + MODE_PROPERTY
              + "=enforce.";
      case ENFORCE ->
          "🔒 multi-peer branch ledger gate: ENFORCE (A1) — refuses a divergent branch, and also"
              + " refuses every branch it cannot judge (a fork or bootstrap branch whose exact"
              + " ancestor ledger state is not retained).";
    };
  }

  public Mode mode() {
    return mode;
  }

  /** Samples for this gate, or null when the timing flag was off at {@link #configure}. */
  public MultiPeerGateTiming timing() {
    return timing;
  }

  public long validatedBranches() {
    return validated.get();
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

  /** Blocks dropped because the monitor queue was full. The counter name is {@link #MONITOR_DROPPED}. */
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
    if (closed || mode != Mode.MONITOR || validator == null || branch == null || branch.isEmpty()) {
      return null;
    }
    // Forward: pin the parent now, while it is still the tip. The staleness supplier is snapshotted
    // at the same moment. A rollback keeps the raw blocks; the worker reconstructs the anchored
    // state and does not read the live tip.
    BooleanSupplier pinStale = forwardExtend ? validator.parentPinStaleAt(ancestor) : null;
    BlockValidator pinned = forwardExtend ? validator.captureParentFork(ancestor) : null;
    return new MonitorJob(ancestor, forwardExtend, List.copyOf(branch), pinned, pinStale);
  }

  @Override
  public void enqueueMonitor(Object capture) {
    if (closed || !(capture instanceof MonitorJob job)) {
      return;
    }
    ensureWorker();
    // Count the job before the offer so a worker that finishes it cannot look "drained" early.
    accepted.incrementAndGet();
    if (closed || !offerWithinBudget(job)) {
      accepted.decrementAndGet();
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
    if (closed && queue.remove(job)) {
      releaseBudget(job);
      dropped.addAndGet(job.branch().size());
      finished.incrementAndGet();
    }
  }

  /** False when {@code job} would push the waiting blocks past {@link #MONITOR_QUEUE_BLOCK_BUDGET}. */
  private boolean offerWithinBudget(MonitorJob job) {
    int blocks = job.branch().size();
    synchronized (budgetLock) {
      if (blocks > MONITOR_QUEUE_BLOCK_BUDGET
          || queuedBlocks + blocks > MONITOR_QUEUE_BLOCK_BUDGET) {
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
   * Stop the worker. The current chunk may finish; anything still queued is dropped and counted.
   * A worker that does not stop within 200 ms is left as a daemon — shutdown abandons it.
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
      dropped.addAndGet(job.branch().size());
      finished.incrementAndGet();
    }
  }

  private void ensureWorker() {
    if (!workerStarted.compareAndSet(false, true)) {
      return;
    }
    Thread thread = new Thread(this::runWorker, "multipeer-gate-monitor");
    thread.setDaemon(true);
    worker = thread;
    thread.start();
  }

  private void runWorker() {
    while (!closed && !Thread.currentThread().isInterrupted()) {
      MonitorJob job;
      try {
        job = queue.poll(200, TimeUnit.MILLISECONDS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        break;
      }
      if (job == null) {
        continue;
      }
      releaseBudget(job);
      try {
        judgeJob(job);
      } catch (Throwable thrown) {
        workerFaults.incrementAndGet();
        LOG.log(
            System.Logger.Level.WARNING,
            "multi-peer branch ledger gate async worker fault (counted, not propagated): "
                + thrown,
            thrown);
      } finally {
        finished.incrementAndGet();
      }
    }
  }

  private void judgeJob(MonitorJob job) {
    BooleanSupplier pinStale = job.stale();
    if (pinStale != null && pinStale.getAsBoolean()) {
      long blocks = job.branch().size();
      stale.addAndGet(blocks);
      LOG.log(
          System.Logger.Level.WARNING,
          MONITOR_STALE
              + " "
              + blocks
              + " (settled frontier passed the pinned parent; not judged)");
      return;
    }
    long started = System.nanoTime();
    try {
      Verdict verdict =
          validateNow(job.ancestor(), job.forwardExtend(), job.branch(), job.pinned(), true);
      Consumer<Verdict> sink = asyncVerdictSink;
      if (sink != null) {
        sink.accept(verdict);
      }
    } finally {
      if (timing != null) {
        timing.addGateTotal(System.nanoTime() - started);
      }
    }
  }

  @Override
  public Verdict validate(boolean forwardExtend, List<ReorgCoordinator.ForkBlock> branch) {
    return validate(null, forwardExtend, branch);
  }

  @Override
  public Verdict validate(
      LedgerPoint ancestor, boolean forwardExtend, List<ReorgCoordinator.ForkBlock> branch) {
    if (timing == null) {
      return validateNow(ancestor, forwardExtend, branch, null, false);
    }
    long started = System.nanoTime();
    try {
      return validateNow(ancestor, forwardExtend, branch, null, false);
    } finally {
      timing.addGateTotal(System.nanoTime() - started);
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
    if (!forwardExtend && ancestors == null) {
      return unavailableVerdict(
          "candidate forks below our tip (or is the bootstrap branch) and no ancestor-state "
              + "reconstruction is wired; judging it against live-tip state would be the wrong "
              + "state",
          async);
    }

    List<BlockValidator.BranchBlock> blocks = new ArrayList<>(branch.size());
    for (ReorgCoordinator.ForkBlock fb : branch) {
      ConwayBlockBody body;
      try {
        BlockView view = BlockView.decode(fb.rawBlock());
        if (!view.isConway() && !view.isDijkstra()) {
          return unavailableVerdict("branch carries a block this gate cannot shape-decode", async);
        }
        body = ConwayShapedBody.of(view, strictWireEnforce);
      } catch (RuntimeException undecodable) {
        // Not "no divergences": we could not form the question, so we must not answer it.
        return unavailableVerdict(
            "branch block at slot "
                + fb.point().slot()
                + " could not be decoded for validation: "
                + undecodable,
            async);
      }
      blocks.add(new BlockValidator.BranchBlock(fb.point().slot(), body));
    }

    if (!forwardExtend) {
      return judgeFromAncestor(ancestor, branch.get(0).stored().prevHash(), blocks, async);
    }
    BlockValidator.BranchJudgement judgement;
    try {
      judgement =
          timing == null
              ? use.judgeBranchFromLiveTip(blocks)
              : use.judgeBranchFromLiveTip(blocks, timing);
    } catch (RuntimeException thrown) {
      // An enforcing BlockValidator signals by throwing. That is a definite rejection, not an
      // inability to judge, so it maps to INVALID rather than STATE_UNAVAILABLE.
      return invalidVerdict("validation threw: " + thrown, true, async);
    }
    return verdictOf(judgement, use, async);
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
    AnchoredBranchLedger.Outcome outcome;
    try {
      AnchoredBranchLedger.BlockJudge perBlock =
          (fork, block) -> {
            BlockValidator.BranchJudgement j =
                timing == null
                    ? fork.judgeBranchFromLiveTip(List.of(block))
                    : fork.judgeBranchFromLiveTip(List.of(block), timing);
            phase1.addAll(j.phase1());
            phase2.addAll(j.phase2());
            return true; // record every block, as the forward path does
          };
      outcome =
          timing == null
              ? ancestors.judge(anchor, blocks, validator.epochOfSlot(), perBlock)
              : ancestors.judge(anchor, blocks, validator.epochOfSlot(), perBlock, timing);
    } catch (RuntimeException thrown) {
      return invalidVerdict("validation threw: " + thrown, true, async);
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
    return verdictOf(new BlockValidator.BranchJudgement(phase1, phase2), validator, async);
  }

  /**
   * Map a judgement to a verdict (F-P2MULTI). The gate mode is the outer authority: MONITOR never
   * refuses. Under ENFORCE a phase-1 divergence refuses, and a phase-2 divergence refuses only when
   * the validator's phase-2 posture enforces — the single-peer semantics, so {@code
   * -Dcardano.bean.phase2.enforce=false} is the phase-2 kill-switch here too.
   */
  private Verdict verdictOf(
      BlockValidator.BranchJudgement judgement, BlockValidator judged, boolean async) {
    if (judgement.clean()) {
      validated.incrementAndGet();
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
        !judgement.phase1().isEmpty()
            || (judged.phase2Enforce() && !judgement.phase2().isEmpty());
    return invalidVerdict(String.join("; ", detail), refusable, async);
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
