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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.node.forge.ProducerService;
import org.junit.jupiter.api.Test;

/**
 * Regression #148: the {@code total_ms} and {@code wake_ms} columns of {@code
 * forge-metrics-<net>.csv} lost sub-ms precision. Every other timing column ({@code work_ms},
 * {@code sigma_ms}, {@code vrf_ms}, {@code kes_ms}, {@code enc_ms}, {@code append_ms}, {@code
 * residual_ms}) is a 3-decimal fractional-ms value derived from nanos, but total/wake were written
 * with {@code %d} over whole-ms {@code long}s — so the forge PDF only ever showed 1ms/2ms/3ms
 * buckets, truncating what is really sub-ms announce/total timing.
 *
 * <p>The fix threads nanos through {@link ProducerService#forgeCsvRow} and formats total/wake with
 * the SAME {@code %.3f} (nanos/1e6) as the stage columns. This pins that total/wake now carry the
 * sub-ms fraction so the truncation can never silently return.
 */
final class Regression_148_forge_metrics_subms_total_wake {

  private static ForgeLoop.Forged forged() {
    return new ForgeLoop.Forged(
        4398374L,
        115230955L,
        new byte[] {0x4b, (byte) 0xb3, 0x1f},
        new byte[0],
        new byte[0],
        new byte[0],
        new byte[0]);
  }

  @Test
  void totalAndWakeColumnsCarryFractionalSubMsFromNanos() {
    // total 74.512 ms, wake 28.003 ms — expressed as nanos so the sub-ms fraction exists to print.
    // Pre-fix these were %d over whole ms (would render "74512000"/"28003000" here, or "74"/"28"
    // once the caller had already truncated via Duration.toMillis()); post-fix they are %.3f.
    ForgeLoop.StageTiming st =
        new ForgeLoop.StageTiming(800_000L, 15_700_000L, 50_000L, 4_100_000L);
    String row =
        ProducerService.forgeCsvRow(
            "2026-07-05T00:00:00Z",
            "deadbeefcafef00d",
            forged(),
            74_512_000L, // total nanos → 74.512 ms
            28_003_000L, // wake  nanos → 28.003 ms
            46_000_000L,
            20_000_000L,
            st,
            5_350_000L);

    String[] c = row.trim().split(",", -1);
    assertEquals(
        "74.512", c[4], "total_ms must be 3-decimal fractional ms (nanos/1e6), not whole ms");
    assertEquals(
        "28.003", c[5], "wake_ms must be 3-decimal fractional ms (nanos/1e6), not whole ms");
    // Parity with the stage columns: they are all %.3f from the same helper path.
    assertEquals("46.000", c[6], "work_ms");
    assertTrue(c[4].contains("."), "total_ms must carry a decimal point — the sub-ms bug is gone");
    assertTrue(c[5].contains("."), "wake_ms must carry a decimal point — the sub-ms bug is gone");
  }

  @Test
  void subMsTotalAndWakeAreNotTruncatedToWholeMillis() {
    // A genuinely sub-ms forge: total 0.620 ms, wake 0.013 ms (the live row the owner flagged).
    // Pre-fix %d over truncated whole ms rendered these as "0"/"0"; post-fix they survive.
    ForgeLoop.StageTiming st = new ForgeLoop.StageTiming(0L, 0L, 0L, 0L);
    String row =
        ProducerService.forgeCsvRow(
            "2026-07-05T00:00:00Z", "abcd", forged(), 620_000L, 13_000L, 0L, 0L, st, 0L);

    String[] c = row.trim().split(",", -1);
    assertEquals("0.620", c[4], "sub-ms total must survive as fractional ms, not truncate to 0");
    assertEquals("0.013", c[5], "sub-ms wake must survive as fractional ms, not truncate to 0");
  }
}
