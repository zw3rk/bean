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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * {@link BackfillProgress}: the queryable status snapshot. {@link BackfillProgress#compute} derives
 * pct / rate / eta from blocks-done, total, and elapsed; {@link BackfillProgress#toJson} renders a
 * {@code sentry.backfill_progress} JSONEachRow line whose keys match the schema columns.
 */
final class BackfillProgressTest {

  @Test
  void computeDerivesPctRateAndEta() {
    // 250 of 1000 blocks in 5s → 25%, 50 blk/s, ETA = 750/50 = 15s.
    BackfillProgress p =
        BackfillProgress.compute(
            "protocol-version",
            "preview",
            BackfillState.RUNNING,
            250,
            1000,
            999,
            5.0,
            "",
            100L,
            105L);

    assertEquals(25.0, p.pct(), 1e-9);
    assertEquals(50.0, p.rateBlocksPerSec(), 1e-9);
    assertEquals(15L, p.etaSeconds());
    assertEquals(250L, p.blocksDone());
    assertEquals(1000L, p.totalBlocks());
    assertEquals(999L, p.tipBlock());
    assertEquals(BackfillState.RUNNING, p.state());
  }

  @Test
  void computeIsSafeAtZeroTotalAndZeroElapsed() {
    BackfillProgress p =
        BackfillProgress.compute(
            "empty", "preview", BackfillState.DONE, 0, 0, 0, 0.0, "no blocks", 100L, 100L);
    assertEquals(0.0, p.pct(), 1e-9, "no divide-by-zero on an empty backfill");
    assertEquals(0.0, p.rateBlocksPerSec(), 1e-9);
    assertEquals(0L, p.etaSeconds());
  }

  @Test
  void toJsonCarriesEverySchemaColumn() {
    BackfillProgress p =
        BackfillProgress.compute(
            "protocol-version",
            "preview",
            BackfillState.SWAPPING,
            500,
            1000,
            1200,
            10.0,
            "swapping",
            100L,
            110L);
    String json = p.toJson();

    assertTrue(json.contains("\"job\":\"protocol-version\""), json);
    assertTrue(json.contains("\"network\":\"preview\""), json);
    assertTrue(json.contains("\"state\":\"SWAPPING\""), json);
    assertTrue(json.contains("\"blocks_done\":500"), json);
    assertTrue(json.contains("\"tip_block\":1200"), json);
    assertTrue(json.contains("\"total_blocks\":1000"), json);
    assertTrue(json.contains("\"pct\":50.0"), json);
    assertTrue(json.contains("\"rate_blocks_s\":50.0"), json);
    assertTrue(json.contains("\"eta_seconds\":10"), json);
    assertTrue(json.contains("\"detail\":\"swapping\""), json);
    assertTrue(json.contains("\"started_at\":100"), json);
    assertTrue(json.contains("\"updated_at\":110"), json);
  }
}
