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
package com.zw3rk.bean.node.localclient;

import com.zw3rk.bean.node.perf.MetricsSections;
import java.util.function.Supplier;

/**
 * CKD heap instrumentation: per-structure size gauges for the settled tracker and checkpointer on
 * {@code /metrics}, so the remaining checkpoint-mode heap gap can be attributed by structure and
 * owner from a live node instead of post-mortem histograms.
 *
 * <p>Default off ({@code -Dcardano.bean.ledger.checkpoint.heapGauges=true} enables it). Every value
 * is an O(1) size read (map/set sizes, a volatile slot) taken at scrape time; the O(index size)
 * shared-entry fraction stays in the 10-minute {@code ckd-share-stats} log line. Registered next to
 * {@link #register} call site in {@code LedgerStage}, where the live and settled pairs are both in
 * scope; a run without the checkpointer reports zeros and {@code armed 0}.
 */
public final class CheckpointHeapGauges {

  /** Enables the {@code bean_checkpoint_*} gauges on {@code /metrics}; default off. */
  public static final String HEAP_GAUGES_PROPERTY = "cardano.bean.ledger.checkpoint.heapGauges";

  private static volatile MetricsSections.Registration registration;

  private CheckpointHeapGauges() {}

  /** Whether the gauges are enabled. */
  public static boolean enabled() {
    return Boolean.getBoolean(HEAP_GAUGES_PROPERTY);
  }

  /**
   * One scrape-time snapshot of the live and settled pairs plus the checkpointer cursor. All
   * values are counts, except {@code resumableSlot} (a slot, or -1 when nothing is resumable) and
   * {@code checkpointerArmed} (1 when the checkpointer is armed).
   */
  public record Snapshot(
      long liveIndexedOutputs,
      long settledIndexedOutputs,
      long liveCredentials,
      long settledCredentials,
      long liveTabledProposals,
      long settledTabledProposals,
      long liveDrepDelegs,
      long settledDrepDelegs,
      long liveRegisteredDreps,
      long settledRegisteredDreps,
      long resumableSlot,
      long checkpointerArmed) {
    /** The all-zero snapshot a run without the checkpointer (or a failed read) reports. */
    public static Snapshot empty() {
      return new Snapshot(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, 0);
    }
  }

  /**
   * Register (or replace) the section. The supplier runs at each scrape and must not block: keep
   * it to the O(1) size reads {@link Snapshot} documents.
   */
  public static synchronized void register(Supplier<Snapshot> read) {
    if (registration != null) {
      registration.close();
    }
    registration =
        MetricsSections.shared().register("ckd-heap", () -> render(safeRead(read)));
  }

  private static Snapshot safeRead(Supplier<Snapshot> read) {
    try {
      Snapshot s = read.get();
      return s == null ? Snapshot.empty() : s;
    } catch (RuntimeException e) {
      return Snapshot.empty();
    }
  }

  /** The Prometheus text; package-visible for tests. */
  static String render(Snapshot s) {
    StringBuilder out = new StringBuilder();
    gauge(
        out,
        "bean_checkpoint_heap_gauges_enabled",
        "1 when the checkpoint heap gauges are enabled.",
        1);
    gauge(
        out,
        "bean_checkpoint_live_indexed_outputs",
        "Stake-bearing outputs in the live incremental stake index.",
        s.liveIndexedOutputs());
    gauge(
        out,
        "bean_checkpoint_settled_indexed_outputs",
        "Stake-bearing outputs in the settled incremental stake index.",
        s.settledIndexedOutputs());
    gauge(
        out,
        "bean_checkpoint_live_credentials",
        "Distinct staking credentials in the live incremental stake.",
        s.liveCredentials());
    gauge(
        out,
        "bean_checkpoint_settled_credentials",
        "Distinct staking credentials in the settled incremental stake.",
        s.settledCredentials());
    gauge(
        out,
        "bean_checkpoint_live_tabled_proposals",
        "Tabled governance proposals on the live tracker.",
        s.liveTabledProposals());
    gauge(
        out,
        "bean_checkpoint_settled_tabled_proposals",
        "Tabled governance proposals on the settled tracker.",
        s.settledTabledProposals());
    gauge(
        out,
        "bean_checkpoint_live_drep_delegs",
        "DRep entries in the live vote-delegation state.",
        s.liveDrepDelegs());
    gauge(
        out,
        "bean_checkpoint_settled_drep_delegs",
        "DRep entries in the settled vote-delegation state.",
        s.settledDrepDelegs());
    gauge(
        out,
        "bean_checkpoint_live_registered_dreps",
        "Registered DReps on the live tracker.",
        s.liveRegisteredDreps());
    gauge(
        out,
        "bean_checkpoint_settled_registered_dreps",
        "Registered DReps on the settled tracker.",
        s.settledRegisteredDreps());
    gauge(
        out,
        "bean_checkpoint_resumable_slot",
        "Slot of the TRUST-resumable checkpoint, or -1 when none is published.",
        s.resumableSlot());
    gauge(
        out,
        "bean_checkpoint_checkpointer_armed",
        "1 when the settled ledger checkpointer is armed.",
        s.checkpointerArmed());
    return out.toString();
  }

  private static void gauge(StringBuilder out, String name, String help, long v) {
    out.append("# HELP ")
        .append(name)
        .append(' ')
        .append(help)
        .append("\n# TYPE ")
        .append(name)
        .append(" gauge\n")
        .append(name)
        .append(' ')
        .append(v)
        .append('\n');
  }
}
