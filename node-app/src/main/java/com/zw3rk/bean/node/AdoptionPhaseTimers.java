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

import com.zw3rk.bean.node.forge.ForgePhaseTimers;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Per-phase timers for one adoption bracket (step 1 of an instrument → measure → fix loop; no
 * behaviour change). The bracket is the window {@link MempoolPruneBlockSink#adoptionScope()} opens
 * and closes around a {@link ReorgCoordinator} adoption, already timed as a whole by the {@code
 * [reconcile-timer] adoption bracket open} line. This splits that total into the coordinator's
 * phases and the mempool sink's work inside them, so a measurement can say which phase dominates.
 *
 * <p><b>Switch.</b> The same flag as the bracket line, {@code
 * -Dcardano.bean.mempool.reconcileTimers=true}, read once into the {@code static final} {@link
 * #ENABLED}. Every call site is guarded by it, so with the flag off no timer is allocated, no clock
 * is read and no thread-local is touched.
 *
 * <p><b>Threading.</b> A timer is bound to the adopting thread from the bracket's open to its close
 * (a thread-local), and only that thread marks it. Another thread calling into the mempool sink (a
 * forge self-adopt waiting on the ordering lock) finds no timer and records nothing.
 *
 * <p><b>Phases.</b> Coordinator phases are timed with explicit begin/end pairs and never overlap;
 * {@code other} is the bracket total minus their sum (scope open/close of the other sinks, the
 * pre-switch reads, log formatting), so the phases plus {@code other} always add up to {@code
 * total}. A phase still open at close (a throw) is charged up to the close and named in {@code
 * aborted=}.
 *
 * <p><b>Lock wait.</b> With contention monitoring (enabled on first use, JVM-wide, only when the
 * flag is on) the adopting thread's BLOCKED time (monitor entry — the mempool's {@code
 * synchronized} sections, the chain store's monitor) and WAITING time (parks: {@code
 * ReentrantLock}, conditions, off-monitor waits) are sampled at each phase edge. Both are the JVM's
 * millisecond counters. Hold time is the phase time minus its wait.
 *
 * <p><b>Units.</b> Every time on the line is in milliseconds: phase times with one decimal (from
 * {@code System.nanoTime}), {@code lockWait}/{@code gc} as the JVM's whole-millisecond counters.
 *
 * <p><b>Line.</b> One per bracket, right after the bracket line (wrapped here):
 *
 * <pre>
 * [reconcile-timer] phases total=234.2 storeSwitch=0.9 heal=0.0 (sink=0.0)
 *   rollbackTo=127.6 (sink=121.8 reAdmit=121.5 revalidate=0.2 revalidatedTxs=0 dropped=0
 *   readmitted=0 rollbacks=1 skippedRevalidate=false) beginBatch=0.4 apply=88.4 (blocks=1
 *   perBlockPrune=2.6) commit=0.0
 *   endBatch=1.0 (flush=0.6) other=16.0 (sinkOutside=0.0) lockWait=119 (blocked=119 waited=0
 *   byPhase rollbackTo:119/0) scopeWait=0.4 cpu=100.9 gc=0 mempoolBefore=0 mempoolAfter=0
 *   depthSlots=0 branch=1 forward=true
 * </pre>
 *
 * {@code sink=}/{@code perBlockPrune=}/{@code flush=} are the mempool sink's own time inside that
 * phase (the rest is the other sinks); {@code revalidatedTxs}/{@code dropped} come from the
 * lock-free depth before and after {@code revalidate()} and are approximate under concurrent
 * admission; {@code scopeWait} is from the coordinator asking for the scope to the bracket opening
 * (the ordering-lock wait; outside {@code total}); {@code depthSlots} is the rollback depth in
 * slots; {@code forward} is the first rollback's forward-only verdict; {@code skippedRevalidate} is
 * whether a forward rollback left its revalidate to the batch flush (E42 Fix 2), in which case that
 * rollback adds nothing to {@code revalidate}/{@code revalidatedTxs}/{@code dropped} and the pass
 * is paid inside {@code flush}.
 */
final class AdoptionPhaseTimers {

  static final String PROP = "cardano.bean.mempool.reconcileTimers";

  /** The one switch. {@code static final}: the JIT folds every guarded call site away when off. */
  static final boolean ENABLED = Boolean.getBoolean(PROP);

  /** The coordinator phases, in bracket order. */
  enum Phase {
    STORE_SWITCH("storeSwitch"),
    HEAL("heal"),
    ROLLBACK("rollbackTo"),
    BEGIN_BATCH("beginBatch"),
    APPLY("apply"),
    COMMIT("commit"),
    END_BATCH("endBatch");

    final String label;

    Phase(String label) {
      this.label = label;
    }
  }

  private static final Phase[] PHASES = Phase.values();
  private static final int OUTSIDE = PHASES.length; // mempool-sink work outside any phase

  private static final ThreadLocal<AdoptionPhaseTimers> CURRENT = new ThreadLocal<>();

  private static volatile Consumer<String> lineTap;

  /** Test seam: also hand every emitted line to {@code tap} ({@code null} removes it). */
  static void tapLinesForTest(Consumer<String> tap) {
    lineTap = tap;
  }

  /** Hand {@code line} to the test tap, if one is installed. Call only under {@link #ENABLED}. */
  static void tap(String line) {
    Consumer<String> t = lineTap;
    if (t != null) {
      t.accept(line);
    }
  }

  /** The timer bound to this thread, or {@code null}. Call only under {@link #ENABLED}. */
  static AdoptionPhaseTimers current() {
    return CURRENT.get();
  }

  /**
   * Open a timer for the bracket that opened at {@code openedNanos} and bind it to this thread.
   * Call only under {@link #ENABLED}.
   */
  static AdoptionPhaseTimers open(long openedNanos, int mempoolBefore) {
    AdoptionPhaseTimers t = new AdoptionPhaseTimers(openedNanos, mempoolBefore, CURRENT.get());
    CURRENT.set(t);
    return t;
  }

  // ── bracket ──────────────────────────────────────────────────────────────────────────────────

  private final AdoptionPhaseTimers previous;
  private final long openedNanos;
  private final int mempoolBefore;
  private final long gcStartMs;
  private final long cpuStartNanos;
  private final long[] waitStart;

  private long enteredNanos = -1;

  private final long[] phaseNanos = new long[PHASES.length];
  private final long[] phaseBlockedMs = new long[PHASES.length];
  private final long[] phaseWaitedMs = new long[PHASES.length];
  private Phase openPhase;
  private long phaseStartNanos;
  private long[] phaseWaitStart;

  // ── coordinator facts ────────────────────────────────────────────────────────────────────────

  private long depthSlots = -1;
  private int branchBlocks = -1;
  private int blocksApplied;

  // ── mempool-sink work ────────────────────────────────────────────────────────────────────────

  /** Time inside the mempool sink's own methods, by the coordinator phase it ran in. */
  private final long[] sinkNanos = new long[PHASES.length + 1];

  private int sinkDepth;
  private long sinkStartNanos;
  private long reAdmitNanos;
  private long revalidateNanos;
  private int rollbacks;
  private int readmitted;
  private int revalidatedTxs = -1;
  private int dropped;
  private String forward = "unknown";
  private boolean skippedRevalidate;

  private AdoptionPhaseTimers(long openedNanos, int mempoolBefore, AdoptionPhaseTimers previous) {
    this.previous = previous;
    this.openedNanos = openedNanos;
    this.mempoolBefore = mempoolBefore;
    this.gcStartMs = ForgePhaseTimers.jvmGcMillis();
    this.cpuStartNanos = Jvm.cpuNanos();
    this.waitStart = Jvm.waits();
  }

  /** The coordinator entered {@code reorg} at {@code nanos}, before it asked for the scope. */
  void entered(long nanos) {
    enteredNanos = nanos;
  }

  /** The adoption's shape: rollback depth in slots and the number of branch blocks. */
  void shape(long priorTipSlot, long ancestorSlot, int branchSize) {
    depthSlots = ancestorSlot >= 0 && priorTipSlot > ancestorSlot ? priorTipSlot - ancestorSlot : 0;
    branchBlocks = branchSize;
  }

  void begin(Phase p) {
    if (openPhase != null) {
      end(openPhase); // phases never overlap; a missed end is charged up to here
    }
    openPhase = p;
    phaseWaitStart = Jvm.waits();
    phaseStartNanos = System.nanoTime();
  }

  void end(Phase p) {
    if (openPhase != p) {
      return;
    }
    long now = System.nanoTime();
    long[] w = Jvm.waits();
    int i = p.ordinal();
    phaseNanos[i] += now - phaseStartNanos;
    phaseBlockedMs[i] += w[0] - phaseWaitStart[0];
    phaseWaitedMs[i] += w[1] - phaseWaitStart[1];
    openPhase = null;
  }

  /** One branch block went through the apply loop. */
  void blockApplied() {
    blocksApplied++;
  }

  /** The mempool sink entered one of its methods (re-entrant calls nest). */
  void sinkEnter() {
    if (sinkDepth++ == 0) {
      sinkStartNanos = System.nanoTime();
    }
  }

  void sinkExit() {
    if (--sinkDepth == 0) {
      sinkNanos[openPhase == null ? OUTSIDE : openPhase.ordinal()] +=
          System.nanoTime() - sinkStartNanos;
    }
  }

  /** The mempool sink's rollback: re-admit + revalidate timings and their counts. */
  void rollback(long reAdmitNs, int readmittedTxs, long revalidateNs, int before, int after) {
    rollbacks++;
    reAdmitNanos += reAdmitNs;
    revalidateNanos += revalidateNs;
    readmitted += readmittedTxs;
    if (revalidatedTxs < 0) {
      revalidatedTxs = 0;
    }
    revalidatedTxs += before;
    dropped += before - after;
  }

  /**
   * The mempool sink's forward rollback that re-admitted nothing and left the revalidate to the
   * batch flush (E42 Fix 2): the re-admit is timed, the revalidate is not run here at all.
   */
  void rollbackSkippedRevalidate(long reAdmitNs, int readmittedTxs) {
    rollbacks++;
    reAdmitNanos += reAdmitNs;
    readmitted += readmittedTxs;
    skippedRevalidate = true;
  }

  /** The first rollback inside the bracket decides whether the adoption is forward-only. */
  void forward(boolean isForward) {
    if ("unknown".equals(forward)) {
      forward = Boolean.toString(isForward);
    }
  }

  /** Close the bracket at {@code closedNanos}, unbind from the thread, and return the line. */
  String close(long closedNanos, int mempoolAfter) {
    String aborted = openPhase == null ? null : openPhase.label;
    if (openPhase != null) {
      end(openPhase);
    }
    if (previous == null) {
      CURRENT.remove();
    } else {
      CURRENT.set(previous);
    }
    long total = closedNanos - openedNanos;
    long sum = 0;
    for (long n : phaseNanos) {
      sum += n;
    }
    long[] w = Jvm.waits();
    long blocked = w[0] - waitStart[0];
    long waited = w[1] - waitStart[1];
    long cpu = Jvm.cpuNanos();
    StringBuilder sb = new StringBuilder(512);
    sb.append("[reconcile-timer] phases total=").append(ms(total));
    sb.append(" storeSwitch=").append(ms(phaseNanos[Phase.STORE_SWITCH.ordinal()]));
    sb.append(" heal=").append(ms(phaseNanos[Phase.HEAL.ordinal()]));
    sb.append(" (sink=").append(ms(sinkNanos[Phase.HEAL.ordinal()])).append(')');
    sb.append(" rollbackTo=").append(ms(phaseNanos[Phase.ROLLBACK.ordinal()]));
    sb.append(" (sink=").append(ms(sinkNanos[Phase.ROLLBACK.ordinal()]));
    sb.append(" reAdmit=").append(ms(reAdmitNanos));
    sb.append(" revalidate=").append(ms(revalidateNanos));
    sb.append(" revalidatedTxs=").append(revalidatedTxs);
    sb.append(" dropped=").append(dropped);
    sb.append(" readmitted=").append(readmitted);
    sb.append(" rollbacks=").append(rollbacks);
    sb.append(" skippedRevalidate=").append(skippedRevalidate).append(')');
    sb.append(" beginBatch=").append(ms(phaseNanos[Phase.BEGIN_BATCH.ordinal()]));
    sb.append(" apply=").append(ms(phaseNanos[Phase.APPLY.ordinal()]));
    sb.append(" (blocks=").append(blocksApplied);
    sb.append(" perBlockPrune=").append(ms(sinkNanos[Phase.APPLY.ordinal()])).append(')');
    sb.append(" commit=").append(ms(phaseNanos[Phase.COMMIT.ordinal()]));
    sb.append(" endBatch=").append(ms(phaseNanos[Phase.END_BATCH.ordinal()]));
    sb.append(" (flush=").append(ms(sinkNanos[Phase.END_BATCH.ordinal()])).append(')');
    sb.append(" other=").append(ms(total - sum));
    sb.append(" (sinkOutside=").append(ms(sinkNanos[OUTSIDE])).append(')');
    sb.append(" lockWait=").append(Jvm.CONTENTION ? Long.toString(blocked + waited) : "n/a");
    sb.append(" (blocked=").append(blocked).append(" waited=").append(waited);
    // Per phase, only where the thread waited at all: <phase>:<blocked>/<waited>.
    sb.append(" byPhase");
    for (Phase p : PHASES) {
      int i = p.ordinal();
      long pw = phaseBlockedMs[i] + phaseWaitedMs[i];
      if (pw != 0) {
        sb.append(' ').append(p.label).append(':').append(phaseBlockedMs[i]).append('/');
        sb.append(phaseWaitedMs[i]);
      }
    }
    sb.append(')');
    sb.append(" scopeWait=").append(enteredNanos < 0 ? "n/a" : ms(openedNanos - enteredNanos));
    sb.append(" cpu=").append(cpu < 0 || cpuStartNanos < 0 ? "n/a" : ms(cpu - cpuStartNanos));
    sb.append(" gc=").append(ForgePhaseTimers.jvmGcMillis() - gcStartMs);
    sb.append(" mempoolBefore=").append(mempoolBefore);
    sb.append(" mempoolAfter=").append(mempoolAfter);
    sb.append(" depthSlots=").append(depthSlots);
    sb.append(" branch=").append(branchBlocks);
    sb.append(" forward=").append(forward);
    if (aborted != null) {
      sb.append(" aborted=").append(aborted);
    }
    return sb.toString();
  }

  private static String ms(long nanos) {
    return String.format(Locale.ROOT, "%.1f", nanos / 1e6);
  }

  /** JVM thread counters, initialised on the first open (so only when the flag is on). */
  private static final class Jvm {
    static final ThreadMXBean MX = ManagementFactory.getThreadMXBean();
    static final boolean CONTENTION = enableContention();
    static final boolean CPU = cpuSupported();

    private static boolean enableContention() {
      try {
        if (!MX.isThreadContentionMonitoringSupported()) {
          return false;
        }
        if (!MX.isThreadContentionMonitoringEnabled()) {
          MX.setThreadContentionMonitoringEnabled(true);
        }
        return true;
      } catch (RuntimeException unsupported) {
        return false;
      }
    }

    private static boolean cpuSupported() {
      try {
        return MX.isCurrentThreadCpuTimeSupported() && MX.isThreadCpuTimeEnabled();
      } catch (RuntimeException unsupported) {
        return false;
      }
    }

    /** {blocked ms, waited ms} of the current thread; zeros without contention monitoring. */
    static long[] waits() {
      if (!CONTENTION) {
        return new long[2];
      }
      ThreadInfo info = MX.getThreadInfo(Thread.currentThread().threadId(), 0);
      if (info == null) {
        return new long[2];
      }
      return new long[] {Math.max(0, info.getBlockedTime()), Math.max(0, info.getWaitedTime())};
    }

    static long cpuNanos() {
      return CPU ? MX.getCurrentThreadCpuTime() : -1;
    }
  }
}
