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
package com.zw3rk.bean.index.http;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.dex.DexPoolTracker;
import com.zw3rk.bean.index.dex.DexRegistry;
import com.zw3rk.bean.index.dex.DexTradeTracker;
import com.zw3rk.bean.index.dex.MuesliSwapAmm;
import com.zw3rk.bean.index.dex.MuesliSwapAmmFixtureSupport;
import com.zw3rk.bean.index.dex.SpectrumLegacyCfmmFixtureSupport;
import com.zw3rk.bean.index.dex.WingRidersV2;
import com.zw3rk.bean.index.dex.WingRidersV2FixtureSupport;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * DEX read model: /dex/pools, /dex/pool/{id}, /dex/pairs over the live pool tracker (rules 4/8).
 */
final class DexApiTest {

  // The Minswap V1 pool-NFT policy (public mainnet identifier; lode/research/dex/minswap.md).
  private static final byte[] V1_NFT =
      HexFormat.of().parseHex("0be55d262b29f564998ff81efe21bdc0022621c12f15af08d0f2ddb1");
  private static final byte[] TOKEN = tokenPolicy();

  private static byte[] tokenPolicy() {
    byte[] p = new byte[28];
    p[0] = (byte) 0xCC;
    return p;
  }

  private static String hex(String s) {
    return HexFormat.of().formatHex(s.getBytes(UTF_8));
  }

  private static IngestBlock poolBlock(
      long slot, int hashFill, long blockNo, int txid, String poolId, long ada, long reserveX) {
    MultiAsset value =
        new MultiAsset(
            Map.of(
                new AssetId(V1_NFT, poolId.getBytes(UTF_8)),
                BigInteger.ONE,
                new AssetId(TOKEN, "MIN".getBytes(UTF_8)),
                BigInteger.valueOf(reserveX)));
    Transaction.Output out = Fixtures.assetOut(Fixtures.baseAddress(0x09, 0x09), ada, value);
    return new IngestBlock(
        Fixtures.point(slot, hashFill),
        blockNo,
        List.of(Fixtures.btx(Fixtures.tx(txid, List.of(), List.of(out)))));
  }

  @Test
  void poolsAndSinglePool() {
    DexPoolTracker t = new DexPoolTracker();
    t.apply(poolBlock(100, 0xA1, 1, 0x10, "p1", 2_000_000L, 1000));
    DexApi api = new DexApi(t);

    String all = api.pools();
    assertTrue(all.contains("\"pool_id\":\"" + hex("p1") + "\""));
    assertTrue(all.contains("\"dex\":\"MINSWAP_V1\""));
    assertTrue(all.contains("\"reserve_a\":2000000"), "ADA reserve = coin");
    assertTrue(all.contains("\"reserve_b\":1000"));
    assertTrue(all.contains("\"ada\":true"), "ADA side rendered");

    String one = api.pool(hex("p1")).orElseThrow();
    assertTrue(one.contains("\"fee_numerator\":3"), "V1 fee 3/1000");
    assertTrue(one.contains("\"bid_fee_numerator\":3"), "symmetric V1 bid fee mirrors legacy fee");
    assertTrue(one.contains("\"ask_fee_numerator\":3"), "symmetric V1 ask fee mirrors legacy fee");
    assertTrue(api.pool("deadbeef").isEmpty(), "unknown pool is absent");
  }

  @Test
  void pairsAggregateReservesAcrossPools() {
    DexPoolTracker t = new DexPoolTracker();
    // Two pools of the SAME pair (ADA / MIN), different pool ids.
    t.apply(poolBlock(100, 0xA1, 1, 0x10, "p1", 1_000_000L, 1000));
    t.apply(poolBlock(200, 0xB2, 2, 0x20, "p2", 3_000_000L, 2000));
    DexApi api = new DexApi(t);

    String pairs = api.pairs();
    assertTrue(pairs.contains("\"pool_count\":2"), "two pools of the same pair are one pair");
    assertTrue(pairs.contains("\"reserve_a\":4000000"), "summed ADA reserve");
    assertTrue(pairs.contains("\"reserve_b\":3000"), "summed token reserve");
  }

  @Test
  void volumeTradesAndOhlc() {
    DexPoolTracker poolTracker = new DexPoolTracker();
    DexTradeTracker tradeTracker = new DexTradeTracker();
    IngestBlock b1 = poolBlock(100, 0xA1, 1, 0x10, "p1", 1000, 100); // pool appears
    IngestBlock b2 = poolBlock(200, 0xB2, 2, 0x20, "p1", 1100, 91); // 100 ADA in, MIN out (a buy)
    for (IngestBlock b : List.of(b1, b2)) {
      poolTracker.apply(b);
      tradeTracker.apply(b);
    }
    DexApi api = new DexApi(poolTracker, tradeTracker);

    String volumes = api.volumes();
    assertTrue(volumes.contains("\"trade_count\":1"), "one trade");
    assertTrue(volumes.contains("\"ada_volume\":100"), "100 ADA volume");

    String pairKey = tradeTracker.pairs().iterator().next();
    String trades = api.pairTrades(pairKey);
    assertTrue(trades.contains("\"dex\":\"MINSWAP_V1\""));
    assertTrue(trades.contains("\"ada_volume\":100"));

    String ohlc = api.ohlc(pairKey, 1000);
    assertTrue(ohlc.contains("\"trades\":1"), "one candle, one trade");
    assertTrue(ohlc.contains("\"open\":"), "OHLC prices present");
  }

  @Test
  void wingRidersFixturesReachPoolsPairsVolumesAndTrades() {
    WingRidersV2FixtureSupport.Case c = WingRidersV2FixtureSupport.adaWrt();
    DexPoolTracker poolTracker = new DexPoolTracker();
    DexTradeTracker tradeTracker = new DexTradeTracker();
    for (IngestBlock b : List.of(c.beforeBlock(), c.afterBlock())) {
      poolTracker.apply(b);
      tradeTracker.apply(b);
    }
    DexApi api = new DexApi(poolTracker, tradeTracker);
    String poolId = HexFormat.of().formatHex(c.after().lpToken().assetName());

    String pools = api.pools();
    assertTrue(pools.contains("\"dex\":\"WINGRIDERS_V2\""), pools);
    assertTrue(pools.contains("\"pool_id\":\"" + poolId + "\""), pools);
    assertTrue(pools.contains("\"reserve_a\":" + c.after().expectedReserveA()), pools);
    assertTrue(pools.contains("\"reserve_b\":" + c.after().expectedReserveB()), pools);
    assertTrue(pools.contains("\"fee_numerator\":" + WingRidersV2.SWAP_FEE_NUMERATOR), pools);
    assertTrue(pools.contains("\"fee_denominator\":" + WingRidersV2.FEE_DENOMINATOR), pools);

    String one = api.pool(poolId).orElseThrow();
    assertTrue(one.contains("\"dex\":\"WINGRIDERS_V2\""), one);
    assertTrue(one.contains("\"bid_fee_numerator\":" + WingRidersV2.SWAP_FEE_NUMERATOR), one);
    assertTrue(one.contains("\"ask_fee_numerator\":" + WingRidersV2.SWAP_FEE_NUMERATOR), one);

    String pairs = api.pairs();
    assertTrue(pairs.contains("\"pool_count\":1"), pairs);
    assertTrue(pairs.contains("\"reserve_a\":" + c.after().expectedReserveA()), pairs);
    assertTrue(pairs.contains("\"reserve_b\":" + c.after().expectedReserveB()), pairs);

    String volumes = api.volumes();
    BigInteger expectedAdaVolume = c.scoop().expectedDeltaReserveA().negate();
    assertTrue(volumes.contains("\"trade_count\":1"), volumes);
    assertTrue(volumes.contains("\"ada_volume\":" + expectedAdaVolume), volumes);

    String pairKey = tradeTracker.pairs().iterator().next();
    String trades = api.pairTrades(pairKey);
    assertTrue(trades.contains("\"dex\":\"WINGRIDERS_V2\""), trades);
    assertTrue(trades.contains("\"amount_in\":" + c.scoop().expectedDeltaReserveB()), trades);
    assertTrue(trades.contains("\"amount_out\":" + expectedAdaVolume), trades);
    assertTrue(trades.contains("\"ada_volume\":" + expectedAdaVolume), trades);
  }

  @Test
  void wingRidersAdaToWrtFixtureReachesVolumesAndTrades() {
    WingRidersV2FixtureSupport.Case c = WingRidersV2FixtureSupport.adaWrtAdaToWrt();
    DexPoolTracker poolTracker = new DexPoolTracker();
    DexTradeTracker tradeTracker = new DexTradeTracker();
    for (IngestBlock b : List.of(c.beforeBlock(), c.afterBlock())) {
      poolTracker.apply(b);
      tradeTracker.apply(b);
    }
    DexApi api = new DexApi(poolTracker, tradeTracker);

    String pools = api.pools();
    assertTrue(pools.contains("\"dex\":\"WINGRIDERS_V2\""), pools);
    assertTrue(pools.contains("\"reserve_a\":" + c.after().expectedReserveA()), pools);
    assertTrue(pools.contains("\"reserve_b\":" + c.after().expectedReserveB()), pools);

    String volumes = api.volumes();
    BigInteger expectedAdaVolume = c.scoop().expectedDeltaReserveA();
    assertTrue(volumes.contains("\"trade_count\":1"), volumes);
    assertTrue(volumes.contains("\"ada_volume\":" + expectedAdaVolume), volumes);

    String pairKey = tradeTracker.pairs().iterator().next();
    String trades = api.pairTrades(pairKey);
    assertTrue(trades.contains("\"dex\":\"WINGRIDERS_V2\""), trades);
    assertTrue(trades.contains("\"asset_in\":{\"ada\":true}"), trades);
    assertTrue(trades.contains("\"amount_in\":" + c.scoop().expectedDeltaReserveA()), trades);
    assertTrue(
        trades.contains("\"amount_out\":" + c.scoop().expectedDeltaReserveB().negate()), trades);
    assertTrue(trades.contains("\"ada_volume\":" + expectedAdaVolume), trades);
  }

  @Test
  void muesliAmmFixturesReachLocalPoolsPairsVolumesAndTradesWithoutMainnetRegistration() {
    MuesliSwapAmmFixtureSupport.Case c = MuesliSwapAmmFixtureSupport.testPoolSwap();
    DexRegistry localRegistry = new DexRegistry(List.of(new MuesliSwapAmm()));
    DexPoolTracker poolTracker =
        new DexPoolTracker(localRegistry, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
    DexTradeTracker tradeTracker =
        new DexTradeTracker(localRegistry, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
    for (IngestBlock b : List.of(c.beforeBlock(), c.afterBlock())) {
      poolTracker.apply(b);
      tradeTracker.apply(b);
    }
    DexApi api = new DexApi(poolTracker, tradeTracker);

    String pools = api.pools();
    assertTrue(pools.contains("\"dex\":\"MUESLISWAP_AMM\""), pools);
    assertTrue(pools.contains("\"pool_id\":\"" + c.after().poolId() + "\""), pools);
    assertTrue(pools.contains("\"reserve_a\":" + c.after().coin()), pools);
    assertTrue(pools.contains("\"reserve_b\":" + c.after().poolTokenQuantity()), pools);
    assertTrue(pools.contains("\"fee_numerator\":30"), pools);

    String one = api.pool(c.after().poolId()).orElseThrow();
    assertTrue(one.contains("\"dex\":\"MUESLISWAP_AMM\""), one);
    assertTrue(one.contains("\"bid_fee_numerator\":30"), one);
    assertTrue(one.contains("\"ask_fee_numerator\":30"), one);

    String pairs = api.pairs();
    assertTrue(pairs.contains("\"pool_count\":1"), pairs);
    assertTrue(pairs.contains("\"reserve_a\":" + c.after().coin()), pairs);
    assertTrue(pairs.contains("\"reserve_b\":" + c.after().poolTokenQuantity()), pairs);

    String volumes = api.volumes();
    assertTrue(volumes.contains("\"trade_count\":1"), volumes);
    assertTrue(volumes.contains("\"ada_volume\":" + c.swap().expectedAmountIn()), volumes);

    String pairKey = tradeTracker.pairs().iterator().next();
    String trades = api.pairTrades(pairKey);
    assertTrue(trades.contains("\"dex\":\"MUESLISWAP_AMM\""), trades);
    assertTrue(trades.contains("\"amount_in\":" + c.swap().expectedAmountIn()), trades);
    assertTrue(trades.contains("\"amount_out\":" + c.swap().expectedAmountOut()), trades);
    assertTrue(trades.contains("\"tx_id\":\"" + c.swap().txId() + "\""), trades);

    DexPoolTracker defaultPools = new DexPoolTracker();
    DexTradeTracker defaultTrades = new DexTradeTracker();
    for (IngestBlock b : List.of(c.beforeBlock(), c.afterBlock())) {
      defaultPools.apply(b);
      defaultTrades.apply(b);
    }
    DexApi defaultApi = new DexApi(defaultPools, defaultTrades);
    assertTrue(defaultApi.pools().equals("[]"), "default mainnet registry does not expose Muesli");
    assertTrue(defaultApi.volumes().equals("[]"), "default mainnet registry emits no Muesli volume");
  }

  @Test
  void spectrumLegacyFixtureReachesLocalPoolsAndPairsWithoutPublicRegistration() {
    SpectrumLegacyCfmmFixtureSupport.PoolFixture c =
        SpectrumLegacyCfmmFixtureSupport.legacyCfmmV1();
    DexRegistry localRegistry = SpectrumLegacyCfmmFixtureSupport.localRegistry();
    DexPoolTracker poolTracker =
        new DexPoolTracker(localRegistry, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
    DexTradeTracker tradeTracker =
        new DexTradeTracker(localRegistry, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);

    IngestBlock block = c.block(0x75, 0x75);
    poolTracker.apply(block);
    tradeTracker.apply(block);

    DexApi api = new DexApi(poolTracker, tradeTracker);
    String pools = api.pools();
    assertTrue(pools.contains("\"dex\":\"SPECTRUM_LEGACY_CFMM\""), pools);
    assertTrue(pools.contains("\"pool_id\":\"" + c.poolId() + "\""), pools);
    assertTrue(pools.contains("\"reserve_a\":" + c.coin()), pools);
    assertTrue(pools.contains("\"reserve_b\":" + c.assetYQuantity()), pools);
    assertTrue(pools.contains("\"fee_numerator\":3"), pools);
    assertTrue(pools.contains("\"fee_denominator\":1000"), pools);

    String one = api.pool(c.poolId()).orElseThrow();
    assertTrue(one.contains("\"dex\":\"SPECTRUM_LEGACY_CFMM\""), one);
    assertTrue(one.contains("\"bid_fee_numerator\":3"), one);
    assertTrue(one.contains("\"ask_fee_numerator\":3"), one);

    String pairs = api.pairs();
    assertTrue(pairs.contains("\"pool_count\":1"), pairs);
    assertTrue(pairs.contains("\"reserve_a\":" + c.coin()), pairs);
    assertTrue(pairs.contains("\"reserve_b\":" + c.assetYQuantity()), pairs);
    assertTrue(api.volumes().equals("[]"), "one local pool sighting emits no trade volume");

    DexPoolTracker defaultPools = new DexPoolTracker();
    defaultPools.apply(block);
    assertTrue(new DexApi(defaultPools).pools().equals("[]"), "mainnet registry stays silent");
  }

  @Test
  void splashCurrentFixturesReachLocalPoolsAndPairsWithoutPublicRegistration() {
    List<SpectrumLegacyCfmmFixtureSupport.PoolFixture> fixtures =
        List.of(
            SpectrumLegacyCfmmFixtureSupport.cfmmV5(),
            SpectrumLegacyCfmmFixtureSupport.cfmmV6());
    DexRegistry localRegistry = SpectrumLegacyCfmmFixtureSupport.splashCurrentLocalRegistry();
    DexPoolTracker poolTracker =
        new DexPoolTracker(localRegistry, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
    DexTradeTracker tradeTracker =
        new DexTradeTracker(localRegistry, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);

    for (int i = 0; i < fixtures.size(); i++) {
      IngestBlock block = fixtures.get(i).block(0x78 + i, 0x78 + i);
      poolTracker.apply(block);
      tradeTracker.apply(block);
    }

    DexApi api = new DexApi(poolTracker, tradeTracker);
    String pools = api.pools();
    String pairs = api.pairs();
    for (SpectrumLegacyCfmmFixtureSupport.PoolFixture c : fixtures) {
      assertTrue(pools.contains("\"dex\":\"SPLASH_CURRENT_CFMM\""), pools);
      assertTrue(pools.contains("\"pool_id\":\"" + c.poolId() + "\""), pools);
      assertTrue(pools.contains("\"reserve_a\":" + c.coin()), pools);
      assertTrue(pools.contains("\"reserve_b\":" + c.assetYQuantity()), pools);
      assertTrue(pools.contains("\"fee_numerator\":" + (100_000 - c.apiPoolFeeNumX())), pools);
      assertTrue(pools.contains("\"fee_denominator\":100000"), pools);

      String one = api.pool(c.poolId()).orElseThrow();
      assertTrue(one.contains("\"dex\":\"SPLASH_CURRENT_CFMM\""), one);
      assertTrue(one.contains("\"bid_fee_numerator\":" + (100_000 - c.apiPoolFeeNumX())), one);
      assertTrue(one.contains("\"ask_fee_numerator\":" + (100_000 - c.apiPoolFeeNumX())), one);

      assertTrue(pairs.contains("\"reserve_a\":" + c.coin()), pairs);
      assertTrue(pairs.contains("\"reserve_b\":" + c.assetYQuantity()), pairs);
    }
    assertTrue(api.volumes().equals("[]"), "local current CFMM pool sightings emit no trade volume");

    DexPoolTracker defaultPools = new DexPoolTracker();
    for (int i = 0; i < fixtures.size(); i++) {
      defaultPools.apply(fixtures.get(i).block(0x7A + i, 0x7A + i));
    }
    assertTrue(
        new DexApi(defaultPools).pools().equals("[]"),
        "mainnet registry stays silent for current CFMM");
  }

  @Test
  void splashWeightedFixtureReachesLocalPoolsAndPairsWithoutPublicRegistration() {
    SpectrumLegacyCfmmFixtureSupport.PoolFixture c =
        SpectrumLegacyCfmmFixtureSupport.weightedV2();
    DexRegistry localRegistry = SpectrumLegacyCfmmFixtureSupport.splashWeightedLocalRegistry();
    DexPoolTracker poolTracker =
        new DexPoolTracker(localRegistry, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
    DexTradeTracker tradeTracker =
        new DexTradeTracker(localRegistry, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);

    IngestBlock block = c.block(0x7E, 0x7E);
    poolTracker.apply(block);
    tradeTracker.apply(block);

    DexApi api = new DexApi(poolTracker, tradeTracker);
    String pools = api.pools();
    assertTrue(pools.contains("\"dex\":\"SPLASH_WEIGHTED_V2\""), pools);
    assertTrue(pools.contains("\"pool_id\":\"" + c.poolId() + "\""), pools);
    assertTrue(pools.contains("\"reserve_a\":" + c.coin()), pools);
    assertTrue(pools.contains("\"reserve_b\":" + c.assetYQuantity()), pools);
    assertTrue(pools.contains("\"fee_numerator\":" + (100_000 - c.apiPoolFeeNumX())), pools);
    assertTrue(pools.contains("\"fee_denominator\":100000"), pools);

    String one = api.pool(c.poolId()).orElseThrow();
    assertTrue(one.contains("\"dex\":\"SPLASH_WEIGHTED_V2\""), one);
    assertTrue(one.contains("\"bid_fee_numerator\":" + (100_000 - c.apiPoolFeeNumX())), one);
    assertTrue(one.contains("\"ask_fee_numerator\":" + (100_000 - c.apiPoolFeeNumX())), one);

    String pairs = api.pairs();
    assertTrue(pairs.contains("\"pool_count\":1"), pairs);
    assertTrue(pairs.contains("\"reserve_a\":" + c.coin()), pairs);
    assertTrue(pairs.contains("\"reserve_b\":" + c.assetYQuantity()), pairs);
    assertTrue(api.volumes().equals("[]"), "one local weighted sighting emits no trade volume");

    DexPoolTracker defaultPools = new DexPoolTracker();
    defaultPools.apply(block);
    assertTrue(
        new DexApi(defaultPools).pools().equals("[]"), "mainnet registry stays silent for weighted");
  }
}
