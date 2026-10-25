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
 * refused because the store does not hold block 0 (STO25-1), or on a snapshot boot (the schedule
 * is seeded from the dijkstra genesis, not from the snapshot's array, until phase 2).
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
    /** A snapshot boot: seeded from the dijkstra genesis, not the snapshot's array. */
    SNAPSHOT_GENESIS_BASE("snapshot-genesis-base"),
    /** No usable re-fold: only the genesis values. */
    GENESIS_FALLBACK("genesis-fallback");

    private final String label;

    Source(String label) {
      this.label = label;
    }

    String label() {
      return label;
    }
  }

  /**
   * @param source where the content came from
   * @param authoritative whether it is what the network enacted (see the class doc)
   * @param reason why not, or an empty string
   */
  record Decision(Source source, boolean authoritative, String reason) {}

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
    if (!monitorPresent) {
      return new Decision(
          Source.GENESIS_FALLBACK,
          false,
          "no RATIFY monitor on this boot: an enacted change is not followed");
    }
    if (snapshotBoot) {
      return new Decision(
          Source.SNAPSHOT_GENESIS_BASE,
          false,
          "snapshot boot: the schedules start from the dijkstra genesis, not from the snapshot's"
              + " parameter array, so an enactment at or before the snapshot is not in them");
    }
    if (!refoldComplete) {
      return new Decision(
          Source.GENESIS_FALLBACK,
          false,
          "the local chain was not re-folded from block 0 (the store does not hold the genesis"
              + " block, or the RATIFY monitor was not armed before the replay)");
    }
    if (refoldedBlocks == 0) {
      return new Decision(Source.COLD_START, true, "");
    }
    if (candidateFailures > 0) {
      return new Decision(
          Source.REFOLD,
          false,
          "the RATIFY candidate threw at "
              + candidateFailures
              + " boundary(ies) during the re-fold: their enactments are missing from the"
              + " schedule");
    }
    return new Decision(Source.REFOLD, true, "");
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
      String value = decision.authoritative() ? "1" : "0";
      if (leios != null) {
        out.append(gauge("leios", decision, value));
      }
      // A snapshot boot's mempool takes its caps from the served array, not from this schedule.
      if (caps != null && decision.source() != Source.SNAPSHOT_GENESIS_BASE) {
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
    long failures = monitor == null ? 0L : monitor.enactCandidateFailures();
    if (leios != null) {
      line(
          "leios", leios.describe(), decision, tip, refoldedBlocks, failures, true, refuse);
    }
    if (caps != null && decision.source() != Source.SNAPSHOT_GENESIS_BASE) {
      // A snapshot boot's mempool takes its caps from the served array, not from this schedule.
      line(
          "ref-script-caps",
          caps.describe(),
          decision,
          tip,
          refoldedBlocks,
          failures,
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
      long candidateFailures,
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
            candidateFailures,
            table);
    if (d.authoritative()) {
      LOG.log(System.Logger.Level.INFO, head);
    } else {
      LOG.log(
          errorWhenFallback ? System.Logger.Level.ERROR : System.Logger.Level.WARNING,
          head
              + " reason="
              + d.reason()
              + (d.source() == Source.REFOLD
                  ? " - the table above lacks the enactment(s) of the failed boundary(ies);"
                  : " - the table above is the genesis values plus whatever is enacted from now"
                      + " on;")
              + " the network may use others (refusal is "
              + (refuse ? "ON" : "OFF, -D" + REFUSE_PROPERTY)
              + ")");
    }
  }
}
