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

import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.Consumer;

/**
 * The from-genesis validation cost split: per-phase wall timers that divide each applied block
 * into the header check and the body fold, accumulated over a window of blocks and logged as
 * marginals (never a cumulative counter read as a rate).
 *
 * <p>Default off: only the string {@code true} in {@code -Dcardano.bean.validation.timers} arms
 * it. Off, every call site pays one null test ({@link #start} returns {@code null},
 * {@link #stop} and {@link #add} ignore it) and no clock is read. On, one line per
 * {@value #SAMPLE_EVERY_BLOCKS} applied blocks plus a trailing partial window and a {@code total}
 * line at {@link #finish}.
 *
 * <p><b>What a line says.</b> {@code [validation-timers] window blocks a..b txs T scripts S
 * (plutus v1=.. v2=.. v3=.. native=.. redeemers=..) in W s (B blocks/s):} followed by each phase
 * in ms per block. Every number is a marginal: the accumulator delta over the window divided by
 * the window's blocks. The phases are sequential spans on the driving thread, so their sum is at
 * most the window wall, except {@code body.plutus} in the parallel soak, which is summed worker
 * time and can exceed wall; otherwise the remainder is decode-adjacent work the hooks do not time
 * (batch framing, driver loop, progress output).
 *
 * <p><b>Phase map.</b> {@code hdr.*} is one header through {@code HeaderValidator.verify} (the
 * follow path; the from-genesis fold and the turbo path check continuity only, so they record
 * {@code chain.link} instead): {@code hdr.decode} is the CBOR decode and structural accept,
 * {@code hdr.opcert} the KES-period window arithmetic plus the cold-key opcert signature,
 * {@code hdr.kes} the hot-key KES signature, {@code hdr.vrf} the VRF proof verification and
 * output match (including the VRF-key binding hashes), {@code hdr.leader} the leader-value and
 * stake-threshold arithmetic. {@code body.*} is one block through the validating fold:
 * {@code body.decode} the parallel block decode, {@code body.witness-vkey} the parallel Ed25519
 * vkey batch, {@code body.witness-rule} the required-witness rule (including bootstrap witness
 * signature checks), {@code body.native} native-script judgement (no from-genesis path judges
 * native scripts yet, so this stays zero; the counter still counts witness-set native scripts),
 * {@code body.plutus} the phase-2 evaluation section of the soak, {@code body.utxo} the UTxO
 * transition (lookup and mutation), {@code body.rules} the value-conservation rule.
 * {@code chain.link} is the turbo batch continuity check (header hash, prev-hash, slot order),
 * {@code store.commit} the batch append plus fsync.
 *
 * <p><b>Script counts.</b> {@code scripts} is Plutus scripts evaluated plus native scripts
 * judged; the parenthetical breaks Plutus witness-set scripts down by language and counts
 * native witness-set scripts and evaluated redeemers. Counts are exact, not marginals.
 */
public final class ValidationTimers {

  /** Default off. Only the string {@code true} arms it, via {@link Boolean#getBoolean}. */
  public static final String PROPERTY = "cardano.bean.validation.timers";

  /** Applied blocks between two window lines. A test may choose its own cadence. */
  public static final int SAMPLE_EVERY_BLOCKS = 1_000;

  /** What a slice of from-genesis validation is attributed to. The token is the line name. */
  public enum Phase {
    HDR_DECODE("hdr.decode"),
    HDR_VRF("hdr.vrf"),
    HDR_KES("hdr.kes"),
    HDR_OPCERT("hdr.opcert"),
    HDR_LEADER("hdr.leader"),
    BODY_DECODE("body.decode"),
    BODY_WITNESS_VKEY("body.witness-vkey"),
    BODY_WITNESS_RULE("body.witness-rule"),
    BODY_NATIVE("body.native"),
    BODY_PLUTUS("body.plutus"),
    BODY_UTXO("body.utxo"),
    BODY_RULES("body.rules"),
    CHAIN_LINK("chain.link"),
    STORE_COMMIT("store.commit");

    private final String token;

    Phase(String token) {
      this.token = token;
    }

    /** The name this phase has in a window line. */
    public String token() {
      return token;
    }
  }

  /** The disabled timers: every operation is a no-op. */
  public static final ValidationTimers OFF = new ValidationTimers(false, null, SAMPLE_EVERY_BLOCKS);

  private static final System.Logger LOG = System.getLogger(ValidationTimers.class.getName());

  private final boolean enabled;
  private final Consumer<String> out;
  private final int sampleEvery;

  private final AtomicLongArray wall = new AtomicLongArray(Phase.values().length);
  private final AtomicLong blocks = new AtomicLong();
  private final AtomicLong txs = new AtomicLong();
  private final AtomicLong plutusV1 = new AtomicLong();
  private final AtomicLong plutusV2 = new AtomicLong();
  private final AtomicLong plutusV3 = new AtomicLong();
  private final AtomicLong nativeScripts = new AtomicLong();
  private final AtomicLong redeemers = new AtomicLong();

  // ---- sampling state, written under this monitor ----
  private long windowStartNanos;
  private long windowStartBlocks;
  private final long[] windowStartWall = new long[Phase.values().length];
  private long windowStartTxs;
  private long windowStartV1;
  private long windowStartV2;
  private long windowStartV3;
  private long windowStartNative;
  private long windowStartRedeemers;
  private long runStartNanos;
  private long runStartBlocks = -1;
  private boolean finished;

  private ValidationTimers(boolean enabled, Consumer<String> out, int sampleEvery) {
    this.enabled = enabled;
    this.out = out;
    this.sampleEvery = Math.max(1, sampleEvery);
    this.windowStartNanos = System.nanoTime();
  }

  /**
   * The timers this process was started with: live ones under {@code
   * -Dcardano.bean.validation.timers=true}, {@link #OFF} otherwise. Called once, at driver boot.
   */
  public static ValidationTimers fromSystemProperty() {
    return fromSystemProperty(line -> LOG.log(System.Logger.Level.INFO, line));
  }

  /** Live timers over the given line sink (drivers that log elsewhere, and tests). */
  public static ValidationTimers fromSystemProperty(Consumer<String> out) {
    if (!Boolean.getBoolean(PROPERTY)) {
      return OFF;
    }
    ValidationTimers timers = new ValidationTimers(true, out, SAMPLE_EVERY_BLOCKS);
    timers.emit(
        "[validation-timers] on (-D"
            + PROPERTY
            + "=true): one line per "
            + SAMPLE_EVERY_BLOCKS
            + " applied blocks, a trailing partial window and a total at the end of the run;"
            + " per block marginal ms of hdr.* body.* chain.link store.commit, with tx/script"
            + " counts");
    // A short run never fills a window, and a follow run never calls finish: the hook prints
    // the trailing partial window and the total at shutdown. It calls finish() only; an
    // instance that applied nothing since its last line emits nothing.
    Runtime.getRuntime()
        .addShutdownHook(new Thread(() -> timers.finish("shutdown"), "validation-timers-flush"));
    return timers;
  }

  /** Live timers over the given line sink and window size (tests). */
  public static ValidationTimers enabledForTest(Consumer<String> out, int sampleEvery) {
    return new ValidationTimers(true, out, sampleEvery);
  }

  public boolean enabled() {
    return enabled;
  }

  /** An open measurement on the calling thread. */
  public final class Span {
    private final long w0 = System.nanoTime();

    private Span() {}
  }

  /**
   * Start a measurement on the calling thread, or {@code null} when the timers are off: the hot
   * path pays this one test and nothing else. Pair with {@link #stop}.
   */
  public Span start() {
    return enabled ? new Span() : null;
  }

  /**
   * End the measurement {@code span} (from {@link #start}, same thread) and attribute it to
   * {@code phase}. A {@code null} span (timers off) is ignored.
   */
  public void stop(Phase phase, Span span) {
    if (span == null) {
      return;
    }
    wall.addAndGet(phase.ordinal(), System.nanoTime() - span.w0);
  }

  /**
   * Attribute {@code nanos} of work to {@code phase} (for work timed elsewhere, e.g. a worker
   * thread's span). No-op when off.
   */
  public void add(Phase phase, long nanos) {
    if (enabled) {
      wall.addAndGet(phase.ordinal(), nanos);
    }
  }

  /**
   * {@code blockCount} blocks carrying {@code txCount} segwit transactions were validated: advance
   * the window and emit a line each time it fills. No-op when off.
   */
  public void applied(int blockCount, long txCount) {
    if (!enabled || blockCount <= 0) {
      return;
    }
    txs.addAndGet(txCount);
    if (blocks.addAndGet(blockCount) - windowStartBlocks >= sampleEvery) {
      emitWindow(false);
    }
  }

  /**
   * Count witness-set scripts by language and evaluated redeemers (exact counts, not marginals).
   * No-op when off.
   */
  public void countScripts(int v1, int v2, int v3, int nativeCount, int redeemerCount) {
    if (!enabled) {
      return;
    }
    plutusV1.addAndGet(v1);
    plutusV2.addAndGet(v2);
    plutusV3.addAndGet(v3);
    nativeScripts.addAndGet(nativeCount);
    redeemers.addAndGet(redeemerCount);
  }

  /**
   * The header probe that attributes one header's sub-checks to the {@code hdr.*} phases, or
   * {@code null} when the timers are off. A driver that validates headers (the follow path)
   * installs it with {@code HeaderValidator.setProbe} around its run and clears it after; the
   * from-genesis fold and the turbo path check continuity only and leave it cleared. Thread-safe.
   *
   * <p>The probe records sub-check timings only; it does not advance the window (a header is not
   * an applied block, and on multi-peer follow the same header is validated once per peer). A
   * follow run therefore emits no window lines; its {@code hdr.*} shares come from the total line
   * the shutdown hook prints (see {@link #fromSystemProperty}), combined with the per-window
   * {@code follow.header-check} marginals of the sync timers.
   */
  public com.zw3rk.bean.consensus.HeaderValidator.Probe headerProbe() {
    if (!enabled) {
      return null;
    }
    return (phase, nanos) -> {
      switch (phase) {
        case DECODE -> wall.addAndGet(Phase.HDR_DECODE.ordinal(), nanos);
        case VRF -> wall.addAndGet(Phase.HDR_VRF.ordinal(), nanos);
        case KES -> wall.addAndGet(Phase.HDR_KES.ordinal(), nanos);
        case OPCERT -> wall.addAndGet(Phase.HDR_OPCERT.ordinal(), nanos);
        case LEADER -> wall.addAndGet(Phase.HDR_LEADER.ordinal(), nanos);
      }
    };
  }

  /**
   * The run ended: emit the trailing partial window, if any, then one {@code total} line over the
   * whole run. No-op when off or already finished.
   */
  public synchronized void finish(String label) {
    if (!enabled || finished) {
      return;
    }
    finished = true;
    long nowBlocks = blocks.get();
    if (nowBlocks > windowStartBlocks) {
      emitWindow(true);
    }
    Snapshot life = lifetime();
    if (runStartBlocks < 0 && !anyRecorded(life)) {
      return; // nothing was ever validated: no total to print
    }
    emit(totalLine(label, Math.max(0, runStartBlocks), nowBlocks, life));
  }

  /** Whether the run recorded anything at all (a headers-only follow run records hdr.* phases). */
  private boolean anyRecorded(Snapshot life) {
    if (life.txs != 0
        || life.v1 != 0
        || life.v2 != 0
        || life.v3 != 0
        || life.nativeScripts != 0
        || life.redeemers != 0) {
      return true;
    }
    for (long w : life.wall) {
      if (w != 0) {
        return true;
      }
    }
    return false;
  }

  private synchronized void emitWindow(boolean trailing) {
    long nowBlocks = blocks.get();
    long fromBlocks = windowStartBlocks;
    if (runStartBlocks < 0) {
      runStartBlocks = fromBlocks;
      runStartNanos = windowStartNanos;
    }
    emit(windowLine(trailing ? "window-tail" : "window", fromBlocks, nowBlocks, snapshot()));
    takeSnapshot();
    windowStartBlocks = nowBlocks;
    windowStartNanos = System.nanoTime();
  }

  /** The accumulator values at the last window boundary. */
  private static final class Snapshot {
    long[] wall = new long[Phase.values().length];
    long txs;
    long v1;
    long v2;
    long v3;
    long nativeScripts;
    long redeemers;
  }

  private Snapshot snapshot() {
    Snapshot snap = new Snapshot();
    for (int i = 0; i < snap.wall.length; i++) {
      snap.wall[i] = wall.get(i) - windowStartWall[i];
    }
    snap.txs = txs.get() - windowStartTxs;
    snap.v1 = plutusV1.get() - windowStartV1;
    snap.v2 = plutusV2.get() - windowStartV2;
    snap.v3 = plutusV3.get() - windowStartV3;
    snap.nativeScripts = nativeScripts.get() - windowStartNative;
    snap.redeemers = redeemers.get() - windowStartRedeemers;
    return snap;
  }

  private void takeSnapshot() {
    for (int i = 0; i < windowStartWall.length; i++) {
      windowStartWall[i] = wall.get(i);
    }
    windowStartTxs = txs.get();
    windowStartV1 = plutusV1.get();
    windowStartV2 = plutusV2.get();
    windowStartV3 = plutusV3.get();
    windowStartNative = nativeScripts.get();
    windowStartRedeemers = redeemers.get();
  }

  private String windowLine(String kind, long fromBlocks, long nowBlocks, Snapshot snap) {
    long n = nowBlocks - fromBlocks;
    double seconds = (System.nanoTime() - windowStartNanos) / 1e9;
    StringBuilder s = new StringBuilder(512);
    s.append("[validation-timers] ").append(kind);
    s.append(" blocks ").append(fromBlocks + 1).append("..").append(nowBlocks);
    s.append(countSuffix(snap));
    s.append(
        String.format(
            Locale.ROOT, " in %.3f s (%.1f blocks/s)", seconds, n / Math.max(seconds, 1e-9)));
    appendPhases(s, n, snap);
    return s.toString();
  }

  private String totalLine(String label, long fromBlocks, long nowBlocks, Snapshot life) {
    long n = nowBlocks - fromBlocks;
    double seconds = n == 0 ? 0 : (System.nanoTime() - runStartNanos) / 1e9;
    StringBuilder s = new StringBuilder(512);
    s.append("[validation-timers] ").append(label).append(" total");
    s.append(" blocks ").append(n == 0 ? "0" : (fromBlocks + 1) + ".." + nowBlocks);
    s.append(countSuffix(life));
    s.append(
        String.format(
            Locale.ROOT, " in %.3f s (%.1f blocks/s)", seconds, n / Math.max(seconds, 1e-9)));
    if (n > 0) {
      appendPhases(s, n, life);
    } else {
      // A headers-only run: no block windows, so report the raw sub-check totals (ns).
      for (Phase phase : Phase.values()) {
        long w = life.wall[phase.ordinal()];
        if (w != 0) {
          s.append(String.format(Locale.ROOT, " %s_ns=%d", phase.token, w));
        }
      }
    }
    return s.toString();
  }

  private Snapshot lifetime() {
    Snapshot snap = new Snapshot();
    for (int i = 0; i < snap.wall.length; i++) {
      snap.wall[i] = wall.get(i);
    }
    snap.txs = txs.get();
    snap.v1 = plutusV1.get();
    snap.v2 = plutusV2.get();
    snap.v3 = plutusV3.get();
    snap.nativeScripts = nativeScripts.get();
    snap.redeemers = redeemers.get();
    return snap;
  }

  private String countSuffix(Snapshot snap) {
    return " txs "
        + snap.txs
        + " scripts "
        + (snap.v1 + snap.v2 + snap.v3 + snap.nativeScripts)
        + " (plutus v1="
        + snap.v1
        + " v2="
        + snap.v2
        + " v3="
        + snap.v3
        + " native="
        + snap.nativeScripts
        + " redeemers="
        + snap.redeemers
        + ")";
  }

  private void appendPhases(StringBuilder s, long n, Snapshot snap) {
    s.append(":");
    for (Phase phase : Phase.values()) {
      long w = snap.wall[phase.ordinal()];
      if (w == 0) {
        continue;
      }
      s.append(String.format(Locale.ROOT, " %s=%.3f", phase.token, w / 1e6 / n));
    }
  }

  /** A diagnostic line to the same sink. No-op when off; a failing sink never breaks the run. */
  void emit(String line) {
    if (!enabled) {
      return;
    }
    try {
      out.accept(line);
    } catch (RuntimeException ignored) {
      // The line is lost; the validation is not.
    }
  }
}
