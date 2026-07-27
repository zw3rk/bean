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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.projection.ProjectionContext;
import com.zw3rk.bean.index.projection.ProjectionRow;
import com.zw3rk.bean.index.projection.ProjectionRunners;
import com.zw3rk.bean.index.projection.RollbackSupport;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** DEX export is a forward-only block-fold projection, distinct from live rollback trackers. */
final class DexBlockFoldProjectionTest {

  private static final byte[] TOKEN = tokenPolicy();

  @Test
  void emitsPoolAndSwapRowsThroughProjectionRunner() {
    List<ProjectionRow> rows = new ArrayList<>();
    DexBlockFoldProjection projection = new DexBlockFoldProjection(DexRegistry.mainnet());

    long applied =
        ProjectionRunners.runBlockFold(
            ProjectionContext.of("mainnet"),
            List.of(
                poolBlock(100, 0xA1, 1, 0x10, 1000, 100), poolBlock(200, 0xB2, 2, 0x20, 1100, 91)),
            rows::add,
            projection);

    assertEquals(2, applied);
    assertEquals(
        List.of("dex_pool_state", "dex_pool_state", "dex_swap"),
        rows.stream().map(r -> r.table().table()).toList());
    assertTrue(rows.getLast().jsonLine().contains("\"ada_volume\":100"), rows.getLast().jsonLine());
  }

  @Test
  void declaresForwardOnlyRollbackPolicy() {
    DexBlockFoldProjection projection = new DexBlockFoldProjection(DexRegistry.mainnet());

    assertEquals(RollbackSupport.NONE, projection.rollbackPolicy().support());
  }

  @Test
  void exportAndLivePathsDedupeTheSameContextTradeKey() {
    SundaeSwapV3FixtureSupport.Case c = SundaeSwapV3FixtureSupport.nightUsdm();
    DexRegistry registry =
        new DexRegistry(List.of(new MinswapV1(), new MinswapV2(), new SundaeSwapV3()));
    IngestBlock previous = previousSundaePoolBlock(c);
    List<DexTransactionContextTradeDecoder> decoders =
        DexTransactionContextTradeDecoders.sundaeSwapV3();

    DexCntEnricher export =
        new DexCntEnricher(
            registry, c.index(), decoders, DexTransactionContextOrderBookFillDecoders.none());
    export.enrich(previous);
    DexTrade exportTrade = export.enrich(c.block()).swaps().getFirst();

    DexTradeTracker live =
        new DexTradeTracker(
            registry, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH, c.index(), decoders);
    live.apply(previous);
    live.apply(c.block());
    String pair = live.pairs().iterator().next();
    DexTrade liveTrade = live.recentTrades(pair).getFirst();

    assertEquals(DexTradeTracker.tradeKey(exportTrade), DexTradeTracker.tradeKey(liveTrade));
  }

  private static byte[] tokenPolicy() {
    byte[] p = new byte[28];
    p[0] = (byte) 0xCC;
    return p;
  }

  private static IngestBlock poolBlock(
      long slot, int hashFill, long blockNo, int txid, long ada, long min) {
    MultiAsset value =
        new MultiAsset(
            Map.of(
                new AssetId(MinswapV1.POOL_NFT_POLICY, "p".getBytes(UTF_8)),
                BigInteger.ONE,
                new AssetId(TOKEN, "MIN".getBytes(UTF_8)),
                BigInteger.valueOf(min)));
    Transaction.Output out = Fixtures.assetOut(Fixtures.baseAddress(0x09, 0x09), ada, value);
    return new IngestBlock(
        Fixtures.point(slot, hashFill),
        blockNo,
        List.of(Fixtures.btx(Fixtures.tx(txid, List.of(), List.of(out)))));
  }

  private static IngestBlock previousSundaePoolBlock(SundaeSwapV3FixtureSupport.Case c) {
    Match match = c.pool().match();
    Transaction.Output out =
        new Transaction.Output(
            match.address(),
            new Transaction.Value(match.coin(), KalxasFixtures.toLedger(match.assets())),
            0,
            0,
            null,
            new Transaction.Output.OutputDatum(null, c.pool().inlineDatum()));
    return new IngestBlock(
        Fixtures.point(c.scoop().slot() - 1, 0x51),
        c.scoop().blockNo() - 1,
        List.of(Fixtures.btx(Fixtures.tx(0x51, List.of(), List.of(out)))));
  }
}
