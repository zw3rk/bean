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
package com.zw3rk.bean.node.sync;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Per-phase timers of the sync path, default off: {@code -Dcardano.bean.sync.timers=true}
 * (fast-sync plan, workstream W0, {@code lode/plan/2026-10-07-fast-sync-node-default.md}). This
 * class is the plan's timer facility. It covers the apply side: the boot replay ({@code
 * ParallelSettledReplay}, {@code SettledSinkReplay}) and the fold of one block through the composed
 * core sink, on the replay and on the follow. The catch-up side of W0 adds its phases here: the
 * multi-peer follow ({@code follow.*}: header intake, header check, body fetch, body check, gate,
 * reorg) and the settled catch-up stage ({@code stage.*}: fetch wait, decode, body and header
 * check, confirm, judge, store and fold, handoff). Their call sites open a span with {@link #start}
 * (null when off, so a site pays one test) and close it with {@link #stop}. {@code
 * bench/StageTimer} stays the single-peer follower's six coarse stages and {@code
 * MultiPeerGateTiming} the judge's own split.
 *
 * <p><b>What a line says.</b> One line per {@link #SAMPLE_EVERY_PROPERTY} applied blocks
 * (default {@value #SAMPLE_EVERY_BLOCKS}), one at the end of a replay, and one trailing flush at
 * shutdown. Every number is a <em>marginal</em> rate: the difference of two samples of
 * the accumulators divided by the blocks between them, never an accumulator read as a rate. Each
 * phase prints {@code wall ms / CPU ms / allocated KB} per block. Wall time on a loaded machine is
 * mostly scheduler share and the CPU of a niced thread is not a fixed amount of work either; the
 * bytes a phase allocates per block do not depend on the load, so they are the number to compare
 * between two boots.
 *
 * <p><b>The phases add up.</b> {@code read + decode + apply} is the whole replay loop: {@code read}
 * is what the replay thread spent outside decode and apply (the store reads and the loop itself),
 * so nothing is left out. {@code apply} is one block through the composed core sink; its parts are
 * the sinks in fan-out order, and {@code apply.other} is the remainder (the fan-out and the settled
 * bracket). {@code governance} splits again into the undo capture, {@code GovState.applyAll} and
 * {@code VoteDelegationState.applyAll}; {@code gov.rest} is the remainder (block and certificate
 * decode, the epoch tick, the checkpoint commit). {@code decode} runs on the decode pool: its wall
 * time is what the replay thread waited, its CPU and bytes are the sum over the workers. The two
 * {@code off.} phases are the 60 s checkpoint loop, which runs beside the apply thread: wall time
 * only, shown per block applied in the same interval.
 *
 * <p><b>Cost when off.</b> {@link #OFF} installs nothing: {@link #timed} and {@link #timedApply}
 * return the sink they were given, {@link #governanceFold} returns {@code null}. On the path of a
 * block that leaves two tests: the replay driver tests {@link #enabled()} once per batch of 256
 * blocks, and the governance fold tests one reference per fold. No clock is read and nothing is
 * allocated there. The checkpoint loop, once a minute, calls {@link #time} for each of its two
 * writes, which tests the flag and runs the body.
 *
 * <p>Not a process-wide singleton: the boot reads the property once ({@code BootConfigStage}) and
 * hands the instance to the stages that time something, as it does for the VRF-key binding.
 */
public final class SyncTimers {

  /** Default off. Only the string {@code true} arms it, via {@link Boolean#getBoolean}. */
  public static final String PROPERTY = "cardano.bean.sync.timers";

  /**
   * Applied blocks between two summary lines when {@link #SAMPLE_EVERY_PROPERTY} is unset or
   * unparsable. Round 11 item 3 keeps this default (1,000).
   */
  public static final int SAMPLE_EVERY_BLOCKS = 1_000;

  /**
   * Round 11 item 3: applied blocks between two summary lines, so {@code =1} prints every block.
   * Read once at boot; unset, blank or unparsable means {@link #SAMPLE_EVERY_BLOCKS}; values below
   * 1 clamp to 1.
   */
  public static final String SAMPLE_EVERY_PROPERTY = "cardano.bean.sync.timers.sampleEvery";

  /** The disabled timers: every operation is the identity or a no-op. */
  public static final SyncTimers OFF = new SyncTimers(false, null, null);

  private static final System.Logger LOG = System.getLogger(SyncTimers.class.getName());

  /** What a slice of the sync path is attributed to. The token is the name in a summary line. */
  public enum Phase {
    /** The replay loop outside decode and apply: the store reads. Derived, see the class doc. */
    READ("read"),
    /** The parallel pre-decode of a replay batch. */
    DECODE("decode"),
    /** One block through the composed core sink, bracket included. */
    APPLY("apply"),
    /** The UTxO slot, with the collateral recorder. */
    UTXO("utxo"),
    /** The governance fold, with the pre-fold pulser capture. */
    GOVERNANCE("governance"),
    GOV_ENACT("gov-enact"),
    PV_ENACT("pv-enact"),
    /** The ledger-state (σ) tracker. */
    SIGMA("sigma"),
    MEMPOOL("mempool"),
    /** The recurring RATIFY monitor. */
    RATIFY("ratify"),
    /** Fold-l0 S3: the volatile-tip publisher (last composite member). */
    TIP_PUBLISH("tip-publish"),
    /** Inside the governance fold: the first-touch undo delta. */
    GOV_UNDO_CAPTURE("gov.undo"),
    /** Inside the governance fold: {@code GovState.applyAll}. */
    GOV_STATE_APPLY("gov.gov-state"),
    /** Inside the governance fold: {@code VoteDelegationState.applyAll}. */
    VOTE_DELEGATION_APPLY("gov.vote-delegation"),
    /** The checkpoint loop: the UTxO overlay fold and checkpoint. */
    CHECKPOINT_UTXO("off.checkpoint-utxo"),
    /** The checkpoint loop: the settled σ and governance fold and the ledger checkpoint. */
    CHECKPOINT_LEDGER("off.checkpoint-ledger"),

    // ---- the multi-peer catch-up path (MultiPeerFollower, ChainDbReorgExecutor) ----
    /** A ChainSync roll-forward: the header decode and the bookkeeping before the check. */
    FOLLOW_HEADER_INTAKE("follow.header-intake"),
    /** The fragment extend: the peer validator's header check (VRF, KES, opcert, nonce fold). */
    FOLLOW_HEADER_CHECK("follow.header-check"),
    /** The BlockFetch of a run of bodies, up to the last byte read (per block fetched). */
    FOLLOW_BODY_FETCH("follow.body-fetch"),
    /** The fetched-block check: body hash, size, strict wire (per block, on the fetch task). */
    FOLLOW_BODY_CHECK("follow.body-check"),
    /**
     * Round 11 item 3: the fetch task → follow thread handoff — fetch-task completion to the
     * follow thread's resume. Wall only (two threads); {@code wall >> cpu} here is wake-up and
     * {@code selectionMonitor} latency.
     */
    FOLLOW_HANDOFF("follow.handoff"),
    /**
     * The ledger gate on the chunk: the synchronous judge, or the monitor's capture of the state.
     */
    FOLLOW_GATE("follow.gate"),
    /** The reorg coordinator: store and fold of the chunk. Its fold is {@link #APPLY}, inside. */
    FOLLOW_REORG("follow.reorg"),

    // ---- the settled catch-up stage (SettledCatchUpStore, SettledCatchUpBoot) ----
    /** What the store thread waited, between two batches, for the fetch engine to hand one over. */
    STAGE_FETCH_WAIT("stage.fetch-wait"),
    /** The light header read, the typed header decode and the chain-link check. */
    STAGE_DECODE("stage.decode"),
    STAGE_BODY_CHECK("stage.body-check"),
    STAGE_HEADER_CHECK("stage.header-check"),
    /** The majority confirmation of the batch boundary (review R2). */
    STAGE_CONFIRM("stage.confirm"),
    /** The synchronous ledger judge, in legs (review R3). */
    STAGE_JUDGE("stage.judge"),
    /** The follower's store-then-fold. Its fold is {@link #APPLY}, inside. */
    STAGE_STORE_FOLD("stage.store-fold"),
    /** The handoff: the nonce checkpoint writer. Once per run. */
    STAGE_HANDOFF("stage.handoff");

    private final String token;

    Phase(String token) {
      this.token = token;
    }

    /** The name this phase has in a summary line. */
    public String token() {
      return token;
    }
  }

  /** The children of {@link Phase#APPLY}, in fan-out order. */
  private static final Phase[] APPLY_PARTS = {
    Phase.UTXO,
    Phase.GOVERNANCE,
    Phase.GOV_ENACT,
    Phase.PV_ENACT,
    Phase.SIGMA,
    Phase.MEMPOOL,
    Phase.RATIFY
  };

  /** The children of {@link Phase#GOVERNANCE}. */
  private static final Phase[] GOVERNANCE_PARTS = {
    Phase.GOV_UNDO_CAPTURE, Phase.GOV_STATE_APPLY, Phase.VOTE_DELEGATION_APPLY
  };

  /** The follow-path phases, in the order a block meets them. */
  private static final Phase[] FOLLOW_PARTS = {
    Phase.FOLLOW_HEADER_INTAKE,
    Phase.FOLLOW_HEADER_CHECK,
    Phase.FOLLOW_BODY_FETCH,
    Phase.FOLLOW_BODY_CHECK,
    Phase.FOLLOW_HANDOFF,
    Phase.FOLLOW_GATE,
    Phase.FOLLOW_REORG
  };

  /** The stage phases, in the order a block meets them. */
  private static final Phase[] STAGE_PARTS = {
    Phase.STAGE_FETCH_WAIT,
    Phase.STAGE_DECODE,
    Phase.STAGE_BODY_CHECK,
    Phase.STAGE_HEADER_CHECK,
    Phase.STAGE_CONFIRM,
    Phase.STAGE_JUDGE,
    Phase.STAGE_STORE_FOLD,
    Phase.STAGE_HANDOFF
  };

  private static final Phase[] OFF_THREAD = {Phase.CHECKPOINT_UTXO, Phase.CHECKPOINT_LEDGER};

  /** The clocks a measurement reads. A seam so a test can drive exact numbers. */
  interface Clock {
    long wallNanos();

    /** CPU time of the calling thread, or -1 where the JVM cannot tell (a virtual thread). */
    long cpuNanos();

    /** Bytes the calling thread has allocated, or -1 where the JVM cannot tell. */
    long allocatedBytes();

    /** Accumulated collection time of every collector of this JVM, in milliseconds. */
    long gcMillis();

    /** The 1-minute load average of the host, or a negative number when unknown. */
    double load();

    /**
     * Start a new heap-peak window: the pools' peak usage is reset to their current usage. Called
     * when a replay starts (E-restart-heap: the fast-restart replay's heap peak is what sizes -Xmx).
     */
    default void resetHeapPeak() {}

    /**
     * Peak heap use since {@link #resetHeapPeak}, in bytes: the sum over the heap pools of each
     * pool's peak. Pools peak at different moments, so this is an upper bound of the true
     * simultaneous peak. -1 where the JVM cannot tell.
     */
    default long heapPeakBytes() {
      return -1;
    }

    /** Heap in use right now, in bytes, or -1 where the JVM cannot tell. */
    default long heapUsedBytes() {
      return -1;
    }
  }

  private final boolean enabled;
  private final Clock clock;
  private final Consumer<String> out;

  // ---- accumulators, one cell per Phase ordinal; written from the apply thread, the decode
  // workers and the checkpoint loop ----
  private final AtomicLongArray wall;
  private final AtomicLongArray cpu;
  private final AtomicLongArray alloc;

  /** Measurements of a phase whose thread could not report CPU time and allocation. */
  private final AtomicLongArray clockless;

  /** How many blocks each phase was recorded for (a per-block phase once per block). */
  private final AtomicLongArray units;

  private final AtomicLong applied = new AtomicLong();
  private final AtomicLong decoded = new AtomicLong();
  private volatile long lastSlot = -1;

  /** Applied blocks between two summary lines for this instance (round 11 item 3). */
  private final int sampleEvery;

  // ---- sampling state, written under this monitor ----
  private Sample previous;

  /** The start of the open run ({@link #runStarted}), or null. */
  private Sample runStart;

  /** The open replay, or null. Volatile: the replay thread reads it outside the monitor. */
  private volatile Replay replay;

  private SyncTimers(boolean enabled, Clock clock, Consumer<String> out) {
    this(enabled, clock, out, SAMPLE_EVERY_BLOCKS);
  }

  private SyncTimers(boolean enabled, Clock clock, Consumer<String> out, int sampleEvery) {
    this.sampleEvery = Math.max(1, sampleEvery);
    this.enabled = enabled;
    this.clock = clock;
    this.out = out;
    int n = Phase.values().length;
    this.wall = new AtomicLongArray(n);
    this.cpu = new AtomicLongArray(n);
    this.alloc = new AtomicLongArray(n);
    this.clockless = new AtomicLongArray(n);
    this.units = new AtomicLongArray(n);
    if (enabled) {
      this.previous = sample();
    }
  }

  /**
   * Round 11 item 3: applied blocks between two summary lines. {@link #SAMPLE_EVERY_BLOCKS} when
   * {@link #SAMPLE_EVERY_PROPERTY} is unset, blank or unparsable; values below 1 clamp to 1.
   * Package-visible for tests.
   */
  public static int sampleEvery() {
    String raw = System.getProperty(SAMPLE_EVERY_PROPERTY);
    if (raw == null || raw.isBlank()) {
      return SAMPLE_EVERY_BLOCKS;
    }
    try {
      return Math.max(1, Integer.parseInt(raw.trim()));
    } catch (NumberFormatException unparsable) {
      return SAMPLE_EVERY_BLOCKS;
    }
  }

  /**
   * The timers this process was started with: live ones under {@code
   * -Dcardano.bean.sync.timers=true}, {@link #OFF} otherwise. Called once, at boot.
   */
  public static SyncTimers fromSystemProperty() {
    if (!Boolean.getBoolean(PROPERTY)) {
      return OFF;
    }
    SyncTimers timers =
        new SyncTimers(
            true, new SystemClock(), line -> LOG.log(System.Logger.Level.INFO, line), sampleEvery());
    LOG.log(
        System.Logger.Level.INFO,
        "[sync-timers] on (-D"
            + PROPERTY
            + "=true): one line per "
            + timers.sampleEvery
            + " applied blocks, a flush at shutdown, and one at the end of the boot replay; per"
            + " block: wall ms / CPU ms / allocated KB");
    // Round 11 item 3: a short run never reaches a summary boundary, so flush the trailing
    // interval at shutdown. The hook calls flush() only; an instance that applied nothing since
    // its last line emits nothing.
    Runtime.getRuntime().addShutdownHook(new Thread(timers::flush, "sync-timers-flush"));
    return timers;
  }

  /** Live timers over the given clock and line sink (tests). */
  static SyncTimers enabledForTest(Clock clock, Consumer<String> out) {
    return new SyncTimers(true, clock, out);
  }

  /** Live timers over the given clock, line sink and summary cadence (tests). */
  static SyncTimers enabledForTest(Clock clock, Consumer<String> out, int sampleEvery) {
    return new SyncTimers(true, clock, out, sampleEvery);
  }

  /** Applied blocks between two summary lines for this instance. */
  public int sampleEveryBlocks() {
    return sampleEvery;
  }

  /** Live timers over the JVM's own clocks and the given line sink (tests of the real clock). */
  static SyncTimers enabledOnSystemClockForTest(Consumer<String> out) {
    return new SyncTimers(true, new SystemClock(), out);
  }

  public boolean enabled() {
    return enabled;
  }

  // ---------------------------------------------------------------------------------------------
  // The composed core sink
  // ---------------------------------------------------------------------------------------------

  /**
   * {@code sink} with each block it applies attributed to {@code phase}; {@code sink} itself when
   * the timers are off or there is no sink. Wrap a child of the core fan-out, never the sink behind
   * {@code PreFoldGovernanceSink}: that one is recognised by its class.
   */
  public BlockSink timed(Phase phase, BlockSink sink) {
    return enabled && sink != null ? new TimedSink(sink, phase, false) : sink;
  }

  /**
   * The composed core sink with each block attributed to {@link Phase#APPLY} and counted, so a
   * summary line is printed every {@link #sampleEveryBlocks} applied blocks. {@code sink} itself
   * when the timers are off or there is no sink.
   */
  public BlockSink timedApply(BlockSink sink) {
    return enabled && sink != null ? new TimedSink(sink, Phase.APPLY, true) : sink;
  }

  /**
   * The receiver for the parts of the governance fold, or {@code null} when the timers are off
   * ({@code GovernanceTracker} then pays one reference test per fold).
   */
  public GovernanceTracker.FoldTimer governanceFold() {
    return enabled ? new GovernanceFold() : null;
  }

  /**
   * Run {@code body} and attribute its wall time to {@code phase}. For work beside the apply thread
   * (the checkpoint loop). Off: runs {@code body} and nothing else.
   */
  public void time(Phase phase, Runnable body) {
    if (!enabled) {
      body.run();
      return;
    }
    long w0 = clock.wallNanos();
    try {
      body.run();
    } finally {
      wall.addAndGet(phase.ordinal(), clock.wallNanos() - w0);
      clockless.incrementAndGet(phase.ordinal());
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The boot replay
  // ---------------------------------------------------------------------------------------------

  /**
   * The calling thread starts a replay: from here to {@link #replayEnded} the time it spends
   * outside decode and apply is {@link Phase#READ}. The replay must apply through a sink that
   * {@link #timedApply} wrapped (the node's core sink is), or its apply time counts as read. No-op
   * when off.
   */
  public synchronized void replayStarted() {
    if (!enabled) {
      return;
    }
    clock.resetHeapPeak();
    Sample start = sample();
    replay = new Replay(Thread.currentThread(), clock, wall, cpu, alloc, start);
    // The first line of the replay covers the replay alone, not the boot before it.
    previous = start;
  }

  /**
   * The replay of {@link #replayStarted} ended: prints the line for the blocks since the last
   * summary line, then one line over the whole replay. No-op when off or when no replay is open.
   */
  public synchronized void replayEnded() {
    if (!enabled || replay == null) {
      return;
    }
    Sample end = sample();
    if (end.applied > previous.applied) {
      emit(line("replay", previous, end));
    }
    emit(line("replay total", replay.start, end) + heapSuffix());
    previous = end;
    replay = null;
  }

  /**
   * {@code heap-peak=<MB> heap-end=<MB>} for the replay total line: the heap pools' summed peak
   * since the replay started and the heap in use at its end. Empty where the JVM cannot tell.
   */
  private String heapSuffix() {
    long peak = clock.heapPeakBytes();
    long used = clock.heapUsedBytes();
    if (peak < 0) {
      return "";
    }
    String s = String.format(Locale.ROOT, " heap-peak=%dMB", peak >> 20);
    return used < 0 ? s : s + String.format(Locale.ROOT, " heap-end=%dMB", used >> 20);
  }

  /**
   * Hand a summary line to the line sink. A sink that fails is ignored: these calls sit inside the
   * apply of a block, and a diagnostic must never be the reason a block is not applied.
   */
  private void emit(String line) {
    try {
      out.accept(line);
    } catch (RuntimeException ignored) {
      // The line is lost; the block is not.
    }
  }

  /** An open measurement on the calling thread. */
  public final class Span {
    private final long w0 = clock.wallNanos();
    private final long c0 = clock.cpuNanos();
    private final long a0 = clock.allocatedBytes();

    private Span() {}
  }

  /** Start a measurement on the calling thread. Only when {@link #enabled()}. */
  public Span begin() {
    return new Span();
  }

  /**
   * Start a measurement of a catch-up phase, or return {@code null} when the timers are off: the
   * hot path pays this one test and nothing else. Pair with {@link #stop}.
   */
  public Span start() {
    return enabled ? new Span() : null;
  }

  /**
   * End the measurement {@code span} (from {@link #start}, same thread) and attribute it to {@code
   * phase} for {@code blocks} blocks. A {@code null} span (timers off) is ignored.
   */
  public void stop(Phase phase, Span span, int blocks) {
    if (span == null) {
      return;
    }
    record(phase, span.w0, span.c0, span.a0);
    units.addAndGet(phase.ordinal(), blocks);
  }

  /**
   * Attribute {@code wallNanos} of waiting to {@code phase} for {@code blocks} blocks. Wall time
   * only: a wait has no CPU or allocation. No-op when off.
   */
  public void recordWait(Phase phase, long wallNanos, int blocks) {
    if (!enabled) {
      return;
    }
    wall.addAndGet(phase.ordinal(), wallNanos);
    cpu.addAndGet(phase.ordinal(), 0);
    units.addAndGet(phase.ordinal(), blocks);
  }

  /** How many blocks {@code phase} has been recorded for since the timers were created. */
  public long recordedBlocks(Phase phase) {
    return units.get(phase.ordinal());
  }

  /**
   * A run of the catch-up path (a parity driver, or the stage) starts: the lines up to {@link
   * #runEnded} cover this run alone. No-op when off.
   */
  public synchronized void runStarted() {
    if (!enabled) {
      return;
    }
    runStart = sample();
    previous = runStart;
  }

  /**
   * The run of {@link #runStarted} ended: prints the line for the blocks since the last summary
   * line, then one line {@code label total} over the whole run. No-op when off or not started.
   */
  public synchronized void runEnded(String label) {
    if (!enabled || runStart == null) {
      return;
    }
    Sample end = sample();
    if (end.applied > previous.applied) {
      emit(line(label, previous, end));
    }
    emit(line(label + " total", runStart, end));
    previous = end;
    runStart = null;
  }

  /**
   * The replay thread finished decoding a batch of {@code blocks} blocks it started at {@code
   * span}: the wall time is {@link Phase#DECODE}. The CPU and bytes of the batch come from the
   * workers ({@link #decodeOnWorker}); what the replay thread itself used while it waited is kept
   * apart, so that it does not count as {@link Phase#READ}.
   */
  public void decodeEnded(Span span, int blocks) {
    wall.addAndGet(Phase.DECODE.ordinal(), clock.wallNanos() - span.w0);
    decoded.addAndGet(blocks);
    Replay r = replay;
    if (r != null && Thread.currentThread() == r.thread) {
      long c1 = clock.cpuNanos();
      long a1 = clock.allocatedBytes();
      if (span.c0 >= 0 && c1 >= 0) {
        r.decodeCpuOnReplayThread.addAndGet(c1 - span.c0);
      }
      if (span.a0 >= 0 && a1 >= 0) {
        r.decodeAllocOnReplayThread.addAndGet(a1 - span.a0);
      }
    }
  }

  /**
   * Decode one block on a decode worker and add the CPU time and the bytes it took to {@link
   * Phase#DECODE}. Only when {@link #enabled()}.
   */
  public <B, D> D decodeOnWorker(B block, Function<B, D> decode) {
    long c0 = clock.cpuNanos();
    long a0 = clock.allocatedBytes();
    try {
      return decode.apply(block);
    } finally {
      long c1 = clock.cpuNanos();
      long a1 = clock.allocatedBytes();
      if (c0 >= 0 && c1 >= 0 && a0 >= 0 && a1 >= 0) {
        cpu.addAndGet(Phase.DECODE.ordinal(), c1 - c0);
        alloc.addAndGet(Phase.DECODE.ordinal(), a1 - a0);
      } else {
        clockless.incrementAndGet(Phase.DECODE.ordinal());
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Recording and sampling
  // ---------------------------------------------------------------------------------------------

  private void record(Phase phase, long w0, long c0, long a0) {
    int i = phase.ordinal();
    long c1 = clock.cpuNanos();
    long a1 = clock.allocatedBytes();
    wall.addAndGet(i, clock.wallNanos() - w0);
    if (c0 >= 0 && c1 >= 0 && a0 >= 0 && a1 >= 0) {
      cpu.addAndGet(i, c1 - c0);
      alloc.addAndGet(i, a1 - a0);
    } else {
      clockless.incrementAndGet(i);
    }
  }

  private void blockApplied(LedgerPoint point) {
    lastSlot = point.slot();
    if (applied.incrementAndGet() % sampleEvery == 0) {
      emitInterval();
    }
  }

  /**
   * Round 11 item 3: the trailing interval's line, for a JVM shutdown hook. Emits the blocks
   * since the last summary line, if any; otherwise silent. No-op when off.
   */
  public synchronized void flush() {
    if (!enabled) {
      return;
    }
    Sample end = sample();
    if (end.applied > previous.applied) {
      emit(line(replay != null ? "replay" : "apply", previous, end));
    }
    previous = end;
  }

  /**
   * A diagnostic line to the same sink as the summary lines (round 11 item 3: the gate
   * summary). No-op when off; a failing sink never breaks the block.
   */
  public void emitDiagnostic(String line) {
    if (enabled) {
      emit(line);
    }
  }

  private synchronized void emitInterval() {
    Sample now = sample();
    emit(line(replay != null ? "replay" : "apply", previous, now));
    previous = now;
  }

  /** The state of every accumulator at one instant. */
  private static final class Sample {
    final long[] wall;
    final long[] cpu;
    final long[] alloc;
    final long[] clockless;
    final long applied;
    final long decoded;
    final long slot;
    final long gcMillis;
    final long wallClock;
    final double load;

    Sample(
        long[] wall,
        long[] cpu,
        long[] alloc,
        long[] clockless,
        long applied,
        long decoded,
        long slot,
        long gcMillis,
        long wallClock,
        double load) {
      this.wall = wall;
      this.cpu = cpu;
      this.alloc = alloc;
      this.clockless = clockless;
      this.applied = applied;
      this.decoded = decoded;
      this.slot = slot;
      this.gcMillis = gcMillis;
      this.wallClock = wallClock;
      this.load = load;
    }
  }

  /** The replay in progress: its thread, where its clocks stood at the start, and that sample. */
  private static final class Replay {
    final Thread thread;
    final Sample start;
    final long wall0;
    final long cpu0;
    final long alloc0;
    final long readWall0;
    final long readCpu0;
    final long readAlloc0;
    final long decodeWall0;
    final long applyWall0;
    final long applyCpu0;
    final long applyAlloc0;
    final AtomicLong decodeCpuOnReplayThread = new AtomicLong();
    final AtomicLong decodeAllocOnReplayThread = new AtomicLong();

    Replay(
        Thread thread,
        Clock clock,
        AtomicLongArray wall,
        AtomicLongArray cpu,
        AtomicLongArray alloc,
        Sample start) {
      this.thread = thread;
      this.start = start;
      this.wall0 = clock.wallNanos();
      this.cpu0 = clock.cpuNanos();
      this.alloc0 = clock.allocatedBytes();
      this.readWall0 = wall.get(Phase.READ.ordinal());
      this.readCpu0 = cpu.get(Phase.READ.ordinal());
      this.readAlloc0 = alloc.get(Phase.READ.ordinal());
      this.decodeWall0 = wall.get(Phase.DECODE.ordinal());
      this.applyWall0 = wall.get(Phase.APPLY.ordinal());
      this.applyCpu0 = cpu.get(Phase.APPLY.ordinal());
      this.applyAlloc0 = alloc.get(Phase.APPLY.ordinal());
    }
  }

  /**
   * Read every accumulator. On the replay thread of an open replay this first brings {@link
   * Phase#READ} up to date: the thread's time since the replay started, less decode and apply.
   */
  private Sample sample() {
    Replay r = replay;
    if (r != null && Thread.currentThread() == r.thread) {
      int read = Phase.READ.ordinal();
      long decodeWall = wall.get(Phase.DECODE.ordinal()) - r.decodeWall0;
      long applyWall = wall.get(Phase.APPLY.ordinal()) - r.applyWall0;
      wall.set(
          read, r.readWall0 + Math.max(0, clock.wallNanos() - r.wall0 - decodeWall - applyWall));
      long c1 = clock.cpuNanos();
      long a1 = clock.allocatedBytes();
      if (r.cpu0 >= 0 && c1 >= 0 && r.alloc0 >= 0 && a1 >= 0) {
        long applyCpu = cpu.get(Phase.APPLY.ordinal()) - r.applyCpu0;
        long applyAlloc = alloc.get(Phase.APPLY.ordinal()) - r.applyAlloc0;
        cpu.set(
            read,
            r.readCpu0 + Math.max(0, c1 - r.cpu0 - applyCpu - r.decodeCpuOnReplayThread.get()));
        alloc.set(
            read,
            r.readAlloc0
                + Math.max(0, a1 - r.alloc0 - applyAlloc - r.decodeAllocOnReplayThread.get()));
      } else {
        clockless.incrementAndGet(read);
      }
    }
    int n = Phase.values().length;
    long[] w = new long[n];
    long[] c = new long[n];
    long[] a = new long[n];
    long[] u = new long[n];
    for (int i = 0; i < n; i++) {
      w[i] = wall.get(i);
      c[i] = cpu.get(i);
      a[i] = alloc.get(i);
      u[i] = clockless.get(i);
    }
    return new Sample(
        w,
        c,
        a,
        u,
        applied.get(),
        decoded.get(),
        lastSlot,
        clock.gcMillis(),
        clock.wallNanos(),
        clock.load());
  }

  /** One summary line: the marginal rates between two samples. */
  private static String line(String label, Sample from, Sample to) {
    long blocks = to.applied - from.applied;
    long decodedBlocks = to.decoded - from.decoded;
    double seconds = (to.wallClock - from.wallClock) / 1e9;
    StringBuilder s = new StringBuilder(512);
    s.append("[sync-timers] ").append(label);
    s.append(" blocks ").append(from.applied + 1).append("..").append(to.applied);
    s.append(" slot ").append(to.slot);
    s.append(String.format(Locale.ROOT, " in %.1f s", seconds));
    if (seconds > 0) {
      s.append(String.format(Locale.ROOT, " (%.1f blocks/s)", blocks / seconds));
    }
    s.append(", per block wall ms/cpu ms/alloc KB:");
    // The parallel driver reads and decodes a batch ahead of its apply, so these two phases are
    // per block decoded; the serial driver decodes inside the sinks and reads block by block.
    long readBlocks = decodedBlocks > 0 ? decodedBlocks : blocks;
    if (readBlocks > 0) {
      token(s, Phase.READ.token, from, to, Phase.READ, readBlocks);
    }
    if (decodedBlocks > 0) {
      token(s, Phase.DECODE.token, from, to, Phase.DECODE, decodedBlocks);
    }
    if (blocks > 0) {
      token(s, Phase.APPLY.token, from, to, Phase.APPLY, blocks);
      for (Phase part : APPLY_PARTS) {
        token(s, part.token, from, to, part, blocks);
        if (part == Phase.GOVERNANCE) {
          for (Phase inner : GOVERNANCE_PARTS) {
            token(s, inner.token, from, to, inner, blocks);
          }
          remainder(s, "gov.rest", from, to, Phase.GOVERNANCE, GOVERNANCE_PARTS, blocks);
        }
      }
      remainder(s, "apply.other", from, to, Phase.APPLY, APPLY_PARTS, blocks);
      for (Phase p : FOLLOW_PARTS) {
        token(s, p.token, from, to, p, blocks);
        if (p == Phase.FOLLOW_REORG) {
          remainder(
              s, "follow.store", from, to, Phase.FOLLOW_REORG, new Phase[] {Phase.APPLY}, blocks);
        }
      }
      for (Phase p : STAGE_PARTS) {
        token(s, p.token, from, to, p, blocks);
        if (p == Phase.STAGE_STORE_FOLD) {
          remainder(
              s,
              "stage.store",
              from,
              to,
              Phase.STAGE_STORE_FOLD,
              new Phase[] {Phase.APPLY},
              blocks);
        }
      }
      for (Phase off : OFF_THREAD) {
        long w = to.wall[off.ordinal()] - from.wall[off.ordinal()];
        if (w > 0) {
          s.append(String.format(Locale.ROOT, " %s=%.3f", off.token, w / 1e6 / blocks));
        }
      }
      s.append(
          String.format(
              Locale.ROOT, " gc-pause=%.3f", (double) (to.gcMillis - from.gcMillis) / blocks));
    }
    if (to.load >= 0) {
      s.append(String.format(Locale.ROOT, " load=%.1f", to.load));
    }
    return s.toString();
  }

  /** {@code name=wall/cpu/alloc} for one phase, or nothing when the interval did not record it. */
  private static void token(
      StringBuilder s, String name, Sample from, Sample to, Phase phase, long blocks) {
    int i = phase.ordinal();
    long w = to.wall[i] - from.wall[i];
    long c = to.cpu[i] - from.cpu[i];
    long a = to.alloc[i] - from.alloc[i];
    boolean partial = to.clockless[i] > from.clockless[i];
    if (w == 0 && c == 0 && a == 0) {
      return;
    }
    appendToken(s, name, w, c, a, partial, blocks);
  }

  /** {@code name=…}: what {@code whole} took less the sum of its {@code parts}. */
  private static void remainder(
      StringBuilder s,
      String name,
      Sample from,
      Sample to,
      Phase whole,
      Phase[] parts,
      long blocks) {
    int i = whole.ordinal();
    long w = to.wall[i] - from.wall[i];
    long c = to.cpu[i] - from.cpu[i];
    long a = to.alloc[i] - from.alloc[i];
    boolean partial = to.clockless[i] > from.clockless[i];
    if (w == 0 && c == 0 && a == 0) {
      return;
    }
    for (Phase part : parts) {
      int p = part.ordinal();
      w -= to.wall[p] - from.wall[p];
      c -= to.cpu[p] - from.cpu[p];
      a -= to.alloc[p] - from.alloc[p];
      partial |= to.clockless[p] > from.clockless[p];
    }
    appendToken(s, name, Math.max(0, w), Math.max(0, c), Math.max(0, a), partial, blocks);
  }

  private static void appendToken(
      StringBuilder s, String name, long w, long c, long a, boolean partial, long blocks) {
    s.append(String.format(Locale.ROOT, " %s=%.3f", name, w / 1e6 / blocks));
    if (partial) {
      // A thread in this interval could not report CPU time or allocation (a virtual thread).
      s.append("/-/-");
    } else {
      s.append(String.format(Locale.ROOT, "/%.3f/%.1f", c / 1e6 / blocks, a / 1024.0 / blocks));
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The two receivers
  // ---------------------------------------------------------------------------------------------

  /** Forwards every {@link BlockSink} call unchanged and times the four apply calls. */
  private final class TimedSink implements BlockSink {
    private static final int BLOCK = 0;
    private static final int BLOCK_WITH_CLOSURE = 1;
    private static final int CERTIFIED = 2;
    private static final int DECODED = 3;

    private final BlockSink delegate;
    private final Phase phase;
    private final boolean countsBlocks;

    TimedSink(BlockSink delegate, Phase phase, boolean countsBlocks) {
      this.delegate = delegate;
      this.phase = phase;
      this.countsBlocks = countsBlocks;
    }

    private void apply(
        int how, LedgerPoint point, byte[] rawBlock, List<byte[]> closure, PreDecodedBlock pre) {
      long w0 = clock.wallNanos();
      long c0 = clock.cpuNanos();
      long a0 = clock.allocatedBytes();
      boolean done = false;
      try {
        switch (how) {
          case BLOCK -> delegate.applyBlock(point, rawBlock);
          case BLOCK_WITH_CLOSURE -> delegate.applyBlock(point, rawBlock, closure);
          case CERTIFIED -> delegate.applyCertifiedBlock(point, rawBlock, closure);
          default -> delegate.applyDecoded(pre);
        }
        done = true;
      } finally {
        record(phase, w0, c0, a0);
        if (done) {
          units.incrementAndGet(phase.ordinal());
        }
        if (done && countsBlocks) {
          blockApplied(point);
        }
      }
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      apply(BLOCK, point, rawBlock, null, null);
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
      apply(BLOCK_WITH_CLOSURE, point, rawBlock, endorserBlockTxBodies, null);
    }

    @Override
    public void applyCertifiedBlock(
        LedgerPoint point, byte[] rawBlock, List<byte[]> certifiedClosure) {
      apply(CERTIFIED, point, rawBlock, certifiedClosure, null);
    }

    @Override
    public void applyDecoded(PreDecodedBlock pre) {
      apply(DECODED, pre.point(), null, null, pre);
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      delegate.rollbackTo(point);
    }

    @Override
    public AdoptionScope adoptionScope() {
      return delegate.adoptionScope();
    }

    @Override
    public void beginReorgBatch() {
      delegate.beginReorgBatch();
    }

    @Override
    public void endReorgBatch() {
      delegate.endReorgBatch();
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return delegate.appliedPoint();
    }

    @Override
    public boolean realignTo(LedgerPoint resumePoint) {
      return delegate.realignTo(resumePoint);
    }
  }

  /**
   * The governance fold's parts. Called under the tracker's monitor, so the fields need no lock.
   */
  private final class GovernanceFold implements GovernanceTracker.FoldTimer {
    private long w;
    private long c;
    private long a;

    @Override
    public void mark() {
      w = clock.wallNanos();
      c = clock.cpuNanos();
      a = clock.allocatedBytes();
    }

    @Override
    public void lap(Part part) {
      Phase phase =
          switch (part) {
            case UNDO_CAPTURE -> Phase.GOV_UNDO_CAPTURE;
            case GOV_STATE_APPLY -> Phase.GOV_STATE_APPLY;
            case VOTE_DELEGATION_APPLY -> Phase.VOTE_DELEGATION_APPLY;
          };
      record(phase, w, c, a);
      mark();
    }
  }

  /**
   * The JVM's own clocks. No method throws: where the JVM refuses an answer the reading is -1 (or 0
   * for the collectors), which the lines print as unknown. See {@link #emit} for why.
   */
  private static final class SystemClock implements Clock {
    private final java.lang.management.ThreadMXBean threads = ManagementFactory.getThreadMXBean();
    private final com.sun.management.ThreadMXBean allocation =
        threads instanceof com.sun.management.ThreadMXBean t
                && t.isThreadAllocatedMemorySupported()
                && t.isThreadAllocatedMemoryEnabled()
            ? t
            : null;
    private final boolean cpuSupported =
        threads.isCurrentThreadCpuTimeSupported() && threads.isThreadCpuTimeEnabled();
    private final List<GarbageCollectorMXBean> collectors =
        ManagementFactory.getGarbageCollectorMXBeans();

    @Override
    public long wallNanos() {
      return System.nanoTime();
    }

    @Override
    public long cpuNanos() {
      try {
        return cpuSupported ? threads.getCurrentThreadCpuTime() : -1;
      } catch (RuntimeException unsupported) {
        return -1;
      }
    }

    @Override
    public long allocatedBytes() {
      try {
        return allocation != null ? allocation.getCurrentThreadAllocatedBytes() : -1;
      } catch (RuntimeException unsupported) {
        return -1;
      }
    }

    @Override
    public long gcMillis() {
      try {
        long total = 0;
        for (GarbageCollectorMXBean gc : collectors) {
          total += Math.max(0, gc.getCollectionTime());
        }
        return total;
      } catch (RuntimeException unsupported) {
        return 0;
      }
    }

    @Override
    public void resetHeapPeak() {
      try {
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
          if (pool.getType() == MemoryType.HEAP) {
            pool.resetPeakUsage();
          }
        }
      } catch (RuntimeException unsupported) {
        // The peak then spans the whole JVM life, which still bounds the replay's.
      }
    }

    @Override
    public long heapPeakBytes() {
      try {
        long total = 0;
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
          MemoryUsage peak = pool.getType() == MemoryType.HEAP ? pool.getPeakUsage() : null;
          if (peak != null) {
            total += Math.max(0, peak.getUsed());
          }
        }
        return total;
      } catch (RuntimeException unsupported) {
        return -1;
      }
    }

    @Override
    public long heapUsedBytes() {
      try {
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
      } catch (RuntimeException unsupported) {
        return -1;
      }
    }

    @Override
    public double load() {
      try {
        return ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage();
      } catch (RuntimeException unsupported) {
        return -1;
      }
    }
  }
}
