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
package com.zw3rk.bean.index.backfill;

import java.util.Objects;

/**
 * A queryable snapshot of a {@link BackfillJob}'s progress — the promoted, structured form of the
 * {@code [backfill]} log line the offline fold already prints. Rendered to a {@code
 * sentry.backfill_progress} JSONEachRow line by {@link #toJson()} (a {@code
 * ReplacingMergeTree(updated_at)} keyed on {@code (job, network)} so each publish upserts the
 * latest status). Derived fields (pct / rate / eta) are computed once by {@link #compute} so
 * callers and the status table agree.
 *
 * @param job the backfill name (the {@code ReplacingMergeTree} key together with {@code network})
 * @param network the network tag (preview/preprod/mainnet/…)
 * @param state the lifecycle state
 * @param blocksDone how far the scan has advanced (block-number position from the start of the
 *     range)
 * @param totalBlocks the size of the range being folded
 * @param tipBlock the settled tip block number the fold targets
 * @param pct {@code blocksDone / totalBlocks} as a percentage (0 when total is 0)
 * @param rateBlocksPerSec average fold throughput
 * @param etaSeconds estimated seconds to reach {@code totalBlocks} at the current rate (0 when
 *     unknown)
 * @param detail a free-text note (e.g. an abort reason)
 * @param startedAtEpochSec wall-clock start (unix seconds)
 * @param updatedAtEpochSec wall-clock of this update (unix seconds; the ReplacingMergeTree version)
 */
public record BackfillProgress(
    String job,
    String network,
    BackfillState state,
    long blocksDone,
    long totalBlocks,
    long tipBlock,
    double pct,
    double rateBlocksPerSec,
    long etaSeconds,
    String detail,
    long startedAtEpochSec,
    long updatedAtEpochSec) {

  public BackfillProgress {
    Objects.requireNonNull(job, "job");
    Objects.requireNonNull(network, "network");
    Objects.requireNonNull(state, "state");
    Objects.requireNonNull(detail, "detail");
  }

  /**
   * Build a progress snapshot, deriving pct / rate / eta from the raw counters and elapsed time.
   * Safe at {@code totalBlocks == 0} and {@code elapsedSeconds == 0} (no divide-by-zero).
   */
  public static BackfillProgress compute(
      String job,
      String network,
      BackfillState state,
      long blocksDone,
      long totalBlocks,
      long tipBlock,
      double elapsedSeconds,
      String detail,
      long startedAtEpochSec,
      long updatedAtEpochSec) {
    double pct = totalBlocks > 0 ? 100.0 * blocksDone / totalBlocks : 0.0;
    double rate = elapsedSeconds > 0 ? blocksDone / elapsedSeconds : 0.0;
    long eta = rate > 0 ? (long) Math.max(0, (totalBlocks - blocksDone) / rate) : 0L;
    return new BackfillProgress(
        job,
        network,
        state,
        blocksDone,
        totalBlocks,
        tipBlock,
        pct,
        rate,
        eta,
        detail,
        startedAtEpochSec,
        updatedAtEpochSec);
  }

  /**
   * Render a {@code sentry.backfill_progress} JSONEachRow object; keys match the schema columns.
   */
  public String toJson() {
    StringBuilder b = new StringBuilder(256).append('{');
    b.append("\"job\":").append(quote(job)).append(',');
    b.append("\"network\":").append(quote(network)).append(',');
    b.append("\"state\":").append(quote(state.name())).append(',');
    b.append("\"blocks_done\":").append(blocksDone).append(',');
    b.append("\"tip_block\":").append(tipBlock).append(',');
    b.append("\"total_blocks\":").append(totalBlocks).append(',');
    b.append("\"pct\":").append(pct).append(',');
    b.append("\"rate_blocks_s\":").append(rateBlocksPerSec).append(',');
    b.append("\"eta_seconds\":").append(etaSeconds).append(',');
    b.append("\"detail\":").append(quote(detail)).append(',');
    b.append("\"started_at\":").append(startedAtEpochSec).append(',');
    b.append("\"updated_at\":").append(updatedAtEpochSec);
    return b.append('}').toString();
  }

  private static String quote(String s) {
    StringBuilder b = new StringBuilder(s.length() + 2).append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> b.append("\\\"");
        case '\\' -> b.append("\\\\");
        case '\n' -> b.append("\\n");
        case '\r' -> b.append("\\r");
        case '\t' -> b.append("\\t");
        default -> {
          if (c < 0x20) {
            b.append(String.format("\\u%04x", (int) c));
          } else {
            b.append(c);
          }
        }
      }
    }
    return b.append('"').toString();
  }
}
