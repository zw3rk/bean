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

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The counters of the settled catch-up stage (lode/plan/2026-10-07-fast-sync-node-default.md,
 * section 7 and review finding R6): {@code bean_sync_fast_catchup_blocks_total} and {@code
 * bean_sync_fast_catchup_fallback_total{reason}}. Process-wide, because the stage runs once per
 * boot. Rendered on {@code /metrics} through {@code MetricsSections}.
 */
public final class SettledCatchUpMetrics {

  private SettledCatchUpMetrics() {}

  /**
   * Every reason the stage can end early or not run. A bounded set keeps the label cardinality
   * fixed.
   */
  public static final class Reason {
    private Reason() {}

    public static final String TOO_FEW_PEERS = "too_few_peers";
    public static final String NO_SNAPSHOT_HEIGHT = "no_snapshot_height";
    public static final String NO_TIP_QUORUM = "no_tip_quorum";
    public static final String SHORT_PASS = "short_pass";
    public static final String PEER_ERROR = "peer_error";
    public static final String BODY_REFUSED = "body_refused";
    public static final String HEADER_REFUSED = "header_refused";
    public static final String LEDGER_REFUSED = "ledger_refused";
    public static final String APPLY_FAILED = "apply_failed";
    public static final String CHAIN_LINK = "chain_link";
    public static final String BOUNDARY_UNCONFIRMED = "boundary_unconfirmed";
    public static final String CHECKPOINT_REFUSED = "checkpoint_refused";
    public static final String SINK_NOT_AT_STORE = "sink_not_at_store";
    public static final String SHUTDOWN = "shutdown";
    public static final String BUDGET = "budget";
    public static final String UNWIRED = "unwired";
    public static final String ERROR = "error";
  }

  private static final AtomicLong BLOCKS = new AtomicLong();
  private static final Map<String, AtomicLong> FALLBACKS = new ConcurrentHashMap<>();

  /** Count blocks the stage stored and folded. */
  public static void blocks(long n) {
    BLOCKS.addAndGet(n);
  }

  /** Count one early end or one refusal to run, under {@code reason}. */
  public static void fallback(String reason) {
    FALLBACKS.computeIfAbsent(reason, r -> new AtomicLong()).incrementAndGet();
  }

  /** The count under {@code reason} (for tests). */
  public static long fallbackCount(String reason) {
    AtomicLong c = FALLBACKS.get(reason);
    return c == null ? 0 : c.get();
  }

  /** The block count (for tests). */
  public static long blockCount() {
    return BLOCKS.get();
  }

  /** Prometheus text of both counters. */
  public static String render() {
    StringBuilder out = new StringBuilder();
    out.append("# TYPE bean_sync_fast_catchup_blocks_total counter\n");
    out.append("bean_sync_fast_catchup_blocks_total ").append(BLOCKS.get()).append('\n');
    out.append("# TYPE bean_sync_fast_catchup_fallback_total counter\n");
    for (Map.Entry<String, AtomicLong> e : new TreeMap<>(FALLBACKS).entrySet()) {
      out.append("bean_sync_fast_catchup_fallback_total{reason=\"")
          .append(e.getKey())
          .append("\"} ")
          .append(e.getValue().get())
          .append('\n');
    }
    return out.toString();
  }
}
