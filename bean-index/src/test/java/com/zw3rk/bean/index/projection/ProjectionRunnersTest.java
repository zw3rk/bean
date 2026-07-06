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

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IngestBlock;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Minimal runner tests for block-fold and snapshot projections. */
final class ProjectionRunnersTest {

  @Test
  void blockFoldRunnerFeedsBlocksInOrderThroughTheSharedSink() {
    List<String> rows = new ArrayList<>();
    ProjectionSink sink = row -> rows.add(row.table().table() + ":" + row.jsonLine());
    BlockFoldProjection projection =
        (context, block, out) ->
            out.accept(
                ProjectionTableSpecs.DEX_SWAP,
                "{\"network\":\"" + context.network() + "\",\"slot_no\":" + block.slot() + "}");

    ProjectionRunners.runBlockFold(
        ProjectionContext.of("mainnet"),
        List.of(block(10, 0xA1, 1), block(11, 0xA2, 2)),
        sink,
        projection);

    assertEquals(
        List.of(
            "dex_swap:{\"network\":\"mainnet\",\"slot_no\":10}",
            "dex_swap:{\"network\":\"mainnet\",\"slot_no\":11}"),
        rows);
  }

  @Test
  void snapshotRunnerUsesTheSameProjectionSinkAbstraction() {
    List<String> rows = new ArrayList<>();
    ProjectionSink sink = row -> rows.add(row.table().table() + ":" + row.jsonLine());
    SnapshotProjection projection =
        (context, out) ->
            out.accept(
                ProjectionTableSpecs.CNT_ASSET,
                "{\"network\":\"" + context.network() + "\",\"policy_id\":\"aa\"}");

    ProjectionRunners.runSnapshot(ProjectionContext.of("mainnet"), sink, projection);

    assertEquals(List.of("cnt_asset:{\"network\":\"mainnet\",\"policy_id\":\"aa\"}"), rows);
  }

  @Test
  void projectionsDeclareRollbackPolicyExplicitly() {
    BlockFoldProjection forwardOnly = (context, block, out) -> {};
    RollbackPolicy rollbackAware =
        new RollbackPolicy(RollbackSupport.SNAPSHOT_RESTORE, "snapshots reset undo journals");
    BlockFoldProjection withRollback =
        new BlockFoldProjection() {
          @Override
          public RollbackPolicy rollbackPolicy() {
            return rollbackAware;
          }

          @Override
          public void apply(ProjectionContext context, IngestBlock block, ProjectionSink sink) {}
        };

    assertEquals(RollbackPolicy.NONE, forwardOnly.rollbackPolicy());
    assertEquals(rollbackAware, withRollback.rollbackPolicy());
  }

  private static IngestBlock block(long slot, int hash, long blockNo) {
    return new IngestBlock(Fixtures.point(slot, hash), blockNo, List.of());
  }
}
