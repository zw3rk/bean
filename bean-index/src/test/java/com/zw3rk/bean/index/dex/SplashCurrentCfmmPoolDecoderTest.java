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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.http.DexApi;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Splash current CFMM v5/v6 local pool decoder against pinned live fixtures. */
final class SplashCurrentCfmmPoolDecoderTest {

  private static final SplashCurrentCfmm DEF = new SplashCurrentCfmm();

  @Test
  void liveCfmmV5AndV6PoolsDecodeGrossReservesAndFees() {
    for (SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture :
        List.of(
            SpectrumLegacyCfmmFixtureSupport.cfmmV5(),
            SpectrumLegacyCfmmFixtureSupport.cfmmV6())) {
      PoolState p = decode(fixture);

      assertEquals(Dex.SPLASH_CURRENT_CFMM, p.dex(), fixture.surface());
      assertEquals(fixture.poolId(), p.poolId(), fixture.surface());
      assertTrue(p.isAdaA(), "datum side X is ADA for " + fixture.surface());
      assertEquals(BigInteger.valueOf(fixture.coin()), p.reserveA(), fixture.surface());
      assertEquals(fixture.assetY(), p.assetB().orElseThrow(), fixture.surface());
      assertEquals(fixture.assetYQuantity(), p.reserveB(), fixture.surface());
      assertEquals(100_000 - fixture.apiPoolFeeNumX(), p.feeNumerator(), fixture.surface());
      assertEquals(100_000, p.feeDenominator(), fixture.surface());
      assertFalse(p.hasDirectionalFees(), fixture.surface());
      assertEquals(fixture.blockNo(), p.blockNo(), fixture.surface());
      assertEquals(fixture.txId(), p.txId(), fixture.surface());
    }
  }

  @Test
  void localDecoderIdentifiesFixturesButMainnetRegistryStaysSilent() {
    for (SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture :
        List.of(
            SpectrumLegacyCfmmFixtureSupport.cfmmV5(),
            SpectrumLegacyCfmmFixtureSupport.cfmmV6())) {
      assertEquals(fixture.poolId(), DEF.poolIdOf(fixture.value()).orElseThrow(), fixture.surface());
      assertTrue(DexRegistry.mainnet().poolDexOf(fixture.value()).isEmpty(), fixture.surface());
    }
    assertTrue(
        DexRegistry.mainnet().defs().stream()
            .noneMatch(d -> d.dex() == Dex.SPLASH_CURRENT_CFMM));
  }

  @Test
  void wrongAddressMalformedDatumMissingReserveAndExtraAssetReject() {
    SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture =
        SpectrumLegacyCfmmFixtureSupport.cfmmV5();
    byte[] wrongAddress = fixture.addressBytes();
    wrongAddress[1] ^= 1;

    Map<AssetId, BigInteger> missingReserve = new LinkedHashMap<>(fixture.value().quantities());
    missingReserve.remove(fixture.assetY());

    Map<AssetId, BigInteger> extraAsset = new LinkedHashMap<>(fixture.value().quantities());
    extraAsset.put(extraAsset(), BigInteger.ONE);

    assertTrue(
        DEF.decodePool(
                fixture.value(),
                fixture.coin(),
                fixture.inlineDatum(),
                wrongAddress,
                0,
                fixture.blockNo(),
                fixture.txId())
            .isEmpty());
    assertTrue(
        DEF.decodePool(
                fixture.value(),
                fixture.coin(),
                new byte[] {1, 2},
                fixture.addressBytes(),
                0,
                fixture.blockNo(),
                fixture.txId())
            .isEmpty());
    assertTrue(
        DEF.decodePool(
                new MultiAsset(missingReserve),
                fixture.coin(),
                fixture.inlineDatum(),
                fixture.addressBytes(),
                0,
                fixture.blockNo(),
                fixture.txId())
            .isEmpty());
    assertTrue(
        DEF.decodePool(
                new MultiAsset(extraAsset),
                fixture.coin(),
                fixture.inlineDatum(),
                fixture.addressBytes(),
                0,
                fixture.blockNo(),
                fixture.txId())
            .isEmpty());
  }

  @Test
  void poolNftAndLiquidityTokenAreRequired() {
    SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture =
        SpectrumLegacyCfmmFixtureSupport.cfmmV6();
    Map<AssetId, BigInteger> missingPoolNft = new LinkedHashMap<>(fixture.value().quantities());
    missingPoolNft.remove(fixture.poolNft());
    Map<AssetId, BigInteger> duplicatePoolNft = new LinkedHashMap<>(fixture.value().quantities());
    duplicatePoolNft.put(fixture.poolNft(), BigInteger.TWO);
    Map<AssetId, BigInteger> missingLq = new LinkedHashMap<>(fixture.value().quantities());
    missingLq.remove(fixture.lqToken());

    assertTrue(DEF.poolIdOf(new MultiAsset(missingPoolNft)).isEmpty());
    assertTrue(DEF.poolIdOf(new MultiAsset(duplicatePoolNft)).isEmpty());
    assertTrue(
        DEF.decodePool(
                new MultiAsset(missingLq),
                fixture.coin(),
                fixture.inlineDatum(),
                fixture.addressBytes(),
                0,
                fixture.blockNo(),
                fixture.txId())
            .isEmpty());
  }

  @Test
  void localRowsReachEnricherAndApiButReserveDeltaTradesStayDisabled() {
    SpectrumLegacyCfmmFixtureSupport.PoolFixture v5 = SpectrumLegacyCfmmFixtureSupport.cfmmV5();
    DexRegistry localRegistry = SpectrumLegacyCfmmFixtureSupport.splashCurrentLocalRegistry();
    DexCntEnricher enricher = new DexCntEnricher(localRegistry);

    DexCntEnricher.BlockDexRows rows = enricher.enrich(v5.block(0x70, 0x70));

    assertEquals(1, rows.pools().size());
    assertEquals(Dex.SPLASH_CURRENT_CFMM, rows.pools().getFirst().dex());
    assertTrue(rows.swaps().isEmpty());
    assertTrue(rows.orderBookFills().isEmpty());

    DexPoolTracker poolTracker =
        new DexPoolTracker(localRegistry, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
    DexTradeTracker tradeTracker =
        new DexTradeTracker(localRegistry, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
    poolTracker.apply(v5.block(0x71, 0x71));
    tradeTracker.apply(v5.block(0x71, 0x71));

    DexApi api = new DexApi(poolTracker, tradeTracker);
    String pools = api.pools();
    assertTrue(pools.contains("\"dex\":\"SPLASH_CURRENT_CFMM\""), pools);
    assertTrue(pools.contains("\"pool_id\":\"" + v5.poolId() + "\""), pools);
    assertTrue(pools.contains("\"fee_numerator\":" + (100_000 - v5.apiPoolFeeNumX())), pools);
    assertEquals("[]", api.volumes(), "current Splash CFMM local rows do not imply swap rows");

    SpectrumLegacyCfmmFixtureSupport.PoolFixture changed =
        v5.withBalances(v5.coin() + 10_000_000L, v5.assetYQuantity().subtract(BigInteger.TEN));
    DexCntEnricher.BlockDexRows secondRows = enricher.enrich(changed.block(0x72, 0x72));
    assertEquals(1, secondRows.pools().size());
    assertTrue(secondRows.swaps().isEmpty(), "reserve-delta trades are disabled for Splash current");
  }

  private static PoolState decode(SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture) {
    return DEF.decodePool(
            fixture.value(),
            fixture.coin(),
            fixture.inlineDatum(),
            fixture.addressBytes(),
            0,
            fixture.blockNo(),
            fixture.txId())
        .orElseThrow();
  }

  private static AssetId extraAsset() {
    byte[] policy = new byte[28];
    policy[0] = 0x11;
    return new AssetId(policy, new byte[] {0x58});
  }
}
