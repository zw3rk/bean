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

/** The Prometheus text of {@link RatifyEnactShadow}: its counters, read without its worker. */
final class RatifyShadowMetrics {

  private RatifyShadowMetrics() {}

  static String render(RatifyEnactShadow s) {
    StringBuilder out = new StringBuilder(4096);
    gauge(out, "bean_ratify_enact_shadow_enabled", "1 when the RATIFY-enact shadow is armed.", 1);
    gauge(
        out,
        "bean_ratify_enact_shadow_disabled",
        "1 when the shadow disabled itself after a throwable (logged at ERROR); it then counts"
            + " nothing more until a restart.",
        s.disabled ? 1 : 0);
    gauge(
        out,
        "bean_ratify_enact_shadow_ratify_enact",
        "1 when -Dcardano.bean.ratify.enact=true (the shadow then equals the served pparams).",
        s.enactFlag ? 1 : 0);
    counter(
        out,
        "bean_ratify_enact_shadow_boundaries_total",
        "Tallied boundaries the shadow recorded.",
        s.boundaries.get());
    counter(
        out,
        "bean_ratify_enact_shadow_skipped_boundaries_total",
        "Boundaries the monitor did not tally (missing pulser or a tally throw); each resets"
            + " clean_epochs.",
        s.skippedBoundaries.get());
    counter(
        out,
        "bean_ratify_enact_shadow_rolled_back_epochs_total",
        "Open epochs a rollback undid before they closed.",
        s.rolledBackEpochs.get());
    counter(
        out,
        "bean_ratify_enact_shadow_decode_failures_total",
        "Boundaries whose array SnapshotLoader.protocolParamsFromArray refused (the flag's sink"
            + " would fail).",
        s.decodeFailures.get());
    out.append("# HELP bean_ratify_enact_shadow_epochs_total Closed epochs by verdict.\n")
        .append("# TYPE bean_ratify_enact_shadow_epochs_total counter\n");
    for (RatifyEnactShadow.Verdict v : RatifyEnactShadow.Verdict.values()) {
      out.append("bean_ratify_enact_shadow_epochs_total{verdict=\"")
          .append(v.label())
          .append("\"} ")
          .append(s.epochsByVerdict[v.ordinal()].get())
          .append('\n');
    }
    out.append("# HELP bean_ratify_enact_shadow_component_epochs_total Closed epochs by component")
        .append(" verdict.\n# TYPE bean_ratify_enact_shadow_component_epochs_total counter\n");
    for (int c = 0; c < RatifyEnactShadow.COMPONENTS.length; c++) {
      for (RatifyEnactShadow.Verdict v : RatifyEnactShadow.Verdict.values()) {
        out.append("bean_ratify_enact_shadow_component_epochs_total{component=\"")
            .append(RatifyEnactShadow.COMPONENTS[c])
            .append("\",verdict=\"")
            .append(v.label())
            .append("\"} ")
            .append(
                s.componentVerdicts[c * RatifyEnactShadow.Verdict.values().length + v.ordinal()]
                    .get())
            .append('\n');
      }
    }
    String[][] ev = {
      {"script_integrity", "match"},
      {"script_integrity", "mismatch"},
      {"script_integrity", "unresolved"},
      {"deposits", "agree"},
      {"deposits", "disagree"},
      {"bounds", "ok"},
      {"bounds", "violation"},
      {"bounds", "control"},
      {"bounds", "unresolved"}
    };
    out.append(
            "# HELP bean_ratify_enact_shadow_evidence_total Transaction-level evidence of closed")
        .append(" epochs (mismatch, disagree and violation are disagreements; control is a probe")
        .append(" artefact the served pparams share; unresolved has no control to tell).\n")
        .append("# TYPE bean_ratify_enact_shadow_evidence_total counter\n");
    for (int i = 0; i < ev.length; i++) {
      out.append("bean_ratify_enact_shadow_evidence_total{check=\"")
          .append(ev[i][0])
          .append("\",result=\"")
          .append(ev[i][1])
          .append("\"} ")
          .append(s.evidence[i].get())
          .append('\n');
    }
    gauge(
        out,
        "bean_ratify_enact_shadow_clean_epochs",
        "Strictly consecutive closed epochs that AGREE on exact chain evidence covering every"
            + " changed exactly-observable key, with no drop. Any other verdict, a skipped"
            + " boundary or a gap in the epochs resets it.",
        s.cleanEpochs.get());
    gauge(
        out,
        "bean_ratify_enact_shadow_last_disagree_epoch",
        "Epoch of the newest disagreement, -1 if none this process.",
        s.lastDisagreeEpoch.get());
    gauge(
        out,
        "bean_ratify_enact_shadow_last_closed_epoch",
        "Newest closed epoch, -1 if none.",
        s.lastClosedEpoch.get());
    gauge(
        out,
        "bean_ratify_enact_shadow_flip_changes_keys",
        "Positions whose value differs between the newest boundary's array and the served array"
            + " (what the flip would change); -1 when there is no served array.",
        s.flipChangesKeys.get());
    counter(
        out,
        "bean_ratify_enact_shadow_flip_change_epochs_total",
        "Boundaries at which the flip would have changed the served array.",
        s.flipChangeEpochs.get());
    counter(
        out,
        "bean_ratify_enact_shadow_flip_offline_only_epochs_total",
        "Of those, boundaries changing a position only the offline check can confirm.",
        s.flipOfflineOnlyEpochs.get());
    counter(
        out,
        "bean_ratify_enact_shadow_uncovered_epochs_total",
        "Closed epochs in which a changed exactly-observable key had no confirming evidence.",
        s.uncoveredEpochs.get());
    counter(
        out,
        "bean_ratify_enact_shadow_encoding_only_epochs_total",
        "Boundaries whose array differs from the served one in encoding only somewhere.",
        s.encodingOnlyEpochs.get());
    counter(
        out,
        "bean_ratify_enact_shadow_blocks_judged_total",
        "Blocks judged.",
        s.blocksJudged.get());
    out.append(
            "# HELP bean_ratify_enact_shadow_blocks_skipped_total Blocks not judged, by reason.\n")
        .append("# TYPE bean_ratify_enact_shadow_blocks_skipped_total counter\n")
        .append("bean_ratify_enact_shadow_blocks_skipped_total{reason=\"no_record\"} ")
        .append(s.blocksNoRecord.get())
        .append("\nbean_ratify_enact_shadow_blocks_skipped_total{reason=\"not_conway\"} ")
        .append(s.blocksNotConway.get())
        .append("\nbean_ratify_enact_shadow_blocks_skipped_total{reason=\"undecodable\"} ")
        .append(s.blocksUndecodable.get())
        .append('\n');
    counter(
        out,
        "bean_ratify_enact_shadow_dropped_total",
        "Blocks dropped because the queue was full; their epoch is unresolved.",
        s.dropped.get());
    counter(out, "bean_ratify_enact_shadow_errors_total", "Worker exceptions.", s.errors.get());
    gauge(
        out,
        "bean_ratify_enact_shadow_queue_depth",
        "Block events waiting for the worker.",
        s.blockDepth.get());
    counter(
        out,
        "bean_ratify_enact_shadow_tap_nanos_total",
        "Nanoseconds the FOLLOW thread spent in the block tap (copy and enqueue).",
        s.tapNanos.get());
    counter(
        out,
        "bean_ratify_enact_shadow_boundary_tap_nanos_total",
        "Nanoseconds the FOLLOW thread spent in the boundary tap (enqueue only; the monitor's copy"
            + " is not included).",
        s.boundaryTapNanos.get());
    counter(
        out,
        "bean_ratify_enact_shadow_worker_boundary_nanos_total",
        "Nanoseconds the worker spent on boundaries (hash, decode, diff, close of the previous"
            + " epoch, CSV).",
        s.workerBoundaryNanos.get());
    counter(
        out,
        "bean_ratify_enact_shadow_worker_block_nanos_total",
        "Nanoseconds the worker spent decoding and judging blocks.",
        s.workerBlockNanos.get());
    return out.toString();
  }

  static void counter(StringBuilder out, String name, String help, long v) {
    out.append("# HELP ").append(name).append(' ').append(help).append('\n');
    out.append("# TYPE ").append(name).append(" counter\n");
    out.append(name).append(' ').append(v).append('\n');
  }

  static void gauge(StringBuilder out, String name, String help, long v) {
    out.append("# HELP ").append(name).append(' ').append(help).append('\n');
    out.append("# TYPE ").append(name).append(" gauge\n");
    out.append(name).append(' ').append(v).append('\n');
  }
}
