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

import com.zw3rk.bean.node.forge.ForgeMetricsCsv.ForgedBlock;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * TDD for {@link ForgeMetricsCsv} — resolving {@code slot}/{@code block_no}/{@code hash} by column
 * NAME from the frozen 14-column forge-metrics header, and skipping (not failing on) malformed
 * rows.
 */
final class ForgeMetricsCsvTest {

  // The exact frozen header (Regression_forge_metrics_header_stable).
  private static final String HEADER =
      "ts_iso,slot,block_no,pool,total_ms,wake_ms,work_ms,sigma_ms,vrf_ms,kes_ms,enc_ms,"
          + "append_ms,residual_ms,hash";

  private static final String H1 =
      "aaaa000000000000000000000000000000000000000000000000000000000001";
  private static final String H2 =
      "bbbb000000000000000000000000000000000000000000000000000000000002";

  private static String row(String slot, String block, String hash) {
    // ts,slot,block,pool,total,wake,work,sigma,vrf,kes,enc,append,residual,hash
    return "2026-07-04T09:00:00Z,"
        + slot
        + ","
        + block
        + ",pool0,6,1,5,0.02,0.4,1.0,0.1,0.05,0.5,"
        + hash;
  }

  @Test
  void parsesSlotBlockAndHashByColumnName() {
    List<ForgedBlock> blocks =
        ForgeMetricsCsv.parse(List.of(HEADER, row("2000", "5000", H1), row("2020", "5001", H2)));
    assertEquals(2, blocks.size());
    assertEquals(new ForgedBlock(5000L, H1, 2000L), blocks.get(0));
    assertEquals(new ForgedBlock(5001L, H2, 2020L), blocks.get(1));
  }

  @Test
  void resolvesColumnsByNameNotPositionEvenIfWidened() {
    // A future append-only widening (an extra trailing column) must NOT shift hash off the end —
    // it is resolved by NAME. Here `hash` is no longer the last field.
    String widened = HEADER + ",extra_col";
    String r = row("2000", "5000", H1) + ",EXTRA";
    List<ForgedBlock> blocks = ForgeMetricsCsv.parse(List.of(widened, r));
    assertEquals(1, blocks.size());
    assertEquals(H1, blocks.get(0).hash(), "hash resolved by name, not by last-column position");
    assertEquals(5000L, blocks.get(0).blockNo());
  }

  @Test
  void skipsMalformedRowsInsteadOfFailing() {
    List<ForgedBlock> blocks =
        ForgeMetricsCsv.parse(
            List.of(
                HEADER,
                row("2000", "5000", H1), // good
                row("2020", "5001", ""), // blank hash → skip
                row("2040", "notanumber", H2), // non-numeric block_no → skip
                "2026,partial,row", // too few columns → skip
                "", // blank line → skip
                row("2060", "5003", H2))); // good
    assertEquals(2, blocks.size());
    assertEquals(5000L, blocks.get(0).blockNo());
    assertEquals(5003L, blocks.get(1).blockNo());
  }

  @Test
  void emptyOrHeaderOnlyInputYieldsNoBlocks() {
    assertTrue(ForgeMetricsCsv.parse(List.of()).isEmpty());
    assertTrue(ForgeMetricsCsv.parse(List.of(HEADER)).isEmpty());
  }
}
