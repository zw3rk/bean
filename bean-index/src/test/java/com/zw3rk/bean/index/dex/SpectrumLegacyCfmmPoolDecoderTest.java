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

import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.index.cnt.Bech32;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** Spectrum legacy CFMM v1 local pool decoder against a pinned live fixture. */
final class SpectrumLegacyCfmmPoolDecoderTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final SpectrumLegacyCfmm DEF = new SpectrumLegacyCfmm();
  private static final BigInteger NEGATIVE = BigInteger.valueOf(-1);
  private static final PoolFixture POOL =
      loadPool("/dex/splash-spectrum/cfmm-v1/pool-e022.properties");

  @Test
  void liveCfmmV1PoolDecodesPoolIdFeeAndReserves() {
    PoolState p = decode(POOL);

    assertEquals(Dex.SPECTRUM_LEGACY_CFMM, p.dex());
    assertEquals(POOL.apiPoolId(), p.poolId());
    assertTrue(p.isAdaA(), "datum side A is ADA");
    assertEquals(BigInteger.valueOf(POOL.coin()), p.reserveA());
    assertEquals(POOL.assetY(), p.assetB().orElseThrow());
    assertEquals(POOL.assetYQuantity(), p.reserveB());
    assertEquals(3, p.feeNumerator(), "legacy keep numerator 997 means a 3/1000 fee");
    assertEquals(1000, p.feeDenominator());
    assertFalse(p.hasDirectionalFees());
    assertEquals(POOL.blockNo(), p.blockNo());
    assertEquals(POOL.txId(), p.txId());
  }

  @Test
  void localDecoderIdentifiesPoolButMainnetRegistryStaysSilent() {
    assertEquals(POOL.apiPoolId(), DEF.poolIdOf(POOL.value()).orElseThrow());
    assertTrue(DexRegistry.mainnet().poolDexOf(POOL.value()).isEmpty());
    assertTrue(
        DexRegistry.mainnet().defs().stream().noneMatch(d -> d.dex() == Dex.SPECTRUM_LEGACY_CFMM));
  }

  @Test
  void wrongAddressMalformedDatumMissingReserveAndExtraAssetReject() {
    byte[] wrongAddress = POOL.addressBytes();
    wrongAddress[1] ^= 1;

    Map<AssetId, BigInteger> missingReserve = new LinkedHashMap<>(POOL.value().quantities());
    missingReserve.remove(POOL.assetY());

    Map<AssetId, BigInteger> extraAsset = new LinkedHashMap<>(POOL.value().quantities());
    extraAsset.put(
        new AssetId(
            HEX.parseHex("11111111111111111111111111111111111111111111111111111111"),
            HEX.parseHex("58")),
        BigInteger.ONE);

    assertTrue(
        DEF.decodePool(
                POOL.value(),
                POOL.coin(),
                POOL.inlineDatum(),
                wrongAddress,
                POOL.slot(),
                POOL.blockNo(),
                POOL.txId())
            .isEmpty());
    assertTrue(
        DEF.decodePool(
                POOL.value(),
                POOL.coin(),
                new byte[] {1, 2},
                POOL.addressBytes(),
                POOL.slot(),
                POOL.blockNo(),
                POOL.txId())
            .isEmpty());
    assertTrue(
        DEF.decodePool(
                new MultiAsset(missingReserve),
                POOL.coin(),
                POOL.inlineDatum(),
                POOL.addressBytes(),
                POOL.slot(),
                POOL.blockNo(),
                POOL.txId())
            .isEmpty());
    assertTrue(
        DEF.decodePool(
                new MultiAsset(extraAsset),
                POOL.coin(),
                POOL.inlineDatum(),
                POOL.addressBytes(),
                POOL.slot(),
                POOL.blockNo(),
                POOL.txId())
            .isEmpty());
  }

  @Test
  void poolNftAndLiquidityTokenAreRequiredWithExpectedQuantities() {
    Map<AssetId, BigInteger> missingPoolNft = new LinkedHashMap<>(POOL.value().quantities());
    missingPoolNft.remove(POOL.poolNft());
    Map<AssetId, BigInteger> duplicatePoolNft = new LinkedHashMap<>(POOL.value().quantities());
    duplicatePoolNft.put(POOL.poolNft(), BigInteger.TWO);
    Map<AssetId, BigInteger> missingLq = new LinkedHashMap<>(POOL.value().quantities());
    missingLq.remove(POOL.lqToken());

    assertTrue(DEF.poolIdOf(new MultiAsset(missingPoolNft)).isEmpty());
    assertTrue(DEF.poolIdOf(new MultiAsset(duplicatePoolNft)).isEmpty());
    assertTrue(
        DEF.decodePool(
                new MultiAsset(missingLq),
                POOL.coin(),
                POOL.inlineDatum(),
                POOL.addressBytes(),
                POOL.slot(),
                POOL.blockNo(),
                POOL.txId())
            .isEmpty());
  }

  @Test
  void localCfmmV1RejectsNonPositiveBoundaryQuantities() {
    assertTrue(decodeWith(POOL.value(), 0L).isEmpty(), "zero ADA reserve must fail closed");

    for (BigInteger quantity : List.of(BigInteger.ZERO, NEGATIVE)) {
      Map<AssetId, BigInteger> tradedAssetReserve = mutableValue();
      tradedAssetReserve.put(POOL.assetY(), quantity);
      assertTrue(
          decodeWith(new MultiAsset(tradedAssetReserve), POOL.coin()).isEmpty(),
          "non-positive traded-asset reserve must fail closed: " + quantity);

      Map<AssetId, BigInteger> lqTokenQuantity = mutableValue();
      lqTokenQuantity.put(POOL.lqToken(), quantity);
      assertTrue(
          decodeWith(new MultiAsset(lqTokenQuantity), POOL.coin()).isEmpty(),
          "non-positive liquidity-token quantity must fail closed: " + quantity);

      Map<AssetId, BigInteger> poolNftQuantity = mutableValue();
      poolNftQuantity.put(POOL.poolNft(), quantity);
      MultiAsset value = new MultiAsset(poolNftQuantity);
      assertTrue(
          DEF.poolIdOf(value).isEmpty(),
          "non-positive pool-NFT quantity must not identify a pool: " + quantity);
      assertTrue(
          decodeWith(value, POOL.coin()).isEmpty(),
          "non-positive pool-NFT quantity must fail closed: " + quantity);
    }
  }

  @Test
  void localRegistryKeepsCurrentSplashPoolFamiliesOutOfLegacyCfmmDecoder() {
    DexRegistry localRegistry = SpectrumLegacyCfmmFixtureSupport.localRegistry();

    for (SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture :
        List.of(
            SpectrumLegacyCfmmFixtureSupport.cfmmV5(),
            SpectrumLegacyCfmmFixtureSupport.cfmmV6(),
            SpectrumLegacyCfmmFixtureSupport.weightedV2())) {
      DexCntEnricher.BlockDexRows rows =
          new DexCntEnricher(localRegistry).enrich(fixture.block(0x7A, 0x7A));

      assertTrue(rows.pools().isEmpty(), fixture.surface());
      assertTrue(rows.swaps().isEmpty(), fixture.surface());
    }
  }

  private static PoolState decode(PoolFixture fixture) {
    return DEF.decodePool(
            fixture.value(),
            fixture.coin(),
            fixture.inlineDatum(),
            fixture.addressBytes(),
            fixture.slot(),
            fixture.blockNo(),
            fixture.txId())
        .orElseThrow();
  }

  private static Optional<PoolState> decodeWith(MultiAsset value, long coin) {
    return DEF.decodePool(
        value,
        coin,
        POOL.inlineDatum(),
        POOL.addressBytes(),
        POOL.slot(),
        POOL.blockNo(),
        POOL.txId());
  }

  private static Map<AssetId, BigInteger> mutableValue() {
    return new LinkedHashMap<>(POOL.value().quantities());
  }

  private static PoolFixture loadPool(String resource) {
    Properties p = loadProperties(resource);
    return new PoolFixture(
        required(p, "tx_id"),
        required(p, "address"),
        Long.parseLong(required(p, "coin")),
        Long.parseLong(required(p, "block_no")),
        HEX.parseHex(required(p, "inline_datum")),
        required(p, "api_pool_id"),
        asset(p, "pool_nft"),
        bigInt(p, "pool_nft_quantity"),
        asset(p, "asset_y"),
        bigInt(p, "asset_y_quantity"),
        asset(p, "lq_token"),
        bigInt(p, "lq_token_quantity"));
  }

  private static Properties loadProperties(String resource) {
    Properties p = new Properties();
    try (InputStream in = SpectrumLegacyCfmmPoolDecoderTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + resource, e);
    }
    return p;
  }

  private static AssetId asset(Properties p, String prefix) {
    return new AssetId(
        HEX.parseHex(required(p, prefix + "_policy")), HEX.parseHex(required(p, prefix + "_name")));
  }

  private static BigInteger bigInt(Properties p, String key) {
    return new BigInteger(required(p, key));
  }

  private static String required(Properties p, String key) {
    String value = p.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("missing " + key);
    }
    return value.trim();
  }

  private record PoolFixture(
      String txId,
      String address,
      long coin,
      long blockNo,
      byte[] inlineDatum,
      String apiPoolId,
      AssetId poolNft,
      BigInteger poolNftQuantity,
      AssetId assetY,
      BigInteger assetYQuantity,
      AssetId lqToken,
      BigInteger lqTokenQuantity) {
    PoolFixture {
      inlineDatum = inlineDatum.clone();
    }

    @Override
    public byte[] inlineDatum() {
      return inlineDatum.clone();
    }

    MultiAsset value() {
      Map<AssetId, BigInteger> quantities = new LinkedHashMap<>();
      quantities.put(poolNft, poolNftQuantity);
      quantities.put(assetY, assetYQuantity);
      quantities.put(lqToken, lqTokenQuantity);
      return new MultiAsset(quantities);
    }

    byte[] addressBytes() {
      return Bech32.decode(address).data();
    }

    long slot() {
      return 0L;
    }
  }
}
