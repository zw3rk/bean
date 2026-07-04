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
package com.zw3rk.bean.node.forge.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.node.forge.ProducerService;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression: the WP2/WP3b telemetry work adds NEW sibling CSVs and splits {@link
 * ForgeLoop.StageTiming} — but the historical {@code forge-metrics-<net>.csv} must NOT change. A
 * widened row (or a reordered/renamed column) breaks the R {@code read.csv} of every existing forge
 * PDF. This pins the exact 14-column header and the exact row shape so a future split can never
 * leak into the stable file.
 *
 * <p>Hard constraint from the forge-telemetry deployment handoff (2026-07-04): "NEVER widen the
 * existing forge-metrics-&lt;net&gt;.csv (old headers; a wider row breaks R read.csv)."
 */
final class Regression_forge_metrics_header_stable {

  @Test
  void forgeMetricsHeaderIsExactlyTheHistoricalFourteenColumns() {
    // The exact bytes the R pipeline has always parsed — frozen here as the regression oracle.
    assertEquals(
        "ts_iso,slot,block_no,pool,total_ms,wake_ms,work_ms,sigma_ms,vrf_ms,kes_ms,enc_ms,"
            + "append_ms,residual_ms,hash\n",
        ProducerService.FORGE_CSV_HEADER,
        "forge-metrics header must be byte-for-byte unchanged (a wider row breaks R read.csv)");
    List<String> cols = List.of(ProducerService.FORGE_CSV_HEADER.trim().split(",", -1));
    assertEquals(
        List.of(
            "ts_iso",
            "slot",
            "block_no",
            "pool",
            "total_ms",
            "wake_ms",
            "work_ms",
            "sigma_ms",
            "vrf_ms",
            "kes_ms",
            "enc_ms",
            "append_ms",
            "residual_ms",
            "hash"),
        cols,
        "the 14 forge-metrics columns, in order, are unchanged");
  }

  @Test
  void forgeMetricsRowStillHasFourteenColumnsAndTheOldKesAggregate() {
    // A forged block whose kes bucket is now internally SPLIT must still serialise into the SAME
    // 14-column row, and kes_ms must still be the broad aggregate (kesNanos()), not a sub-stage.
    ForgeLoop.Forged b =
        new ForgeLoop.Forged(
            42L, 100L, new byte[] {0x0a, 0x0b}, new byte[0], new byte[0], new byte[0], new byte[0]);
    // Split kes: 0.1 + 0.05 + 0.2 + 0.3 + 0.4 + 0.6 + 12.0 = 13.65 ms aggregate.
    ForgeLoop.StageTiming split =
        new ForgeLoop.StageTiming(
            800_000L,
            100_000L,
            50_000L,
            200_000L,
            300_000L,
            400_000L,
            600_000L,
            12_000_000L,
            50_000L,
            4_100_000L);
    String row =
        ProducerService.forgeCsvRow(
            "2026-07-04T09:00:00Z", "abcd", b, 20L, 5L, 15_000_000L, 1_000_000L, split, 0L);
    String[] c = row.trim().split(",", -1);
    assertEquals(14, c.length, "the forge-metrics row is still exactly 14 columns: " + row);
    assertEquals("0.800", c[8], "vrf_ms unchanged");
    assertEquals(
        "13.650", c[9], "kes_ms is still the broad pre-sign aggregate, not a single sub-stage");
    assertEquals("0.050", c[10], "enc_ms unchanged");
    assertEquals("4.100", c[11], "append_ms unchanged");
  }
}
