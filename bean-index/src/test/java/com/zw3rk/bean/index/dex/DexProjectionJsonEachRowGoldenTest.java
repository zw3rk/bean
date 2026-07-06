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
package com.zw3rk.bean.index.dex;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.projection.JsonEachRowGolden;
import com.zw3rk.bean.index.projection.ProjectionContext;
import com.zw3rk.bean.index.projection.ProjectionRow;
import com.zw3rk.bean.index.projection.ProjectionRunners;
import com.zw3rk.bean.index.projection.ProjectionTableSpecs;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Golden JSONEachRow fixtures for deterministic DEX block-fold projection output. */
final class DexProjectionJsonEachRowGoldenTest {

  private static final byte[] TOKEN = tokenPolicy();

  @Test
  void minswapV1PoolAndReserveDeltaRowsMatchJsonEachRowGoldens() throws Exception {
    List<ProjectionRow> rows = runMinswapV1Fold();

    JsonEachRowGolden.assertResource(
        "projection-golden/dex_pool_state.jsonl",
        JsonEachRowGolden.linesFor(rows, ProjectionTableSpecs.DEX_POOL_STATE));
    JsonEachRowGolden.assertResource(
        "projection-golden/dex_swap.jsonl",
        JsonEachRowGolden.linesFor(rows, ProjectionTableSpecs.DEX_SWAP));
  }

  @Test
  void dexAppendOnlyFreshReplayRowsMatchJsonEachRowGolden() throws Exception {
    List<String> first =
        JsonEachRowGolden.linesFor(runMinswapV1Fold(), ProjectionTableSpecs.DEX_SWAP);
    List<String> second =
        JsonEachRowGolden.linesFor(runMinswapV1Fold(), ProjectionTableSpecs.DEX_SWAP);
    assertEquals(first, second, "fresh deterministic replays must emit identical append rows");

    // This compact fixture pins replay determinism for the append-only DEX swap output. It does
    // not synthesize real order-book fills; protocol-specific DEX tests cover those heavier cases.
    List<String> repeated = new ArrayList<>(first);
    repeated.addAll(second);
    JsonEachRowGolden.assertResource("projection-golden/dex_swap_append_replay.jsonl", repeated);
  }

  private static List<ProjectionRow> runMinswapV1Fold() {
    List<ProjectionRow> rows = new ArrayList<>();
    long applied =
        ProjectionRunners.runBlockFold(
            ProjectionContext.of("mainnet"),
            List.of(
                poolBlock(100, 0xA1, 1, 0x10, 1000, 100),
                poolBlock(200, 0xB2, 2, 0x20, 1100, 91)),
            rows::add,
            new DexBlockFoldProjection(DexRegistry.mainnet()));
    assertEquals(2, applied);
    return rows;
  }

  private static byte[] tokenPolicy() {
    byte[] p = new byte[28];
    p[0] = (byte) 0xCC;
    return p;
  }

  private static IngestBlock poolBlock(
      long slot, int hashFill, long blockNo, int txid, long ada, long min) {
    Map<AssetId, BigInteger> quantities = new LinkedHashMap<>();
    quantities.put(new AssetId(MinswapV1.POOL_NFT_POLICY, "p".getBytes(UTF_8)), BigInteger.ONE);
    quantities.put(new AssetId(TOKEN, "MIN".getBytes(UTF_8)), BigInteger.valueOf(min));
    Transaction.Output out =
        Fixtures.assetOut(Fixtures.baseAddress(0x09, 0x09), ada, new MultiAsset(quantities));
    return new IngestBlock(
        Fixtures.point(slot, hashFill),
        blockNo,
        List.of(Fixtures.btx(Fixtures.tx(txid, List.of(), List.of(out)))));
  }
}
