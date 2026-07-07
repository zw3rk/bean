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
package com.zw3rk.bean.index.projection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.analytics.JsonEachRowSinks;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Contract tests for public Kalxas analytics projection tables. */
final class ProjectionTableSpecsTest {

  @Test
  void publicAnalyticsTablesDeclareReplayModeAndKeys() {
    assertEquals(
        ReplayMode.REPLACING,
        ProjectionTableSpecs.DEX_POOL_STATE.replayMode(),
        "pool state is latest-row-per-pool");
    assertEquals(
        List.of("network", "dex", "pool_id"), ProjectionTableSpecs.DEX_POOL_STATE.keyColumns());

    assertEquals(
        ReplayMode.APPEND_ONLY,
        ProjectionTableSpecs.DEX_SWAP.replayMode(),
        "swap rows are append-only and need explicit replay handling");
    assertEquals(
        List.of(
            "network",
            "dex",
            "pool_id",
            "tx_id",
            "asset_in",
            "amount_in",
            "asset_out",
            "amount_out",
            "order_ref"),
        ProjectionTableSpecs.DEX_SWAP.keyColumns());

    assertEquals(ReplayMode.APPEND_ONLY, ProjectionTableSpecs.DEX_ORDERBOOK_FILL.replayMode());
    assertEquals(
        List.of("network", "dex", "pair", "slot_no", "tx_id", "order_ref", "fill_index"),
        ProjectionTableSpecs.DEX_ORDERBOOK_FILL.keyColumns());

    assertEquals(ReplayMode.REPLACING, ProjectionTableSpecs.CNT_ASSET.replayMode());
    assertEquals(
        List.of("network", "policy_id", "asset_name"), ProjectionTableSpecs.CNT_ASSET.keyColumns());

    assertEquals(ReplayMode.REPLACING, ProjectionTableSpecs.CNT_ASSET_METADATA.replayMode());
    assertEquals(
        List.of("network", "policy_id", "asset_name"),
        ProjectionTableSpecs.CNT_ASSET_METADATA.keyColumns());

    assertEquals(ReplayMode.REPLACING, ProjectionTableSpecs.CNT_ASSET_PUBLIC_TOP.replayMode());
    assertEquals(
        List.of("network", "rank"), ProjectionTableSpecs.CNT_ASSET_PUBLIC_TOP.keyColumns());

    assertEquals(ReplayMode.REPLACING, ProjectionTableSpecs.DEX_PAIR_SUMMARY.replayMode());
    assertEquals(
        List.of("network", "dex", "rank"), ProjectionTableSpecs.DEX_PAIR_SUMMARY.keyColumns());

    assertEquals(ReplayMode.REPLACING, ProjectionTableSpecs.DEX_POOL_PUBLIC_TOP.replayMode());
    assertEquals(
        List.of("network", "dex_filter", "rank"),
        ProjectionTableSpecs.DEX_POOL_PUBLIC_TOP.keyColumns());
  }

  @Test
  void tableSpecsMatchClickHouseSchemaColumns() throws Exception {
    String schema = schema();
    for (TableSpec spec : ProjectionTableSpecs.publicAnalyticsTables()) {
      String createTable = createTableBlock(schema, spec.table());
      for (String column : spec.requiredColumns()) {
        assertTrue(
            createTable.contains(column),
            () -> spec.table() + " schema is missing required projection column " + column);
      }
    }
  }

  @Test
  void projectionSinkForwardsRowsToJsonEachRowSink() {
    List<String> accepted = new ArrayList<>();
    JsonEachRowSinks.RowSink rowSink =
        new JsonEachRowSinks.RowSink() {
          @Override
          public void accept(String table, String jsonLine) {
            accepted.add(table + ":" + jsonLine);
          }

          @Override
          public void close() {}
        };

    ProjectionSink sink = ProjectionSink.rowSink(rowSink);
    sink.accept(ProjectionRow.of(ProjectionTableSpecs.CNT_ASSET, "{\"network\":\"mainnet\"}"));

    assertEquals(List.of("cnt_asset:{\"network\":\"mainnet\"}"), accepted);
  }

  private static String schema() throws IOException {
    for (Path p :
        List.of(
            Path.of("config/sentry-clickhouse/schema.sql"),
            Path.of("../config/sentry-clickhouse/schema.sql"))) {
      if (Files.exists(p)) {
        return Files.readString(p);
      }
    }
    throw new IllegalStateException("config/sentry-clickhouse/schema.sql not found from cwd");
  }

  private static String createTableBlock(String schema, String table) {
    String needle = "CREATE TABLE IF NOT EXISTS sentry." + table;
    int start = schema.indexOf(needle);
    assertTrue(start >= 0, () -> "schema missing table " + table);
    int next = schema.indexOf("CREATE TABLE IF NOT EXISTS sentry.", start + needle.length());
    return next < 0 ? schema.substring(start) : schema.substring(start, next);
  }
}
