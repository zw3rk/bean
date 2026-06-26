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
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Enricher fold: blocks → per-block pool-state + swap rows, rendered as ClickHouse JSONEachRow. */
final class DexCntEnricherTest {

  private static final byte[] TOKEN = tokenPolicy();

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

  private static IngestBlock v1AndV2CollisionBlock() {
    byte[] poolId = "p".getBytes(UTF_8);
    Transaction.Output v1 =
        Fixtures.assetOut(
            Fixtures.baseAddress(0x09, 0x09),
            1_000_000L,
            new MultiAsset(
                Map.of(
                    new AssetId(MinswapV1.POOL_NFT_POLICY, poolId),
                    BigInteger.ONE,
                    new AssetId(TOKEN, "X".getBytes(UTF_8)),
                    BigInteger.valueOf(100))));
    Transaction.Output v2 =
        Fixtures.assetOut(
            Fixtures.baseAddress(0x08, 0x08),
            2_000_000L,
            new MultiAsset(
                Map.of(
                    new AssetId(MinswapV2.AUTHEN_POLICY, MinswapV2.MSP),
                    BigInteger.ONE,
                    new AssetId(MinswapV2.AUTHEN_POLICY, poolId),
                    BigInteger.valueOf(500),
                    new AssetId(TOKEN, "Y".getBytes(UTF_8)),
                    BigInteger.valueOf(200))));
    return new IngestBlock(
        Fixtures.point(100, 0xA1),
        1,
        List.of(Fixtures.btx(Fixtures.tx(0x10, List.of(), List.of(v1, v2)))));
  }

  @Test
  void foldsPoolStatesAndSwapsThenRendersRows() {
    DexCntEnricher e = new DexCntEnricher();

    DexCntEnricher.BlockDexRows r1 = e.enrich(poolBlock(100, 0xA1, 1, 0x10, 1000, 100));
    assertEquals(1, r1.pools().size(), "one pool state");
    assertTrue(r1.swaps().isEmpty(), "no swap on first sighting");

    DexCntEnricher.BlockDexRows r2 = e.enrich(poolBlock(200, 0xB2, 2, 0x20, 1100, 91));
    assertEquals(1, r2.pools().size());
    assertEquals(1, r2.swaps().size(), "reserves moved → one net swap");

    String poolRow = DexCntEnricher.poolStateRow("preview", r2.pools().get(0));
    assertTrue(poolRow.contains("\"network\":\"preview\""));
    assertTrue(poolRow.contains("\"dex\":\"MINSWAP_V1\""));
    assertTrue(poolRow.contains("\"asset_a\":\"lovelace\""), "ADA side rendered as lovelace");
    assertTrue(poolRow.contains("\"reserve_a\":1100"), "ADA reserve = coin");
    assertTrue(poolRow.contains("\"fee_numerator\":3"));

    String swapRow = DexCntEnricher.swapRow("preview", r2.swaps().get(0));
    assertTrue(swapRow.contains("\"ada_volume\":100"), "100 ADA volume");
    assertTrue(swapRow.contains("\"pair\":\""), "canonical pair key present");
    assertTrue(swapRow.contains("\"dex\":\"MINSWAP_V1\""));
    assertTrue(swapRow.contains("\"order_ref\":\"\""), swapRow);
    assertTrue(swapRow.contains("\"order_gross_input\":0"), swapRow);
    assertTrue(swapRow.contains("\"order_gross_output\":0"), swapRow);
    assertTrue(swapRow.contains("\"order_min_output\":0"), swapRow);
    assertTrue(swapRow.contains("\"order_payout\":0"), swapRow);
    assertTrue(swapRow.contains("\"order_fee_side\":\"\""), swapRow);
  }

  @Test
  void emitsBothRowsWhenDifferentDexesSharePoolIdBytes() {
    DexCntEnricher.BlockDexRows rows = new DexCntEnricher().enrich(v1AndV2CollisionBlock());

    assertEquals(2, rows.pools().size(), "internal key includes DEX, public pool_id stays local");
    assertTrue(rows.pools().stream().anyMatch(p -> p.dex() == Dex.MINSWAP_V1));
    assertTrue(rows.pools().stream().anyMatch(p -> p.dex() == Dex.MINSWAP_V2));
  }

  @Test
  void optionalContextDecoderEmitsSundaeSwapWithoutPublicPoolRow() {
    SundaeSwapV3FixtureSupport.Case c = SundaeSwapV3FixtureSupport.nightUsdm();
    DexCntEnricher.BlockDexRows defaultRows =
        new DexCntEnricher(DexRegistry.mainnet()).enrich(c.block());
    assertTrue(defaultRows.pools().isEmpty(), "Sundae pools are still hidden from mainnet registry");
    assertTrue(defaultRows.swaps().isEmpty(), "context decoder is opt-in");

    DexCntEnricher enricher =
        new DexCntEnricher(
            DexRegistry.mainnet(), c.index(), DexTransactionContextTradeDecoders.sundaeSwapV3());

    DexCntEnricher.BlockDexRows rows = enricher.enrich(c.block());

    assertTrue(rows.pools().isEmpty(), "context path does not publish a pool-state row yet");
    assertEquals(1, rows.swaps().size());
    DexTrade trade = rows.swaps().getFirst();
    assertEquals(Dex.SUNDAESWAP_V3, trade.dex());
    assertEquals(c.scoop().expectedDeltaA(), trade.amountIn());
    assertEquals(c.scoop().expectedDeltaB().negate(), trade.amountOut());
    DexTrade.OrderDetail detail = trade.orderDetail().orElseThrow();
    assertEquals(c.order().ref().txIdHex() + "#" + c.order().ref().index(), detail.orderRef());
    assertEquals(c.order().offerAmount(), detail.grossInputAmount());
    assertEquals(trade.amountOut(), detail.grossOutputAmount());
    assertEquals(c.order().minimumReceiveAmount(), detail.minimumOutputAmount());
    assertEquals(trade.amountOut(), detail.payoutAmount());
    assertEquals("symmetric", detail.feeSide());
    String row = DexCntEnricher.swapRow("mainnet", trade);
    assertTrue(row.contains("\"dex\":\"SUNDAESWAP_V3\""), row);
    assertTrue(row.contains("\"ada_volume\":0"), row);
    assertTrue(row.contains("\"slot_no\":" + c.scoop().slot()), row);
    assertTrue(row.contains("\"block_no\":" + c.scoop().blockNo()), row);
    assertTrue(row.contains("\"tx_id\":\"" + c.scoop().txId() + "\""), row);
    assertTrue(row.contains("\"order_ref\":\"" + detail.orderRef() + "\""), row);
    assertTrue(row.contains("\"order_gross_input\":" + c.order().offerAmount()), row);
    assertTrue(row.contains("\"order_gross_output\":" + trade.amountOut()), row);
    assertTrue(row.contains("\"order_min_output\":" + c.order().minimumReceiveAmount()), row);
    assertTrue(row.contains("\"order_payout\":" + trade.amountOut()), row);
    assertTrue(row.contains("\"order_fee_side\":\"symmetric\""), row);
  }

  @Test
  void optionalContextDecoderResolvesHashOnlySpentDatums() {
    SundaeSwapV3FixtureSupport.Case c = SundaeSwapV3FixtureSupport.nightUsdm();
    DexCntEnricher enricher =
        new DexCntEnricher(
            DexRegistry.mainnet(),
            c.hashOnlyDatumIndex(),
            DexTransactionContextTradeDecoders.sundaeSwapV3());

    DexCntEnricher.BlockDexRows rows = enricher.enrich(c.block());

    assertEquals(1, rows.swaps().size());
    assertEquals(Dex.SUNDAESWAP_V3, rows.swaps().getFirst().dex());
  }
}
