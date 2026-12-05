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
package com.zw3rk.bean.plutus.uplc;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Level 2a of the Plutus script compilation cache: the pre-evaluated closed validator prefix.
 *
 * <p>A phase-2 run evaluates {@code Apply^k(V, args)} where {@code V} is the closed decoded
 * validator, {@code k} is 3 for a V1/V2 spending script, 2 for any other V1/V2 script and 1 for
 * V3/V4, and the baseline charges {@code startup, APPLY*k, trace(V)} before touching an argument.
 * The {@code trace(V)} — the evaluation of {@code V} in the empty environment down to its function
 * value {@code v} — depends only on {@code V}, the builtin-semantics variant and the machine
 * parameters (rules, protocol version, program version): never on the redeemer arguments, the
 * budget ceiling, or the cost numbers. So the second use of a cached program ({@link
 * PlutusProgramCache.Decoded}) records that trace once, under a DeepStack counting run, as a
 * cost-model-independent {@link ChargeLog} (step-kind runs plus builtin applications with
 * snapshotted constant arguments), and every later redeemer replays it through its own cost model
 * ({@link CostModel#chargePrefix}) and resumes from {@code v} ({@link CekMachine#evaluateApplied}),
 * skipping the dispatch of the whole prefix.
 *
 * <p>Parity: the log is the exact charge sequence the baseline would emit (the recorder observes
 * through {@link CostModel#addTermCost}/{@link CostModel#addBuiltinCost}, which also charge the
 * recording model, so the recorded value {@code v} is the baseline's own); replay calls the same
 * two methods in the same order on the live model, so tallying, NDC-1 text shadowing and the {@link
 * CostModel.BudgetExhausted} failure point (and spent) are identical. A fast path adds the memoized
 * per-dimension totals directly when the model is plain (no tally, no shadowing), nothing
 * saturated, and the simulated peaks fit the ceiling — valid because with no saturation the
 * sequential charges are plain additions that never breach.
 *
 * <p>If the trace itself fails with a {@link CekMachine.CekException} (an {@code Error} term, a
 * failing builtin — deterministic, argument-independent), the template keeps the log and the
 * message: replay charges the prefix and then throws, exactly as the baseline charges-then-throws.
 * Any other recording failure (budget exhaustion under the recording ceiling, the log-entry cap, an
 * unexpected throwable) marks the program NOT_PREFIXABLE: at most one capped recording run is ever
 * spent on a program that cannot be prefixed, and its redeemers take the plain path.
 */
public final class PrefixTemplate {

  /** System property gating the whole tier ({@code -Dcardano.bean.plutus.prefix=false} to cut). */
  public static final String ENABLE_PROPERTY = "cardano.bean.plutus.prefix";

  /** Whether the prefix tier may build and serve templates. */
  public static boolean enabled() {
    return Boolean.parseBoolean(System.getProperty(ENABLE_PROPERTY, "true"));
  }

  /** Sentinel for a program+variant that cannot be prefixed: always take the plain path. */
  static final PrefixTemplate NOT_PREFIXABLE =
      new PrefixTemplate(null, null, new ChargeLog(0), "not-prefixable-sentinel", true);

  private final CostModelFromFlat.CostModelTemplate variant;
  private final CekMachine.CekValue value;
  private final ChargeLog log;
  private final String prefixError;
  private final boolean notPrefixable;

  /** The memoized per-model costings, keyed by model identity (benign races recompute). */
  private volatile CostedPrefix memo;

  private PrefixTemplate(
      CostModelFromFlat.CostModelTemplate variant,
      CekMachine.CekValue value,
      ChargeLog log,
      String prefixError,
      boolean notPrefixable) {
    this.variant = variant;
    this.value = value;
    this.log = log;
    this.prefixError = prefixError;
    this.notPrefixable = notPrefixable;
  }

  /** The builtin-semantics variant this template was recorded under. */
  public CostModelFromFlat.CostModelTemplate variant() {
    return variant;
  }

  /**
   * The pre-evaluated validator value to resume from ({@link CekMachine#evaluateApplied}). {@code
   * null} when the trace itself failed — {@link #prefixError} is set then, and replay throws after
   * charging without resuming.
   */
  public CekMachine.CekValue value() {
    return value;
  }

  /** The trace failure message, or {@code null} when the trace succeeded. */
  public String prefixError() {
    return prefixError;
  }

  /**
   * Fetch-or-build the template for {@code (decoded, variant)}, recording the {@code uses}-th use.
   * Builds at most once per variant (from the second use); returns {@code null} when the tier is
   * disabled, the program is not yet hot, or it proved NOT_PREFIXABLE.
   *
   * <p>Recording never runs on the caller: the second use enqueues the recording run on the bounded
   * daemon recorder pool and returns {@code null} immediately, so the adoption thread falls back to
   * the plain tier without blocking. Later uses serve the installed template.
   *
   * @param decoded the cached decoded program (its {@code term()} is the closed validator)
   * @param uses the post-increment use count (builds when {@code uses >= 2})
   * @param params the machine parameters the trace runs under (caller's own)
   * @param callerModel the caller's live cost model (lends its halves + variant, never charged)
   * @param recordCeiling the recording-run budget (the tx cap, redeemer-independent)
   * @param logCap maximum recorded charges before the program is NOT_PREFIXABLE
   */
  public static PrefixTemplate forUses(
      PlutusProgramCache.Decoded decoded,
      int uses,
      CostModelFromFlat.CostModelTemplate variant,
      CekMachine.MachineParameters params,
      CostModel callerModel,
      ExBudget recordCeiling,
      int logCap) {
    if (!enabled() || uses < 2) {
      return null;
    }
    ConcurrentHashMap<CostModelFromFlat.CostModelTemplate, PrefixTemplate> map = decoded.prefixes();
    PrefixTemplate installed = map.get(variant);
    if (installed != null) {
      return installed.notPrefixable ? null : installed;
    }
    // Snapshot the immutable build inputs before submitting: the validator AST is immutable once
    // decoded, the params record / ceiling record / variant / cap are values, and the recording
    // model is a fresh copy of the caller's halves — the worker never touches the caller's live
    // charging state.
    UplcAst.Term term = decoded.program().term();
    CostModel recording = callerModel.copyForRecording(recordCeiling);
    PrefixKey key = new PrefixKey(decoded, variant);
    if (!IN_FLIGHT.add(key)) {
      return null;
    }
    try {
      COMPILER.execute(
          new PrefixTask(key, map, term, variant, params, recording, recordCeiling, logCap));
    } catch (RuntimeException e) {
      IN_FLIGHT.remove(key);
    }
    return null;
  }

  /**
   * Test hook: wait until the background recorder is idle (nothing in flight, queue drained, no
   * active build), or {@code timeoutMs} elapses. Returns without failing on timeout; the caller
   * then observes whatever the fast path serves.
   */
  static void awaitPendingForTest(long timeoutMs) throws InterruptedException {
    long deadline = System.currentTimeMillis() + timeoutMs;
    while (System.currentTimeMillis() < deadline) {
      if (IN_FLIGHT.isEmpty()
          && COMPILER.getQueue().isEmpty()
          && COMPILER.getActiveCount() == 0) {
        return;
      }
      Thread.sleep(1);
    }
  }

  /** (Entry, variant) pairs with a recording queued or running (dedup: at most one build each). */
  private static final Set<PrefixKey> IN_FLIGHT = ConcurrentHashMap.newKeySet();

  /**
   * Bounded daemon recorder pool: 2 threads, 64-deep queue, drop-on-full. A discarded offer also
   * drops its in-flight claim (see the handler), so a later use retries once the queue drains.
   * Never a {@code CallerRunsPolicy}: evaluator threads must not block on recording.
   */
  private static final ThreadPoolExecutor COMPILER =
      new ThreadPoolExecutor(
          2,
          2,
          60L,
          TimeUnit.SECONDS,
          new ArrayBlockingQueue<>(64),
          r -> {
            Thread thread = new Thread(r, "bean-uplc-prefix-compile");
            thread.setDaemon(true);
            return thread;
          },
          new ThreadPoolExecutor.DiscardPolicy() {
            @Override
            public void rejectedExecution(Runnable r, ThreadPoolExecutor e) {
              super.rejectedExecution(r, e);
              if (r instanceof PrefixTask task) {
                IN_FLIGHT.remove(task.key);
              }
            }
          });

  /** One background recording: build the template from the snapshot, then install the winner. */
  private record PrefixTask(
      PrefixKey key,
      ConcurrentHashMap<CostModelFromFlat.CostModelTemplate, PrefixTemplate> map,
      UplcAst.Term term,
      CostModelFromFlat.CostModelTemplate variant,
      CekMachine.MachineParameters params,
      CostModel recording,
      ExBudget recordCeiling,
      int logCap)
      implements Runnable {
    @Override
    public void run() {
      try {
        map.putIfAbsent(variant, build(term, variant, params, recording, recordCeiling, logCap));
      } finally {
        IN_FLIGHT.remove(key);
      }
    }
  }

  /** Identity of one in-flight recording: the entry plus the variant it records under. */
  private record PrefixKey(
      PlutusProgramCache.Decoded decoded, CostModelFromFlat.CostModelTemplate variant) {}

  /**
   * The per-model costing of this template's log: totals and running peaks per argument count
   * {@code k = 1..3}, plus whether any charge saturated. Keyed by the charging model's machine and
   * builtin halves (identity) and its text measure; recomputed when the key mismatches.
   */
  static final class CostedPrefix {
    final CostModel.CekMachineCosts machineId;
    final BuiltinCostModel builtinsId;
    final boolean textByBytes;
    final long[] cpu = new long[4];
    final long[] mem = new long[4];
    final long[] peakCpu = new long[4];
    final long[] peakMem = new long[4];
    final boolean[] overflow = new boolean[4];

    CostedPrefix(
        CostModel.CekMachineCosts machineId, BuiltinCostModel builtinsId, boolean textByBytes) {
      this.machineId = machineId;
      this.builtinsId = builtinsId;
      this.textByBytes = textByBytes;
    }
  }

  /** The memoized costing for {@code cost}'s model, recomputed on a key mismatch. */
  CostedPrefix costedFor(CostModel cost) {
    CostedPrefix current = memo;
    if (current != null
        && current.machineId == cost.machineCosts()
        && current.builtinsId == cost.builtinModel()
        && current.textByBytes == cost.textByBytes()) {
      return current;
    }
    CostedPrefix fresh = costedFresh(cost);
    memo = fresh;
    return fresh;
  }

  /** Simulate the prefix charges under {@code cost}'s tables without charging it. */
  private CostedPrefix costedFresh(CostModel cost) {
    CostedPrefix out =
        new CostedPrefix(cost.machineCosts(), cost.builtinModel(), cost.textByBytes());
    // Field assignment (not publication): the instance escapes only via the volatile memo.
    long[] stepCpu = cost.machineCosts().stepCpu();
    long[] stepMem = cost.machineCosts().stepMem();
    long startupCpu = cost.machineCosts().startup().cpu();
    long startupMem = cost.machineCosts().startup().memory();
    long applyCpu = stepCpu[CostModel.STEP_APPLY];
    long applyMem = stepMem[CostModel.STEP_APPLY];
    for (int k = 1; k <= 3; k++) {
      long cpu = 0;
      long mem = 0;
      long peakCpu = 0;
      long peakMem = 0;
      boolean overflow = false;
      // startup once, then k APPLY steps, then the recorded trace: the baseline's order.
      long[] cpuState = {cpu, peakCpu, overflow ? 1 : 0};
      long[] memState = {mem, peakMem, overflow ? 1 : 0};
      ChargeLog.fold(cpuState, startupCpu);
      ChargeLog.fold(memState, startupMem);
      for (int r = 0; r < k; r++) {
        ChargeLog.fold(cpuState, applyCpu);
        ChargeLog.fold(memState, applyMem);
      }
      cpu = cpuState[0];
      mem = memState[0];
      peakCpu = cpuState[1];
      peakMem = memState[1];
      overflow = cpuState[2] != 0 || memState[2] != 0;
      long[] sim = log.simulate(cost, cpu, mem, peakCpu, peakMem, overflow);
      cpu = sim[0];
      mem = sim[1];
      peakCpu = sim[2];
      peakMem = sim[3];
      overflow = sim[4] != 0;
      out.cpu[k] = cpu;
      out.mem[k] = mem;
      out.peakCpu[k] = peakCpu;
      out.peakMem[k] = peakMem;
      out.overflow[k] = overflow;
    }
    // The instance escapes only via the volatile memo write in costedFor.
    return out;
  }

  /** Replay this template's charges into {@code cost} (the slow path; see {@link ChargeLog}). */
  void replayInto(CostModel cost) {
    log.replayInto(cost);
  }

  /** The recorded charge entries (for diagnostics; the live replay path is {@link #replayInto}). */
  int entryCount() {
    return log.entries.size();
  }

  /** Record the validator trace, or a sentinel when the program cannot be prefixed. */
  private static PrefixTemplate build(
      UplcAst.Term validator,
      CostModelFromFlat.CostModelTemplate variant,
      CekMachine.MachineParameters params,
      CostModel callerModel,
      ExBudget recordCeiling,
      int logCap) {
    CostModel recording = callerModel.copyForRecording(recordCeiling);
    ChargeLog log = new ChargeLog(logCap);
    recording.setChargeLog(log);
    CekMachine.CekValue value;
    try {
      // Re-entrant on a DeepStack worker (the phase-2 path already is one): runs in place.
      value =
          DeepStack.run(
              "uplc-prefix", () -> CekMachine.evaluatePrefix(validator, recording, params));
    } catch (CekMachine.CekException e) {
      // Deterministic trace failure (Error term, failing builtin): the charges stand and replay
      // throws after charging, exactly as the baseline charges-then-throws.
      return new PrefixTemplate(variant, null, log, e.getMessage(), false);
    } catch (RuntimeException | Error e) {
      // Budget exhaustion under the recording ceiling, the log-entry cap, or anything unexpected:
      // not prefixable. The plain path reproduces whatever verdict the program has.
      return NOT_PREFIXABLE;
    }
    return new PrefixTemplate(variant, value, log, null, false);
  }

  /**
   * Thrown out of the recording sink when the trace exceeds its log-entry cap: aborts the single
   * capped recording run so a non-terminating (or prefix-huge) validator cannot spin the recorder.
   * Never constructed outside recording; the builtin wrapper rethrows it ahead of its failure
   * mapping (see {@link CekErrors#callSaturated}).
   */
  static final class LogCapExceeded extends RuntimeException {
    LogCapExceeded() {
      super("prefix log cap exceeded");
    }
  }

  /**
   * The package-private recording sink: while a {@link CostModel} carries it (see {@link
   * CostModel#setChargeLog}), every step charge appends its kind (consecutive runs coalesced) and
   * every builtin charge snapshots its constant arguments, alongside the live charge. The sequence
   * is cost-model-independent; replaying it through {@link CostModel#addTermCost} / {@link
   * CostModel#addBuiltinCost} reproduces the baseline's charges — tally, NDC-1 shadow and failure
   * point included — under any model.
   */
  static final class ChargeLog {
    /**
     * Fold one delta into a {@code [total, peak, overflow]} simulation triple: flags both the
     * positive ({@code Long.MAX_VALUE}) and negative ({@code Long.MIN_VALUE}) saturation clamps of
     * {@link CostingFun#satAdd}, so any flagged prefix takes the exact replay path.
     */
    static void fold(long[] state, long delta) {
      if (delta > 0 && state[0] > Long.MAX_VALUE - delta) {
        state[2] = 1;
      } else if (delta < 0 && state[0] < Long.MIN_VALUE - delta) {
        state[2] = 1;
      }
      state[0] = CostingFun.satAdd(state[0], delta);
      if (state[0] > state[1]) {
        state[1] = state[0];
      }
    }

    /** One straight-line run of {@code count} charges of step {@code kind}. */
    private record Run(int kind, int count) {}

    /** One saturated builtin application with its snapshotted constant arguments. */
    private record Builtin(UplcAst.BuiltinFunction fn, List<UplcAst.Const> args) {}

    private final List<Object> entries = new ArrayList<>();
    private final int cap;
    private long total;

    ChargeLog(int cap) {
      this.cap = cap;
    }

    void addRun(int kind) {
      if (++total > cap) {
        throw new LogCapExceeded();
      }
      int last = entries.size() - 1;
      if (last >= 0
          && entries.get(last) instanceof Run(var lastKind, var lastCount)
          && lastKind == kind) {
        entries.set(last, new Run(kind, lastCount + 1));
        return;
      }
      entries.add(new Run(kind, 1));
    }

    void addBuiltin(UplcAst.BuiltinFunction fn, List<UplcAst.Const> args) {
      if (++total > cap) {
        throw new LogCapExceeded();
      }
      // The live list may be the machine's reused scratch view: snapshot it now.
      entries.add(new Builtin(fn, List.copyOf(args)));
    }

    /** Replay every recorded charge into {@code cost} in baseline order. */
    void replayInto(CostModel cost) {
      for (Object entry : entries) {
        if (entry instanceof Run(var kind, var count)) {
          for (int i = 0; i < count; i++) {
            cost.addTermCost(kind);
          }
        } else if (entry instanceof Builtin(var fn, var args)) {
          cost.addBuiltinCost(fn, args);
        }
      }
    }

    /**
     * Simulate the recorded charges under {@code cost}'s tables starting from the given running
     * totals, returning {@code [cpu, mem, peakCpu, peakMem, overflow]}. Peaks are tracked over the
     * signed sums (int64 parameters may be negative); any positive overflow flags the slow path,
     * which replays exactly.
     */
    long[] simulate(
        CostModel cost, long cpu, long mem, long peakCpu, long peakMem, boolean overflow) {
      long[] stepCpu = cost.machineCosts().stepCpu();
      long[] stepMem = cost.machineCosts().stepMem();
      long[] cpuState = {cpu, peakCpu, overflow ? 1 : 0};
      long[] memState = {mem, peakMem, overflow ? 1 : 0};
      for (Object entry : entries) {
        if (entry instanceof Run(var kind, var count)) {
          long dCpu = stepCpu[kind];
          long dMem = stepMem[kind];
          for (int i = 0; i < count; i++) {
            fold(cpuState, dCpu);
            fold(memState, dMem);
          }
        } else if (entry instanceof Builtin(var fn, var args)) {
          ExBudget delta = cost.builtinModel().cost(fn, args, cost.textByBytes());
          fold(cpuState, delta.cpu());
          fold(memState, delta.memory());
        }
      }
      long ov = (cpuState[2] != 0 || memState[2] != 0) ? 1 : 0;
      return new long[] {cpuState[0], memState[0], cpuState[1], memState[1], ov};
    }
  }
}
