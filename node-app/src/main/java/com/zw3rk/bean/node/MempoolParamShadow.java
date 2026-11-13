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

import com.zw3rk.bean.ledger.conway.ParamRule;
import com.zw3rk.bean.ledger.conway.ParamRuleOutcome;
import com.zw3rk.bean.ledger.conway.ParamShadow;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.node.perf.MetricsSections;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongUnaryOperator;

/**
 * B4 (count only): counts the transactions the from-genesis mempool admits that it would reject if
 * it ran on B1's parameters, and the reverse. It changes nothing.
 *
 * <p>The mempool offers a {@link ParamShadow.Sample} for each first-time admission verdict. {@link
 * #offer} only counts, bounds and enqueues (no lock beyond the mempool monitor the caller holds, no
 * wake-up of the worker). A daemon worker drains the queue every few milliseconds, picks B1's
 * ENACTED parameters for the epoch of the sample's slot ({@link GenesisParamState#enactedArrayFor}:
 * the question is what the network would reject, and the network holds every enacted key), and asks
 * the {@link Evaluator} for the per-rule outcome under G (the parameters the mempool used) and B1.
 *
 * <p>Counted per DISTINCT transaction id: a transaction offered again while its id is among the
 * last {@value #SEEN_CAP} is skipped as {@code duplicate}. The worker is the only thread that
 * touches the dedupe set, the example caps and the per-epoch tallies.
 *
 * <p>There is no mempool lifecycle hook to stop the worker on, so it is a daemon thread; {@link
 * #close} stops it (tests, and a boot that is torn down).
 */
final class MempoolParamShadow implements ParamShadow, AutoCloseable {

  private static final System.Logger LOG = System.getLogger(MempoolParamShadow.class.getName());

  /** The off switch (default on). */
  static final String PROPERTY = "cardano.bean.mempool.paramshadow";

  /** Judge one transaction in this many (default 1: all). A sampled run cannot gate the flip. */
  static final String SAMPLE_PROPERTY = "cardano.bean.mempool.paramshadow.sample";

  static final int QUEUE_CAP = 4096;
  static final int SEEN_CAP = 4096;
  static final int EXAMPLES_PER_RULE = 5;

  private static final HexFormat HEX = HexFormat.of();
  private static final String[] ORIGIN = {"local", "relayed"};
  private static final ParamRule[] RULES = ParamRule.values();

  /**
   * Judges one sample against B1; the seam that lets the first commit measure the plumbing alone.
   */
  @FunctionalInterface
  interface Evaluator {
    /** Never throws for a well-formed sample; a throw is counted as an error. */
    ParamRuleOutcome evaluate(Sample sample, ProtocolParams b1);

    /** Judges nothing: every sample is clean. */
    Evaluator NOOP = (sample, b1) -> ParamRuleOutcome.clean();
  }

  /** Reasons a sample is not judged. */
  enum Skip {
    NO_B1_EPOCH("no_b1_epoch"),
    UNMEASURED("unmeasured"),
    PROBE_DISAGREES("probe_disagrees"),
    STATE("state"),
    ERROR("error"),
    SAMPLED_OUT("sampled_out"),
    DUPLICATE("duplicate");

    final String label;

    Skip(String label) {
      this.label = label;
    }
  }

  private final GenesisParamState state;
  private final LongUnaryOperator epochOf;
  private final Evaluator evaluator;
  private final int sample;
  private final int queueCap;
  private final String evaluatorName;

  private final ConcurrentLinkedQueue<Sample> queue = new ConcurrentLinkedQueue<>();
  private final AtomicInteger depth = new AtomicInteger();
  private final AtomicLong offered = new AtomicLong();
  private final AtomicLong dropped = new AtomicLong();
  private final AtomicLong droppedThisEpoch = new AtomicLong();
  private final AtomicLong enqueueNanos = new AtomicLong();
  private final AtomicLong evalNanos = new AtomicLong();
  private final AtomicLong errors = new AtomicLong();
  private final AtomicLongArray probeDisagrees = new AtomicLongArray(RULES.length);
  private final AtomicLong enqueued = new AtomicLong();
  private final AtomicLong handled = new AtomicLong();
  private final AtomicLongArray skipped = new AtomicLongArray(Skip.values().length);
  private final AtomicLongArray judged = new AtomicLongArray(2);
  private final AtomicLongArray wouldRejectTxs = new AtomicLongArray(2);
  private final AtomicLongArray wouldReject = new AtomicLongArray(RULES.length * 2);
  private final AtomicLongArray wouldAdmit = new AtomicLongArray(RULES.length * 2);
  private final AtomicLong viewDiffersEpochs = new AtomicLong();
  private final AtomicLong cleanEpochs = new AtomicLong();
  private final AtomicLong lastWouldRejectEpoch = new AtomicLong(-1);

  // Worker-only state.
  private final Set<String> seen = new LinkedHashSet<>();
  private final int[] examples = new int[RULES.length * 2];
  private final Set<Long> differingEpochs = new java.util.HashSet<>();
  private long cachedEpoch = Long.MIN_VALUE;
  private long cachedGeneration = Long.MIN_VALUE;
  private ProtocolParams cachedB1;
  private long currentEpoch = Long.MIN_VALUE;
  private long epochJudged;
  private long epochWouldReject;

  /** H1: bean's phase-2 verdicts against the network's inclusion (see the class). */
  private final Phase2InclusionDifferential phase2;

  private volatile boolean running = true;
  private final Thread worker;

  private static MetricsSections.Registration registration;
  private MetricsSections.Registration mine;

  /** The shadow {@link #attach} last armed; closed by the next attach and by resetForTesting. */
  private static MempoolParamShadow current;

  /** Drop the metric section of an earlier boot in this JVM. For tests. */
  static synchronized void resetForTesting() {
    if (current != null) {
      current.close();
      current = null;
    }
    if (registration != null) {
      registration.close();
      registration = null;
    }
  }

  static boolean enabled() {
    return !"false".equalsIgnoreCase(System.getProperty(PROPERTY));
  }

  static int configuredSample() {
    try {
      return Math.max(1, Integer.parseInt(System.getProperty(SAMPLE_PROPERTY, "1")));
    } catch (NumberFormatException bad) {
      return 1;
    }
  }

  /**
   * Arm the shadow on the from-genesis mempool, after the boot refold has fed B1 every enacted
   * update, or log why not. Returns the shadow, or {@code null} when not armed. Never throws.
   *
   * @param b1 the B1 shadow (null or unbuilt: nothing to compare with)
   * @param mempool the node's mempool
   * @param mempoolBase the parameters the from-genesis arm gave the mempool; null on every other
   *     boot, which has no G to compare B1 with
   * @param networkId the network id the mempool validates against
   * @param epochLength slots per epoch of the from-genesis chain (all eras cross at epoch 0)
   */
  static synchronized MempoolParamShadow attach(
      GenesisParamShadow b1,
      com.zw3rk.bean.ledger.conway.Mempool mempool,
      ProtocolParams mempoolBase,
      int networkId,
      long epochLength) {
    if (current != null) {
      current.close(); // a re-attach stops the previous worker; none is left running
      current = null;
    }
    try {
      String why = null;
      if (!enabled()) {
        why = "switched off (-D" + PROPERTY + "=false)";
      } else if (mempool == null || mempoolBase == null) {
        why = "the mempool was not armed from genesis";
      } else if (b1 == null || !b1.built()) {
        why = "no B1 parameter state";
      } else if (epochLength <= 0) {
        why = "no epoch length";
      }
      if (why != null) {
        LOG.log(System.Logger.Level.INFO, "MEMPOOL-PARAM-SHADOW not armed: " + why);
        return null;
      }
      var epochs = com.zw3rk.bean.consensus.runtime.EpochSchedule.fromGenesis(epochLength);
      var probe = new com.zw3rk.bean.ledger.conway.ParamRuleProbe(networkId);
      MempoolParamShadow shadow =
          new MempoolParamShadow(
              b1.state(), epochs::epochOf, probe::evaluate, "probe", configuredSample(), QUEUE_CAP);
      // H1: admitted_never_carried asks the mempool what it still holds (outside the
      // differential's lock), and the optional Haskell oracle is armed from its properties.
      shadow.phase2.setHeld(mempool::hasTx);
      shadow.phase2.setOracle(Phase2SubmitOracle.fromProperties());
      mempool.setParamShadow(shadow);
      current = shadow;
      return shadow;
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "MEMPOOL-PARAM-SHADOW not armed: " + e);
      return null;
    }
  }

  MempoolParamShadow(
      GenesisParamState state,
      LongUnaryOperator epochOf,
      Evaluator evaluator,
      String evaluatorName,
      int sample,
      int queueCap) {
    this.state = state;
    this.epochOf = epochOf;
    this.evaluator = evaluator;
    this.evaluatorName = evaluatorName;
    this.sample = Math.max(1, sample);
    this.queueCap = Math.max(1, queueCap);
    this.phase2 = new Phase2InclusionDifferential(epochOf);
    this.worker = new Thread(this::run, "mempool-param-shadow");
    this.worker.setUncaughtExceptionHandler(NodeFatal.HANDLER); // WS78: node-wide
    this.worker.setDaemon(true);
    register();
    this.worker.start();
    LOG.log(
        System.Logger.Level.INFO,
        "MEMPOOL-PARAM-SHADOW armed: view=enacted evaluator="
            + evaluatorName
            + " queue="
            + this.queueCap
            + " sample="
            + this.sample
            + " phase2=inclusion-differential origin-split=on. Shadow only: it counts, nothing"
            + " reads it.");
  }

  private void register() {
    synchronized (MempoolParamShadow.class) {
      if (registration != null) {
        registration.close();
      }
      registration = MetricsSections.shared().register("mempool-param-shadow", this::prometheus);
      mine = registration;
    }
  }

  // ------------------------------------------------------------------ admission thread

  @Override
  public void offer(Sample s) {
    long t0 = System.nanoTime();
    try {
      recordPhase2(s);
      long n = offered.incrementAndGet();
      if (sample > 1 && n % sample != 0) {
        skipped.incrementAndGet(Skip.SAMPLED_OUT.ordinal());
        return;
      }
      if (!running) {
        return; // closed: nothing drains the queue any more
      }
      if (depth.incrementAndGet() > queueCap) {
        depth.decrementAndGet();
        dropped.incrementAndGet();
        droppedThisEpoch.incrementAndGet();
        return;
      }
      enqueued.incrementAndGet(); // before the offer: the drain compares it with `handled`
      queue.offer(s);
    } finally {
      enqueueNanos.addAndGet(System.nanoTime() - t0 + s.captureNanos());
    }
  }

  /** H1: every script-bearing verdict, never sampled out (a map put under its own lock). */
  private void recordPhase2(Sample s) {
    try {
      if (!s.tx().witnessSet().redeemers().isEmpty()) {
        phase2.record(
            s.tx().transaction().txId(),
            Phase2InclusionDifferential.classify(s.admitted(), s.rejectReason()),
            phase2.oracle() == null ? null : s.tx().standalone());
      }
    } catch (RuntimeException e) {
      errors.incrementAndGet();
    }
  }

  /**
   * H1: an adopted block, for the phase-2 differential of the attached shadow (none attached: a
   * no-op). The prune sink calls it with the block's transactions and the certified closure's ids.
   * Never throws.
   */
  static void observeIncluded(
      long slot,
      com.zw3rk.bean.ledger.conway.ConwayBlockBody body,
      java.util.Collection<byte[]> certifiedClosureIds) {
    MempoolParamShadow s;
    synchronized (MempoolParamShadow.class) {
      s = current;
    }
    if (s == null) {
      return;
    }
    try {
      s.phase2.onBlock(slot, body, certifiedClosureIds);
    } catch (RuntimeException e) {
      s.errors.incrementAndGet();
    }
  }

  /** H1: the phase-2 differential, for tests. */
  Phase2InclusionDifferential phase2() {
    return phase2;
  }

  // ------------------------------------------------------------------ worker

  private void run() {
    while (running) {
      int did = 0;
      Sample s;
      while (running && (s = queue.poll()) != null) {
        depth.decrementAndGet();
        did++;
        try {
          handle(s);
        } catch (RuntimeException e) {
          errors.incrementAndGet();
          skipped.incrementAndGet(Skip.ERROR.ordinal());
        } finally {
          handled.incrementAndGet();
        }
      }
      if (did == 0) {
        LockSupport.parkNanos(2_000_000L);
      }
    }
  }

  /** Test seam: wait (bounded) until the worker has handled everything enqueued so far. */
  void drainForTesting() {
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (handled.get() < enqueued.get() && System.nanoTime() < deadline) {
      LockSupport.parkNanos(1_000_000L);
    }
  }

  private void handle(Sample s) {
    long t0 = System.nanoTime();
    try {
      String id = HEX.formatHex(s.tx().transaction().txId());
      // Keyed by verdict too: a child rejected before its parent landed and admitted after it is
      // two
      // verdicts, and only the admitted one can be a would-reject.
      if (!seen.add(id + (s.admitted() ? '+' : '-'))) {
        skipped.incrementAndGet(Skip.DUPLICATE.ordinal());
        return;
      }
      if (seen.size() > SEEN_CAP) {
        var it = seen.iterator();
        it.next();
        it.remove();
      }
      long epoch = epochOf.applyAsLong(s.slot());
      closeEpochsBefore(epoch);
      ProtocolParams b1 = b1For(epoch);
      if (b1 == null) {
        skipped.incrementAndGet(Skip.NO_B1_EPOCH.ordinal());
        return;
      }
      ParamRuleOutcome out = evaluator.evaluate(s, b1);
      if (out.skipped() != null) {
        skipped.incrementAndGet(skipOf(out.skipped()).ordinal());
        return;
      }
      int o = s.localOrigin() ? 0 : 1;
      judged.incrementAndGet(o);
      epochJudged++;
      boolean any = false;
      if (s.admitted()) {
        boolean artefact = false;
        for (ParamRule r : out.b1Fail()) {
          if (out.gFail().contains(r)) {
            // Fails under G as well, yet the mempool admitted it: the probe lacks the state the
            // mempool judged with (cert state, accounts). An artefact of the probe, not a
            // difference of parameters: kept out of the would-reject number.
            artefact = true;
            probeDisagrees.incrementAndGet(r.ordinal());
            example(
                "PROBE-DISAGREES",
                r,
                o,
                id,
                epoch,
                "ADMITTED",
                out.gDetail().get(r),
                out.b1Detail().get(r));
            continue;
          }
          any = true;
          wouldReject.incrementAndGet(r.ordinal() * 2 + o);
          example("WOULD-REJECT", r, o, id, epoch, "ADMITTED", "pass", out.b1Detail().get(r));
        }
        if (artefact) {
          skipped.incrementAndGet(Skip.PROBE_DISAGREES.ordinal());
        }
        if (any) {
          wouldRejectTxs.incrementAndGet(o);
          epochWouldReject++;
          lastWouldRejectEpoch.set(epoch);
        }
      } else {
        for (ParamRule r : out.gFail()) {
          if (!out.b1Fail().contains(r)) {
            wouldAdmit.incrementAndGet(r.ordinal() * 2 + o);
            example(
                "WOULD-ADMIT",
                r,
                o,
                id,
                epoch,
                "REJECTED",
                String.valueOf(s.rejectReason()),
                "pass");
          }
        }
      }
    } finally {
      evalNanos.addAndGet(System.nanoTime() - t0);
    }
  }

  private static Skip skipOf(String reason) {
    for (Skip k : Skip.values()) {
      if (k.label.equals(reason)) {
        return k;
      }
    }
    return Skip.ERROR;
  }

  /** The epoch of a new sample closes the earlier ones: clean epochs are what the flip reads. */
  private void closeEpochsBefore(long epoch) {
    if (currentEpoch == Long.MIN_VALUE) {
      currentEpoch = epoch;
      return;
    }
    if (epoch <= currentEpoch) {
      return; // a rollback or an out-of-order slot never reopens a closed epoch
    }
    long drops = droppedThisEpoch.getAndSet(0);
    if (epochWouldReject > 0) {
      cleanEpochs.set(0);
    } else if (epochJudged > 0 && drops == 0 && sample == 1) {
      cleanEpochs.incrementAndGet();
    }
    LOG.log(
        System.Logger.Level.INFO,
        "MEMPOOL-PARAM-SHADOW epoch="
            + currentEpoch
            + " judged="
            + epochJudged
            + " would_reject_txs="
            + epochWouldReject
            + " dropped="
            + drops
            + " clean_epochs="
            + cleanEpochs.get());
    currentEpoch = epoch;
    epochJudged = 0;
    epochWouldReject = 0;
  }

  /** B4's view of B1 for {@code epoch}: the enacted array as {@link ProtocolParams}. */
  ProtocolParams b1For(long epoch) {
    if (state == null || epoch < 0) {
      return null;
    }
    long gen = state.generation();
    if (cachedB1 != null && cachedEpoch == epoch && cachedGeneration == gen) {
      return cachedB1;
    }
    ProtocolParams enacted = SnapshotLoader.protocolParamsFromArray(state.enactedArrayFor(epoch));
    ProtocolParams served = SnapshotLoader.protocolParamsFromArray(state.servedArrayFor(epoch));
    if (!java.util.Objects.equals(enacted, served) && differingEpochs.add(epoch)) {
      viewDiffersEpochs.incrementAndGet();
    }
    cachedEpoch = epoch;
    cachedGeneration = gen;
    cachedB1 = enacted;
    return enacted;
  }

  private void example(
      String kind,
      ParamRule rule,
      int origin,
      String id,
      long epoch,
      String real,
      String g,
      String b1) {
    int slot = rule.ordinal() * 2 + origin;
    if (examples[slot]++ >= EXAMPLES_PER_RULE) {
      return;
    }
    LOG.log(
        System.Logger.Level.WARNING,
        "[mempool-param-shadow] "
            + kind
            + " rule="
            + rule.label()
            + " tx="
            + id
            + " epoch="
            + epoch
            + " origin="
            + ORIGIN[origin]
            + " real="
            + real
            + " g="
            + g
            + " b1="
            + b1);
  }

  // ------------------------------------------------------------------ metrics

  String prometheus() {
    StringBuilder out = new StringBuilder(4096);
    gauge(
        out,
        "bean_mempool_param_shadow_enabled",
        "1 when the B4 shadow is attached to the armed from-genesis mempool.",
        1);
    out.append("# HELP bean_mempool_param_shadow_judged_total Admission verdicts whose")
        .append(" parameter rules were evaluated under both the mempool's parameters (G) and B1's")
        .append(" enacted parameters. Excludes capacity rejections, the first pass of a Plutus tx,")
        .append(" re-admission of held txs and anything in skipped_total. Per distinct tx id.\n")
        .append("# TYPE bean_mempool_param_shadow_judged_total counter\n");
    for (int o = 0; o < 2; o++) {
      out.append("bean_mempool_param_shadow_judged_total{origin=\"")
          .append(ORIGIN[o])
          .append("\"} ")
          .append(judged.get(o))
          .append('\n');
    }
    out.append("# HELP bean_mempool_param_shadow_would_reject_txs_total Distinct txs the mempool")
        .append(" ADMITTED that fail at least one rule under B1's enacted parameters.\n")
        .append("# TYPE bean_mempool_param_shadow_would_reject_txs_total counter\n");
    for (int o = 0; o < 2; o++) {
      out.append("bean_mempool_param_shadow_would_reject_txs_total{origin=\"")
          .append(ORIGIN[o])
          .append("\"} ")
          .append(wouldRejectTxs.get(o))
          .append('\n');
    }
    perRule(
        out,
        "bean_mempool_param_shadow_would_reject_total",
        "Distinct txs the mempool ADMITTED that fail this rule under B1's enacted parameters of"
            + " the tx's epoch. A tx failing two rules is counted under both.",
        wouldReject);
    perRule(
        out,
        "bean_mempool_param_shadow_would_admit_total",
        "Distinct txs the mempool REJECTED that fail this rule under the mempool's parameters (G)"
            + " and pass it under B1. The tx may still be invalid for another reason.",
        wouldAdmit);
    out.append("# HELP bean_mempool_param_shadow_probe_disagrees_total Admitted txs where a rule")
        .append(
            " fails under B1 AND under the mempool's own parameters (G), so it is an artefact of")
        .append(" the probe (no cert state or accounts), not a parameter difference. Not in")
        .append(
            " would_reject; the tx is also counted once in skipped_total{reason=probe_disagrees}.")
        .append("\n# TYPE bean_mempool_param_shadow_probe_disagrees_total counter\n");
    for (ParamRule r : RULES) {
      out.append("bean_mempool_param_shadow_probe_disagrees_total{rule=\"")
          .append(r.label())
          .append("\"} ")
          .append(probeDisagrees.get(r.ordinal()))
          .append('\n');
    }
    counter(
        out,
        "bean_mempool_param_shadow_dropped_total",
        "Samples dropped because the queue was full. Those txs are NOT judged.",
        dropped.get());
    out.append("# HELP bean_mempool_param_shadow_skipped_total Samples not judged, by reason:")
        .append(
            " duplicate (same txid and verdict seen recently), unmeasured (the mempool measured")
        .append(
            " no reference-script total: a Dijkstra-seam tx, or one refused before that), state,")
        .append(
            " no_b1_epoch, sampled_out, error. probe_disagrees is NOT a skip: it counts admitted")
        .append(" txs that were judged and had a rule fail under both G and B1 (see")
        .append(" probe_disagrees_total).\n")
        .append("# TYPE bean_mempool_param_shadow_skipped_total counter\n");
    for (Skip k : Skip.values()) {
      out.append("bean_mempool_param_shadow_skipped_total{reason=\"")
          .append(k.label)
          .append("\"} ")
          .append(skipped.get(k.ordinal()))
          .append('\n');
    }
    counter(
        out,
        "bean_mempool_param_shadow_errors_total",
        "Exceptions inside the evaluator or the worker (the shadow carried on).",
        errors.get());
    counter(
        out,
        "bean_mempool_param_shadow_enqueue_nanos_total",
        "Nanoseconds the ADMISSION thread spent capturing and enqueueing samples.",
        enqueueNanos.get());
    counter(
        out,
        "bean_mempool_param_shadow_eval_nanos_total",
        "Nanoseconds the WORKER thread spent judging samples.",
        evalNanos.get());
    gauge(
        out,
        "bean_mempool_param_shadow_queue_depth",
        "Samples waiting for the worker.",
        depth.get());
    gauge(
        out,
        "bean_mempool_param_shadow_clean_epochs",
        "Consecutive completed epochs with judged > 0, no would-reject, no drop and sample 1,"
            + " newest first. An epoch with no traffic neither adds nor resets. A would-reject"
            + " resets it to 0.",
        cleanEpochs.get());
    gauge(
        out,
        "bean_mempool_param_shadow_last_would_reject_epoch",
        "Epoch of the newest would-reject, -1 if none this process.",
        lastWouldRejectEpoch.get());
    counter(
        out,
        "bean_mempool_param_shadow_view_differs_epochs_total",
        "Judged epochs in which B1's served and enacted views differ (a deferred key was enacted)."
            + " In those epochs the choice of the enacted view mattered.",
        viewDiffersEpochs.get());
    phase2.prometheus(out);
    return out.toString();
  }

  private static void perRule(StringBuilder out, String name, String help, AtomicLongArray a) {
    out.append("# HELP ").append(name).append(' ').append(help).append('\n');
    out.append("# TYPE ").append(name).append(" counter\n");
    for (ParamRule r : RULES) {
      for (int o = 0; o < 2; o++) {
        out.append(name)
            .append("{rule=\"")
            .append(r.label())
            .append("\",origin=\"")
            .append(ORIGIN[o])
            .append("\"} ")
            .append(a.get(r.ordinal() * 2 + o))
            .append('\n');
      }
    }
  }

  private static void counter(StringBuilder out, String name, String help, long v) {
    out.append("# HELP ").append(name).append(' ').append(help).append('\n');
    out.append("# TYPE ").append(name).append(" counter\n");
    out.append(name).append(' ').append(v).append('\n');
  }

  private static void gauge(StringBuilder out, String name, String help, long v) {
    out.append("# HELP ").append(name).append(' ').append(help).append('\n');
    out.append("# TYPE ").append(name).append(" gauge\n");
    out.append(name).append(' ').append(v).append('\n');
  }

  // ------------------------------------------------------------------ test and shutdown access

  Map<String, Long> countsForTesting() {
    Map<String, Long> m = new java.util.TreeMap<>();
    m.put("offered", offered.get());
    m.put("dropped", dropped.get());
    m.put("errors", errors.get());
    m.put("queue_depth", (long) depth.get());
    m.put("judged_local", judged.get(0));
    m.put("judged_relayed", judged.get(1));
    m.put("would_reject_txs_local", wouldRejectTxs.get(0));
    m.put("would_reject_txs_relayed", wouldRejectTxs.get(1));
    for (ParamRule r : RULES) {
      long wr = wouldReject.get(r.ordinal() * 2) + wouldReject.get(r.ordinal() * 2 + 1);
      long wa = wouldAdmit.get(r.ordinal() * 2) + wouldAdmit.get(r.ordinal() * 2 + 1);
      if (wr != 0) {
        m.put("would_reject_" + r.label(), wr);
      }
      if (wa != 0) {
        m.put("would_admit_" + r.label(), wa);
      }
      if (probeDisagrees.get(r.ordinal()) != 0) {
        m.put("probe_disagrees_" + r.label(), probeDisagrees.get(r.ordinal()));
      }
    }
    for (Skip k : Skip.values()) {
      long v = skipped.get(k.ordinal());
      if (v != 0) {
        m.put("skipped_" + k.label, v);
      }
    }
    m.put("clean_epochs", cleanEpochs.get());
    return m;
  }

  /** Test seam: true while the worker thread is alive (waits up to 2 s for it to stop). */
  boolean workerAliveForTesting() throws InterruptedException {
    worker.join(2_000);
    return worker.isAlive();
  }

  long enqueueNanosForTesting() {
    return enqueueNanos.get();
  }

  long evalNanosForTesting() {
    return evalNanos.get();
  }

  String evaluatorName() {
    return evaluatorName;
  }

  @Override
  public void close() {
    running = false;
    LockSupport.unpark(worker);
    // B4 nit: a closed shadow holds no queue. The worker stops after the sample it is judging, so
    // what is left would sit there (and show in queue_depth) for the life of the object.
    while (queue.poll() != null) {
      depth.decrementAndGet();
      handled.incrementAndGet();
    }
    Phase2SubmitOracle oracle = phase2.oracle();
    if (oracle != null) {
      oracle.close();
    }
    synchronized (MempoolParamShadow.class) {
      if (registration != null && registration == mine) {
        registration.close();
        registration = null;
      }
    }
  }
}
