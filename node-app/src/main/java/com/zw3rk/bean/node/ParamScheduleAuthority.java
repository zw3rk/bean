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

import com.zw3rk.bean.node.leios.LeiosParamsSchedule;
import com.zw3rk.bean.node.perf.MetricsSections;
import java.util.Locale;

/**
 * PARAM-RESTORE (phase 1): whether the governed-parameter schedules ({@link
 * LeiosParamsSchedule}, {@link RefScriptCapSchedule}) were rebuilt from the local chain, or hold
 * only the genesis values.
 *
 * <p>Both schedules live in memory. On a from-genesis boot the re-fold of the local chain through
 * the RATIFY monitor rebuilds them (the sink is wired before the replay, {@code LedgerStage}); that
 * is the only thing that makes them right after a restart today. This class names that fact, logs
 * the resulting table, exports it as a gauge, and can refuse a producer that would run on genesis
 * values. It changes no schedule and no consensus decision.
 *
 * <p>A schedule is <b>authoritative</b> when it was rebuilt from the local chain through the RATIFY
 * monitor, from block 0, without a candidate failure; or when the chain was empty (a cold start:
 * the genesis values ARE the network's). That is a statement about how the table was built, not a
 * proof that it equals what the network enacted. Known blind spot: a boundary whose prior pulser
 * was never frozen enacts nothing WITHOUT throwing ("no pulser frozen for E-1; enacting nothing"),
 * so it is neither counted nor detected here.
 *
 * <p>It is not authoritative when the RATIFY candidate threw at one or more boundaries during the
 * re-fold ({@link RatifyMonitor#enactCandidateFailures}: that boundary's enactment is missing from
 * the table); it is a <b>genesis fallback</b> when there is no monitor, when the re-fold was
 * refused because the store does not hold block 0 (STO25-1), or on a snapshot boot whose array has
 * no Leios keys (the schedule starts from the dijkstra genesis file).
 *
 * <p>A schedule that holds a refused enactment (key 45 above the W42 wire ceiling, {@link
 * LeiosParamsSchedule#rejectedEnactmentInForce()}) is not authoritative either: the gauge turns 0
 * while it holds, the {@code bean_leios_param_rejected_*} metrics say why, and it is not counted as
 * a candidate failure.
 *
 * <p>Phase 2 adds two authoritative sources: {@link Source#SNAPSHOT_ARRAY} (a snapshot boot seeded
 * from the Leios keys of the snapshot's array, the follow then re-crossing every later boundary)
 * and {@link Source#CHECKPOINT_SIDECAR} (a TRUST resume: that base plus the enacted history stored
 * with the checkpoint, {@link ParamRestore}). Both are subject to the same candidate-failure rule.
 *
 * <p><b>Count first, then refuse</b> (owner decision 2026-10-25). While {@value #REFUSE_PROPERTY}
 * is false (the default) a genesis-fallback Leios schedule logs ERROR and exports gauge 0, and the
 * node keeps running. The later flip of the refusal is a change of that default: with the property
 * true a block producer on a genesis-fallback Leios schedule fails the boot with {@link Refused}.
 */
final class ParamScheduleAuthority {

  private static final System.Logger LOG = System.getLogger(ParamScheduleAuthority.class.getName());

  /** Set to {@code true} to make a producer refuse to start on a genesis-fallback schedule. */
  static final String REFUSE_PROPERTY = "cardano.bean.param.refuseGenesisFallback";

  private ParamScheduleAuthority() {}

  /** Where the schedules' content came from. */
  enum Source {
    /** The local chain was re-folded from block 0 through an armed RATIFY monitor. */
    REFOLD("refold"),
    /** The chain store was empty: the genesis values are the network's. */
    COLD_START("cold-start"),
    /**
     * A snapshot boot whose array has no Leios keys: seeded from the dijkstra genesis. Not
     * authoritative, since an enactment at or before the snapshot cannot be told from none.
     */
    SNAPSHOT_GENESIS_BASE("snapshot-genesis-base"),
    /** A snapshot boot seeded from the Leios keys of the snapshot's array (phase 2). */
    SNAPSHOT_ARRAY("snapshot-array"),
    /** A TRUST resume: the snapshot array plus the enacted history stored with the checkpoint. */
    CHECKPOINT_SIDECAR("checkpoint-sidecar"),
    /** No usable re-fold: only the genesis values. */
    GENESIS_FALLBACK("genesis-fallback");

    private final String label;

    Source(String label) {
      this.label = label;
    }

    String label() {
      return label;
    }

    /** A snapshot boot: its mempool takes the ref-script caps from the served array. */
    boolean fromSnapshot() {
      return this == SNAPSHOT_GENESIS_BASE || this == SNAPSHOT_ARRAY || this == CHECKPOINT_SIDECAR;
    }
  }

  /**
   * @param source where the content came from
   * @param authoritative whether it is what the network enacted (see the class doc)
   * @param reason why not, or an empty string
   * @param candidateFailures the RATIFY candidate failures the decision was taken with; the log
   *     line prints this value, so the line and the decision cannot disagree
   */
  record Decision(
      Source source, boolean authoritative, String reason, long candidateFailures) {
    Decision(Source source, boolean authoritative, String reason) {
      this(source, authoritative, reason, 0L);
    }
  }

  /** The boot refused by {@link #report} when {@value #REFUSE_PROPERTY} is true. */
  static final class Refused extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    Refused(String message) {
      super(message);
    }
  }

  /**
   * The decision, from facts the boot already has.
   *
   * @param snapshotBoot the boot restored from a snapshot
   * @param monitorPresent the boot has a RATIFY monitor that feeds the schedules
   * @param refoldComplete from genesis: the re-fold ran (or had nothing to run) over a store that
   *     holds block 0 with the monitor armed
   * @param refoldedBlocks the number of blocks in the store when the re-fold started
   */
  static Decision decide(
      boolean snapshotBoot, boolean monitorPresent, boolean refoldComplete, long refoldedBlocks) {
    return decide(snapshotBoot, monitorPresent, refoldComplete, refoldedBlocks, 0L);
  }

  /**
   * As above, with the number of boundaries at which the RATIFY candidate threw during the re-fold
   * ({@link RatifyMonitor#enactCandidateFailures}, read when the boot reports). Each is an
   * enactment missing from the schedule, so a re-fold with any is not authoritative.
   */
  static Decision decide(
      boolean snapshotBoot,
      boolean monitorPresent,
      boolean refoldComplete,
      long refoldedBlocks,
      long candidateFailures) {
    return decide(
        snapshotBoot,
        monitorPresent,
        refoldComplete,
        refoldedBlocks,
        candidateFailures,
        ParamRestore.Seeded.NONE);
  }

  /**
   * As above, with what the snapshot / checkpoint seeding did ({@link ParamRestore#apply}). A
   * snapshot boot is authoritative only when the array carried the Leios keys that became the
   * base; a Conway-length array leaves {@link Source#SNAPSHOT_GENESIS_BASE}.
   */
  static Decision decide(
      boolean snapshotBoot,
      boolean monitorPresent,
      boolean refoldComplete,
      long refoldedBlocks,
      long candidateFailures,
      ParamRestore.Seeded seed) {
    return decide(
        snapshotBoot,
        monitorPresent,
        refoldComplete,
        refoldedBlocks,
        candidateFailures,
        seed,
        true);
  }

  /**
   * As above; {@code refoldAttempted} false (C4): the from-genesis re-fold did not run on this boot
   * at all (no shelley genesis, or no ledger state tracker), which the reason of a fallback says
   * instead of blaming the store or the monitor.
   */
  static Decision decide(
      boolean snapshotBoot,
      boolean monitorPresent,
      boolean refoldComplete,
      long refoldedBlocks,
      long candidateFailures,
      ParamRestore.Seeded seed,
      boolean refoldAttempted) {
    if (!monitorPresent) {
      return new Decision(
          Source.GENESIS_FALLBACK,
          false,
          "no RATIFY monitor on this boot: an enacted change is not followed",
          candidateFailures);
    }
    if (snapshotBoot) {
      if (!seed.arrayCarriedLeiosKeys()) {
        return new Decision(
            Source.SNAPSHOT_GENESIS_BASE,
            false,
            "snapshot boot: the snapshot's parameter array carries no Leios keys, so the"
                + " schedules start from the dijkstra genesis and an enactment at or before the"
                + " snapshot is not in them",
            candidateFailures);
      }
      Source source = seed.historyRestored() ? Source.CHECKPOINT_SIDECAR : Source.SNAPSHOT_ARRAY;
      return candidateFailures > 0
          ? new Decision(source, false, failureReason(candidateFailures, "fold"), candidateFailures)
          : new Decision(source, true, "", 0L);
    }
    if (!refoldAttempted) {
      return new Decision(
          Source.GENESIS_FALLBACK,
          false,
          "the from-genesis re-fold did not run on this boot (no shelley genesis or no ledger"
              + " state tracker), so the schedules hold genesis values only",
          candidateFailures);
    }
    if (!refoldComplete) {
      return new Decision(
          Source.GENESIS_FALLBACK,
          false,
          "the local chain was not re-folded from block 0 (the store does not hold the genesis"
              + " block, or the RATIFY monitor was not armed before the replay)",
          candidateFailures);
    }
    if (refoldedBlocks == 0) {
      return new Decision(Source.COLD_START, true, "", candidateFailures);
    }
    if (candidateFailures > 0) {
      return new Decision(
          Source.REFOLD, false, failureReason(candidateFailures, "re-fold"), candidateFailures);
    }
    return new Decision(Source.REFOLD, true, "", 0L);
  }

  private static String failureReason(long failures, String what) {
    return "the RATIFY candidate threw at "
        + failures
        + " boundary(ies) during the "
        + what
        + ": their enactments may be missing from the schedule";
  }

  /** The metric lines for the gauge and (when there is a monitor) the candidate-failure count. */
  static String prometheus(
      LeiosParamsSchedule leios,
      RefScriptCapSchedule caps,
      Decision decision,
      RatifyMonitor monitor) {
    StringBuilder out = new StringBuilder();
    if (leios != null || caps != null) {
      out.append("# HELP bean_param_schedule_authoritative 1 when the governed-parameter schedule")
          .append(" was rebuilt from the chain (re-fold, no candidate failure), 0 when")
          .append(" it holds genesis values only or lacks an enactment.\n")
          .append("# TYPE bean_param_schedule_authoritative gauge\n");
      // The decision is the boot-time record. A candidate failure after it (the boot replay of a
      // snapshot boot runs later; so does every live boundary) leaves the schedule without that
      // enactment, so the gauge turns 0 the moment the live count departs from the decision's.
      // A key 45 above the wire ceiling (Q4, 2026-10-26) is kept out of the schedule on purpose:
      // the schedule then runs on the last valid EB limits, which is not what the network enacted.
      // That is a reason of its own and not a RATIFY candidate failure.
      boolean rejected = leios != null && leios.rejectedEnactmentInForce();
      boolean still =
          decision.authoritative()
              && (monitor == null
                  || monitor.enactCandidateFailures() == decision.candidateFailures());
      String value = still ? "1" : "0";
      String leiosValue = still && !rejected ? "1" : "0"; // only the Leios schedule can reject
      if (leios != null) {
        out.append(gauge("leios", decision, leiosValue));
        out.append(
                "# HELP bean_leios_param_rejected_enactment_in_force 1 while the network's"
                    + " maxEndorserBlockReferencesSize (key 45) is above the LeiosFetch wire"
                    + " ceiling and the schedule keeps the last valid EB limits.\n"
                    + "# TYPE bean_leios_param_rejected_enactment_in_force gauge\n"
                    + "bean_leios_param_rejected_enactment_in_force ")
            .append(rejected ? "1" : "0")
            .append('\n')
            .append(
                "# HELP bean_leios_param_rejected_enactments_total Enactments (epochs) the wire"
                    + " ceiling kept out of the Leios schedule, counted once per epoch.\n"
                    + "# TYPE bean_leios_param_rejected_enactments_total counter\n"
                    + "bean_leios_param_rejected_enactments_total ")
            .append(leios.rejectedEnactmentsTotal())
            .append('\n')
            .append(
                "# HELP bean_leios_header_over_kept_limit_total Header judgements (one per peer"
                    + " that sent the header, not per distinct header) accepted although they"
                    + " announce an endorser block above the kept EB limit, within the enacted"
                    + " maxEndorserBlockReferencesSize (upstream's LeiosEbTooBig reads the enacted"
                    + " value).\n"
                    + "# TYPE bean_leios_header_over_kept_limit_total counter\n"
                    + "bean_leios_header_over_kept_limit_total ")
            .append(com.zw3rk.bean.consensus.leios.LeiosKeptLimitWatch.count())
            .append('\n');
      }
      // A snapshot boot's mempool takes its caps from the served array, not from this schedule.
      if (caps != null && !decision.source().fromSnapshot()) {
        out.append(gauge("ref_script_caps", decision, value));
      }
    }
    if (monitor != null) {
      out.append("# HELP bean_ratify_enact_candidate_failed_total Epoch boundary crossings whose")
          .append(" RATIFY enacted-set candidate threw, so the governed schedules were not")
          .append(" updated.\n")
          .append("# TYPE bean_ratify_enact_candidate_failed_total counter\n")
          .append("bean_ratify_enact_candidate_failed_total ")
          .append(monitor.enactCandidateFailures())
          .append('\n');
    }
    return out.toString();
  }

  private static String gauge(String schedule, Decision d, String value) {
    return String.format(
        Locale.ROOT,
        "bean_param_schedule_authoritative{schedule=\"%s\",source=\"%s\"} %s%n",
        schedule,
        d.source().label(),
        value);
  }

  /**
   * C4: export {@code bean_ratify_enact_candidate_failed_total} for a node with no governed
   * schedule (a non-Leios node never reaches {@link #report}). No-op without a monitor.
   */
  static synchronized void exportCandidateFailures(RatifyMonitor monitor) {
    if (monitor == null) {
      return;
    }
    if (registration != null) {
      registration.close();
    }
    registration =
        MetricsSections.shared().register("param-schedule", () -> prometheus(null, null, null, monitor));
  }

  /** The previous registration, so a second boot in one JVM (a test) does not double the lines. */
  private static MetricsSections.Registration registration;

  /**
   * Log the PARAM-RESTORE line for each schedule, export the gauge and, when the refusal property
   * is on, refuse a producer on a genesis-fallback Leios schedule.
   *
   * @param leios the Leios schedule, or {@code null} when nothing is governed
   * @param caps the reference-script cap schedule, or {@code null}
   * @param producerMode the node forges blocks
   * @param tipEpoch the epoch of the local chain tip, or {@code -1} when unknown
   * @param refoldedBlocks the blocks the re-fold walked (for the log line)
   * @param monitor the RATIFY monitor, or {@code null}
   * @param refuse the refusal property (see {@link #REFUSE_PROPERTY})
   * @throws Refused when {@code refuse}, {@code producerMode} and a Leios schedule is a fallback
   */
  static synchronized Decision report(
      LeiosParamsSchedule leios,
      RefScriptCapSchedule caps,
      Decision decision,
      boolean producerMode,
      long tipEpoch,
      long refoldedBlocks,
      RatifyMonitor monitor,
      boolean refuse) {
    if (leios == null && caps == null) {
      return decision;
    }
    if (registration != null) {
      registration.close();
    }
    registration =
        MetricsSections.shared()
            .register(
                "param-schedule", () -> prometheus(leios, caps, decision, monitor));
    String tip = tipEpoch < 0 ? "unknown" : Long.toString(tipEpoch);
    if (leios != null) {
      line(
          "leios", leios.describe(), decision, tip, refoldedBlocks, true, refuse);
    }
    if (caps != null && !decision.source().fromSnapshot()) {
      // A snapshot boot's mempool takes its caps from the served array, not from this schedule.
      line(
          "ref-script-caps",
          caps.describe(),
          decision,
          tip,
          refoldedBlocks,
          false,
          refuse);
    }
    if (leios != null && !decision.authoritative() && producerMode && refuse) {
      throw new Refused(
          "PARAM-RESTORE: refusing to start a producer on a genesis-fallback Leios parameter"
              + " schedule ("
              + decision.reason()
              + "). It would forge and judge endorser blocks with limits the network may no longer"
              + " use. Fix the cause, or unset -D"
              + REFUSE_PROPERTY
              + " to run on genesis values.");
    }
    return decision;
  }

  private static void line(
      String name,
      String table,
      Decision d,
      String tipEpoch,
      long refoldedBlocks,
      boolean errorWhenFallback,
      boolean refuse) {
    String head =
        String.format(
            Locale.ROOT,
            "PARAM-RESTORE %s: source=%s authoritative=%s tipEpoch=%s refoldedBlocks=%d"
                + " candidateFailures=%d epochs=%s",
            name,
            d.source().label(),
            d.authoritative(),
            tipEpoch,
            refoldedBlocks,
            d.candidateFailures(),
            table);
    if (d.authoritative()) {
      LOG.log(System.Logger.Level.INFO, head);
    } else {
      LOG.log(
          errorWhenFallback ? System.Logger.Level.ERROR : System.Logger.Level.WARNING,
          head
              + " reason="
              + d.reason()
              + (d.candidateFailures() > 0
                  ? " - the table above may lack the enactment(s) of the failed boundary(ies);"
                  : " - the table above is the genesis values plus whatever is enacted from now"
                      + " on;")
              + " the network may use others (refusal is "
              + (refuse ? "ON" : "OFF, -D" + REFUSE_PROPERTY)
              + ")");
    }
  }
}
