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

import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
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
    Transaction.Output out =
        Fixtures.assetOut(
            Fixtures.baseAddress(0x09, 0x09), ada, KalxasFixtures.toLedger(value));
    return new IngestBlock(
        Fixtures.point(slot, hashFill),
        blockNo,
        List.of(Fixtures.btx(Fixtures.tx(txid, List.of(), List.of(out)))));
  }

  private static DexRegistry registryWithSundae() {
    return new DexRegistry(List.of(new MinswapV1(), new MinswapV2(), new SundaeSwapV3()));
  }

  private static IngestBlock previousSundaePoolBlock(SundaeSwapV3FixtureSupport.Case c) {
    Match match = c.pool().match();
    Transaction.Output out =
        new Transaction.Output(
            match.address(),
            new Transaction.Value(
                match.coin(), KalxasFixtures.toLedger(match.assets())),
            0,
            0,
            null,
            new Transaction.Output.OutputDatum(null, c.pool().inlineDatum()));
    return new IngestBlock(
        Fixtures.point(c.scoop().slot() - 1, 0x51),
        c.scoop().blockNo() - 1,
        List.of(Fixtures.btx(Fixtures.tx(0x51, List.of(), List.of(out)))));
  }

  private static IngestBlock v1AndV2CollisionBlock() {
    byte[] poolId = "p".getBytes(UTF_8);
    Transaction.Output v1 =
        Fixtures.assetOut(
            Fixtures.baseAddress(0x09, 0x09),
            1_000_000L,
            KalxasFixtures.toLedger(
                new MultiAsset(
                    Map.of(
                        new AssetId(MinswapV1.POOL_NFT_POLICY, poolId),
                        BigInteger.ONE,
                        new AssetId(TOKEN, "X".getBytes(UTF_8)),
                        BigInteger.valueOf(100)))));
    Transaction.Output v2 =
        Fixtures.assetOut(
            minswapV2PoolAddress(),
            2_000_000L,
            KalxasFixtures.toLedger(
                new MultiAsset(
                    Map.of(
                        new AssetId(MinswapV2.AUTHEN_POLICY, MinswapV2.MSP),
                        BigInteger.ONE,
                        new AssetId(MinswapV2.AUTHEN_POLICY, poolId),
                        BigInteger.valueOf(500),
                        new AssetId(TOKEN, "Y".getBytes(UTF_8)),
                        BigInteger.valueOf(200)))));
    return new IngestBlock(
        Fixtures.point(100, 0xA1),
        1,
        List.of(Fixtures.btx(Fixtures.tx(0x10, List.of(), List.of(v1, v2)))));
  }

  private static byte[] minswapV2PoolAddress() {
    byte[] credential = HexFormat.of().parseHex(MinswapV2.POOL_CRED_HEX);
    byte[] address = new byte[57];
    address[0] = 0x31;
    System.arraycopy(credential, 0, address, 1, credential.length);
    Arrays.fill(address, 29, address.length, (byte) 0x07);
    return address;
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
    assertTrue(poolRow.contains("\"bid_fee_numerator\":3"));
    assertTrue(poolRow.contains("\"ask_fee_numerator\":3"));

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
  void optionalContextDecoderEmitsSundaeSwapWithRegisteredPoolRow() {
    SundaeSwapV3FixtureSupport.Case c = SundaeSwapV3FixtureSupport.nightUsdm();
    DexCntEnricher.BlockDexRows defaultRows =
        new DexCntEnricher(DexRegistry.mainnet()).enrich(c.block());
    assertEquals(1, defaultRows.pools().size(), "Sundae pool state is registered");
    assertTrue(defaultRows.swaps().isEmpty(), "Sundae trades require the context decoder");

    DexCntEnricher enricher =
        new DexCntEnricher(
            DexRegistry.mainnet(), c.index(), DexTransactionContextTradeDecoders.sundaeSwapV3());

    DexCntEnricher.BlockDexRows rows = enricher.enrich(c.block());

    assertEquals(
        1, rows.pools().size(), "context path also publishes the registered pool-state row");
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

  @Test
  void registeredContextOnlySundaeExportsOneExactTradeAndPoolRow() {
    SundaeSwapV3FixtureSupport.Case c = SundaeSwapV3FixtureSupport.nightUsdm();
    DexCntEnricher enricher =
        new DexCntEnricher(
            registryWithSundae(), c.index(), DexTransactionContextTradeDecoders.sundaeSwapV3());

    DexCntEnricher.BlockDexRows seedRows = enricher.enrich(previousSundaePoolBlock(c));
    assertEquals(1, seedRows.pools().size());
    assertTrue(seedRows.swaps().isEmpty());

    DexCntEnricher.BlockDexRows rows = enricher.enrich(c.block());

    assertEquals(1, rows.pools().size());
    assertEquals(1, rows.swaps().size(), "exact context row must not be duplicated by fallback");
    DexTrade trade = rows.swaps().getFirst();
    assertEquals(Dex.SUNDAESWAP_V3, trade.dex());
    assertEquals(c.pool().poolId(), trade.poolId());
    assertEquals(c.scoop().expectedDeltaA(), trade.amountIn());
    assertEquals(c.scoop().expectedDeltaB().negate(), trade.amountOut());
    DexTrade.OrderDetail detail = trade.orderDetail().orElseThrow();
    assertEquals(c.order().ref().txIdHex() + "#" + c.order().ref().index(), detail.orderRef());
  }

  @Test
  void registeredContextOnlySundaeExportsAllDurableScoopFixtures() {
    for (SundaeSwapV3FixtureSupport.Case c : SundaeSwapV3FixtureSupport.scoopCases()) {
      DexCntEnricher enricher =
          new DexCntEnricher(
              registryWithSundae(), c.index(), DexTransactionContextTradeDecoders.sundaeSwapV3());

      DexCntEnricher.BlockDexRows seedRows = enricher.enrich(previousSundaePoolBlock(c));
      assertEquals(1, seedRows.pools().size(), c.pool().poolId());
      assertTrue(seedRows.swaps().isEmpty(), c.pool().poolId());

      DexCntEnricher.BlockDexRows rows = enricher.enrich(c.block());

      assertEquals(1, rows.pools().size(), c.pool().poolId());
      assertEquals(1, rows.swaps().size(), c.pool().poolId());
      PoolState pool = rows.pools().getFirst();
      DexTrade trade = rows.swaps().getFirst();
      DexTrade.OrderDetail detail = trade.orderDetail().orElseThrow();

      assertEquals(c.pool().poolId(), pool.poolId(), c.pool().poolId());
      assertEquals(c.order().offerAsset(), trade.assetIn(), c.pool().poolId());
      assertEquals(c.order().minimumReceiveAsset(), trade.assetOut(), c.pool().poolId());
      assertEquals(c.order().offerAmount(), detail.grossInputAmount(), c.pool().poolId());
      assertEquals(
          c.order().minimumReceiveAmount(), detail.minimumOutputAmount(), c.pool().poolId());
      assertEquals(expectedFeeSide(c, trade), detail.feeSide(), c.pool().poolId());

      String row = DexCntEnricher.swapRow("mainnet", trade);
      assertTrue(row.contains("\"dex\":\"SUNDAESWAP_V3\""), row);
      assertTrue(row.contains("\"pool_id\":\"" + c.pool().poolId() + "\""), row);
      assertTrue(row.contains("\"order_ref\":\"" + detail.orderRef() + "\""), row);
      assertTrue(row.contains("\"order_fee_side\":\"" + detail.feeSide() + "\""), row);
      assertTrue(row.contains("\"ada_volume\":" + expectedAdaVolume(trade)), row);
    }
  }

  @Test
  void registeredContextOnlySundaeDoesNotExportReserveDeltaWithoutContextDecoder() {
    SundaeSwapV3FixtureSupport.Case c = SundaeSwapV3FixtureSupport.nightUsdm();
    DexCntEnricher enricher = new DexCntEnricher(registryWithSundae());

    assertEquals(1, enricher.enrich(previousSundaePoolBlock(c)).pools().size());
    DexCntEnricher.BlockDexRows rows = enricher.enrich(c.block());

    assertEquals(1, rows.pools().size());
    assertTrue(
        rows.swaps().isEmpty(),
        "registered context-only DEXs must fail closed instead of exporting reserve-delta swaps");
  }

  private static BigInteger expectedAdaVolume(DexTrade trade) {
    if (trade.assetIn().isEmpty()) {
      return trade.amountIn();
    }
    if (trade.assetOut().isEmpty()) {
      return trade.amountOut();
    }
    return BigInteger.ZERO;
  }

  private static String expectedFeeSide(SundaeSwapV3FixtureSupport.Case c, DexTrade trade) {
    if (c.pool().bidFee() == c.pool().askFee()) {
      return "symmetric";
    }
    if (trade.assetIn().equals(c.pool().assetA()) && trade.assetOut().equals(c.pool().assetB())) {
      return "bid";
    }
    if (trade.assetIn().equals(c.pool().assetB()) && trade.assetOut().equals(c.pool().assetA())) {
      return "ask";
    }
    return "directional";
  }

  @Test
  void wingRidersPoolAndSwapRowsUseTreasuryAdjustedReserveDeltas() {
    WingRidersV2FixtureSupport.Case c = WingRidersV2FixtureSupport.adaWrt();
    DexCntEnricher enricher = new DexCntEnricher(DexRegistry.mainnet());

    DexCntEnricher.BlockDexRows seedRows = enricher.enrich(c.beforeBlock());
    assertEquals(1, seedRows.pools().size());
    assertTrue(seedRows.swaps().isEmpty());

    DexCntEnricher.BlockDexRows rows = enricher.enrich(c.afterBlock());
    assertEquals(1, rows.pools().size());
    assertEquals(1, rows.swaps().size());
    PoolState pool = rows.pools().getFirst();
    DexTrade trade = rows.swaps().getFirst();

    assertEquals(Dex.WINGRIDERS_V2, pool.dex());
    assertEquals(c.after().expectedReserveA(), pool.reserveA());
    assertEquals(c.after().expectedReserveB(), pool.reserveB());
    assertEquals(Dex.WINGRIDERS_V2, trade.dex());
    assertEquals(c.scoop().expectedDeltaReserveB(), trade.amountIn());
    assertEquals(c.scoop().expectedDeltaReserveA().negate(), trade.amountOut());

    String poolRow = DexCntEnricher.poolStateRow("mainnet", pool);
    String swapRow = DexCntEnricher.swapRow("mainnet", trade);
    assertTrue(poolRow.contains("\"dex\":\"WINGRIDERS_V2\""), poolRow);
    assertTrue(poolRow.contains("\"fee_numerator\":35"), poolRow);
    assertTrue(swapRow.contains("\"dex\":\"WINGRIDERS_V2\""), swapRow);
    assertTrue(swapRow.contains("\"amount_in\":" + c.scoop().expectedDeltaReserveB()), swapRow);
    assertTrue(swapRow.contains("\"order_ref\":\"\""), swapRow);
  }

  @Test
  void wingRidersAdaToWrtPoolAndSwapRowsUseTreasuryAdjustedReserveDeltas() {
    WingRidersV2FixtureSupport.Case c = WingRidersV2FixtureSupport.adaWrtAdaToWrt();
    DexCntEnricher enricher = new DexCntEnricher(DexRegistry.mainnet());

    DexCntEnricher.BlockDexRows seedRows = enricher.enrich(c.beforeBlock());
    assertEquals(1, seedRows.pools().size());
    assertTrue(seedRows.swaps().isEmpty());

    DexCntEnricher.BlockDexRows rows = enricher.enrich(c.afterBlock());
    assertEquals(1, rows.pools().size());
    assertEquals(1, rows.swaps().size());
    PoolState pool = rows.pools().getFirst();
    DexTrade trade = rows.swaps().getFirst();

    assertEquals(Dex.WINGRIDERS_V2, pool.dex());
    assertEquals(c.after().expectedReserveA(), pool.reserveA());
    assertEquals(c.after().expectedReserveB(), pool.reserveB());
    assertEquals(Dex.WINGRIDERS_V2, trade.dex());
    assertEquals(c.scoop().expectedDeltaReserveA(), trade.amountIn());
    assertEquals(c.scoop().expectedDeltaReserveB().negate(), trade.amountOut());

    String swapRow = DexCntEnricher.swapRow("mainnet", trade);
    assertTrue(swapRow.contains("\"dex\":\"WINGRIDERS_V2\""), swapRow);
    assertTrue(swapRow.contains("\"asset_in\":\"lovelace\""), swapRow);
    assertTrue(swapRow.contains("\"amount_in\":" + c.scoop().expectedDeltaReserveA()), swapRow);
    assertTrue(
        swapRow.contains("\"amount_out\":" + c.scoop().expectedDeltaReserveB().negate()), swapRow);
    assertTrue(swapRow.contains("\"ada_volume\":" + c.scoop().expectedDeltaReserveA()), swapRow);
    assertTrue(swapRow.contains("\"order_ref\":\"\""), swapRow);
  }

  @Test
  void wingRidersAddLiquidityExportsPoolRowsButNoSwapRows() {
    WingRidersV2FixtureSupport.Case c = WingRidersV2FixtureSupport.adaWrtAddLiquidity();
    DexCntEnricher enricher = new DexCntEnricher(DexRegistry.mainnet());

    DexCntEnricher.BlockDexRows seedRows = enricher.enrich(c.beforeBlock());
    assertEquals(1, seedRows.pools().size());
    assertTrue(seedRows.swaps().isEmpty());

    DexCntEnricher.BlockDexRows rows = enricher.enrich(c.afterBlock());

    assertEquals(1, rows.pools().size());
    PoolState pool = rows.pools().getFirst();
    assertEquals(c.after().expectedReserveA(), pool.reserveA());
    assertEquals(c.after().expectedReserveB(), pool.reserveB());
    assertTrue(rows.swaps().isEmpty(), "same-sign add-liquidity delta must not export a swap row");

    String poolRow = DexCntEnricher.poolStateRow("mainnet", pool);
    assertTrue(poolRow.contains("\"dex\":\"WINGRIDERS_V2\""), poolRow);
    assertTrue(poolRow.contains("\"reserve_a\":" + c.after().expectedReserveA()), poolRow);
    assertTrue(poolRow.contains("\"reserve_b\":" + c.after().expectedReserveB()), poolRow);
  }

  @Test
  void wingRidersWithdrawLiquidityExportsPoolRowsButNoSwapRows() {
    WingRidersV2FixtureSupport.Case c = WingRidersV2FixtureSupport.adaWrtWithdrawLiquidity();
    DexCntEnricher enricher = new DexCntEnricher(DexRegistry.mainnet());

    DexCntEnricher.BlockDexRows seedRows = enricher.enrich(c.beforeBlock());
    assertEquals(1, seedRows.pools().size());
    assertTrue(seedRows.swaps().isEmpty());

    DexCntEnricher.BlockDexRows rows = enricher.enrich(c.afterBlock());

    assertEquals(1, rows.pools().size());
    PoolState pool = rows.pools().getFirst();
    assertEquals(c.after().expectedReserveA(), pool.reserveA());
    assertEquals(c.after().expectedReserveB(), pool.reserveB());
    assertTrue(rows.swaps().isEmpty(), "same-sign withdraw delta must not export a swap row");

    String poolRow = DexCntEnricher.poolStateRow("mainnet", pool);
    assertTrue(poolRow.contains("\"dex\":\"WINGRIDERS_V2\""), poolRow);
    assertTrue(poolRow.contains("\"reserve_a\":" + c.after().expectedReserveA()), poolRow);
    assertTrue(poolRow.contains("\"reserve_b\":" + c.after().expectedReserveB()), poolRow);
  }

  @Test
  void wingRidersTreasuryOnlyMovementExportsPoolRowsButNoSwapRows() {
    WingRidersV2FixtureSupport.Case c = WingRidersV2FixtureSupport.adaWrtTreasuryExtraction();
    DexCntEnricher enricher = new DexCntEnricher(DexRegistry.mainnet());

    DexCntEnricher.BlockDexRows seedRows = enricher.enrich(c.beforeBlock());
    assertEquals(1, seedRows.pools().size());
    assertTrue(seedRows.swaps().isEmpty());

    DexCntEnricher.BlockDexRows rows = enricher.enrich(c.afterBlock());

    assertEquals(1, rows.pools().size());
    PoolState pool = rows.pools().getFirst();
    assertEquals(c.before().expectedReserveA(), pool.reserveA());
    assertEquals(c.before().expectedReserveB(), pool.reserveB());
    assertEquals(c.after().expectedReserveA(), pool.reserveA());
    assertEquals(c.after().expectedReserveB(), pool.reserveB());
    assertTrue(rows.swaps().isEmpty(), "treasury-only delta must not export a swap row");

    String poolRow = DexCntEnricher.poolStateRow("mainnet", pool);
    assertTrue(poolRow.contains("\"dex\":\"WINGRIDERS_V2\""), poolRow);
    assertTrue(poolRow.contains("\"reserve_a\":" + c.after().expectedReserveA()), poolRow);
    assertTrue(poolRow.contains("\"reserve_b\":" + c.after().expectedReserveB()), poolRow);
  }

  @Test
  void wingRidersTreasuryRewardAccrualExportsPoolRowsButNoSwapRows() {
    WingRidersV2FixtureSupport.Case c = WingRidersV2FixtureSupport.adaWrtTreasuryRewardAccrual();
    DexCntEnricher enricher = new DexCntEnricher(DexRegistry.mainnet());

    DexCntEnricher.BlockDexRows seedRows = enricher.enrich(c.beforeBlock());
    assertEquals(1, seedRows.pools().size());
    assertTrue(seedRows.swaps().isEmpty());

    DexCntEnricher.BlockDexRows rows = enricher.enrich(c.afterBlock());

    assertEquals(1, rows.pools().size());
    PoolState pool = rows.pools().getFirst();
    assertEquals(c.before().expectedReserveA(), pool.reserveA());
    assertEquals(c.before().expectedReserveB(), pool.reserveB());
    assertEquals(c.after().expectedReserveA(), pool.reserveA());
    assertEquals(c.after().expectedReserveB(), pool.reserveB());
    assertTrue(rows.swaps().isEmpty(), "treasury reward accrual must not export a swap row");

    String poolRow = DexCntEnricher.poolStateRow("mainnet", pool);
    assertTrue(poolRow.contains("\"dex\":\"WINGRIDERS_V2\""), poolRow);
    assertTrue(poolRow.contains("\"reserve_a\":" + c.after().expectedReserveA()), poolRow);
    assertTrue(poolRow.contains("\"reserve_b\":" + c.after().expectedReserveB()), poolRow);
  }

  @Test
  void localSpectrumLegacyRegistryExportsPoolRowsButMainnetRegistryStaysSilent() {
    SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture =
        SpectrumLegacyCfmmFixtureSupport.legacyCfmmV1();

    assertTrue(
        new DexCntEnricher(DexRegistry.mainnet())
            .enrich(fixture.block(0x73, 0x73))
            .pools()
            .isEmpty(),
        "default mainnet registry does not expose Spectrum legacy coverage");

    DexCntEnricher.BlockDexRows rows =
        new DexCntEnricher(SpectrumLegacyCfmmFixtureSupport.localRegistry())
            .enrich(fixture.block(0x74, 0x74));

    assertEquals(1, rows.pools().size());
    assertTrue(rows.swaps().isEmpty(), "first pool sighting does not produce a swap row");
    PoolState pool = rows.pools().getFirst();
    assertEquals(Dex.SPECTRUM_LEGACY_CFMM, pool.dex());
    assertEquals(fixture.poolId(), pool.poolId());
    assertTrue(pool.isAdaA());
    assertEquals(BigInteger.valueOf(fixture.coin()), pool.reserveA());
    assertEquals(fixture.assetY(), pool.assetB().orElseThrow());
    assertEquals(fixture.assetYQuantity(), pool.reserveB());
    assertEquals(3, pool.feeNumerator());
    assertEquals(1000, pool.feeDenominator());

    String row = DexCntEnricher.poolStateRow("mainnet", pool);
    assertTrue(row.contains("\"dex\":\"SPECTRUM_LEGACY_CFMM\""), row);
    assertTrue(row.contains("\"pool_id\":\"" + fixture.poolId() + "\""), row);
    assertTrue(row.contains("\"asset_a\":\"lovelace\""), row);
    assertTrue(row.contains("\"reserve_a\":" + fixture.coin()), row);
    assertTrue(row.contains("\"reserve_b\":" + fixture.assetYQuantity()), row);
    assertTrue(row.contains("\"fee_numerator\":3"), row);
    assertTrue(row.contains("\"fee_denominator\":1000"), row);
  }
}
