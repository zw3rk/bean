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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The R-loadable forge-metrics CSV row format ({@link ProducerService#forgeCsvRow}). Locks the
 * exact column order, count, and sub-ms (fractional) precision so an R {@code read.csv} keeps
 * working.
 */
final class ProducerServiceCsvTest {

  private static ForgeLoop.Forged forged(long blockNo, long slot, byte[] hash) {
    return new ForgeLoop.Forged(
        blockNo, slot, hash, new byte[0], new byte[0], new byte[0], new byte[0]);
  }

  @Test
  void rowHas14ColumnsWithFractionalSubMsStages() {
    // BEAN10-like: total 74, wake 28, work 46; vrf 0.8, kes 15.7, enc 0.05, append 4.1 ms.
    ForgeLoop.Forged b = forged(4398374L, 115230955L, new byte[] {0x4b, (byte) 0xb3, 0x1f});
    ForgeLoop.StageTiming st =
        new ForgeLoop.StageTiming(800_000L, 15_700_000L, 50_000L, 4_100_000L);
    String row =
        ProducerService.forgeCsvRow(
            "2026-06-20T16:00:00Z",
            "deadbeefcafef00d1234", // 20 chars: must truncate to 16
            b,
            74L,
            28L,
            46_000_000L, // produceNanos
            20_000_000L, // sigmaNanos
            st,
            5_350_000L); // residualNanos

    assertTrue(row.endsWith("\n"), "row must be newline-terminated for append");
    String[] c = row.trim().split(",", -1);
    assertEquals(14, c.length, row);
    assertEquals("2026-06-20T16:00:00Z", c[0]); // ts_iso (injected, deterministic)
    assertEquals("115230955", c[1]); // slot
    assertEquals("4398374", c[2]); // block_no
    assertEquals("deadbeefcafef00d", c[3]); // pool truncated to 16
    assertEquals("74", c[4]); // total_ms
    assertEquals("28", c[5]); // wake_ms
    assertEquals("46.000", c[6]); // work_ms
    assertEquals("20.000", c[7]); // sigma_ms
    assertEquals("0.800", c[8]); // vrf_ms — sub-ms survives as fractional
    assertEquals("15.700", c[9]); // kes_ms
    assertEquals("0.050", c[10]); // enc_ms — sub-ms survives
    assertEquals("4.100", c[11]); // append_ms
    assertEquals("5.350", c[12]); // residual_ms
    assertEquals("4bb31f", c[13]); // hash hex
  }

  @Test
  void shortPoolIdIsNotTruncatedAndZeroStagesFormatCleanly() {
    ForgeLoop.Forged b = forged(1L, 2L, new byte[] {(byte) 0xff});
    ForgeLoop.StageTiming zero = new ForgeLoop.StageTiming(0L, 0L, 0L, 0L);
    String row = ProducerService.forgeCsvRow("T", "abcd", b, 0L, 0L, 0L, 0L, zero, 0L);
    String[] c = row.trim().split(",", -1);
    assertEquals("abcd", c[3], "pool shorter than 16 chars stays whole");
    assertEquals("0.000", c[8]); // vrf
    assertEquals("0.000", c[12]); // residual
    assertEquals("ff", c[13]); // hash
  }

  @Test
  void ledSlotOutcomeRowCarriesReasonAndEligibleDenominatorFlag() {
    ForgeLoop.Forged b = forged(4398374L, 115230955L, new byte[] {0x4b, (byte) 0xb3, 0x1f});
    String row =
        ProducerService.ledSlotCsvRow(
            "2026-07-04T00:00:00Z",
            "preview",
            115230955L,
            "deadbeefcafef00d1234",
            BlockProducer.OutcomeReason.FORGED,
            Boolean.TRUE,
            Optional.of(b));

    String[] c = row.trim().split(",", -1);
    assertEquals(9, c.length, row);
    assertEquals("2026-07-04T00:00:00Z", c[0]);
    assertEquals("preview", c[1]);
    assertEquals("115230955", c[2]);
    assertEquals("deadbeefcafef00d", c[3]);
    assertEquals("forged", c[4]);
    assertEquals("true", c[5], "counts in adopted / eligible led slots");
    assertEquals("true", c[6]);
    assertEquals("4398374", c[7]);
    assertEquals("4bb31f", c[8]);
  }

  @Test
  void ledSlotOutcomeUnknownEligibilityIsBlank() {
    String row =
        ProducerService.ledSlotCsvRow(
            "T",
            "preview",
            7L,
            "abcd",
            BlockProducer.OutcomeReason.CHAIN_VETO,
            null,
            Optional.empty());

    String[] c = row.trim().split(",", -1);
    assertEquals("chain_veto", c[4]);
    assertEquals("", c[5], "pre-leadership veto cannot assert denominator membership");
    assertEquals("false", c[6]);
    assertEquals("", c[7]);
    assertEquals("", c[8]);
  }
}
