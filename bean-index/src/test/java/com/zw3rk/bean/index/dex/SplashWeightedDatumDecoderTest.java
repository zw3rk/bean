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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** Local-only Splash weighted datum parsing for the pinned v2 fixture. */
final class SplashWeightedDatumDecoderTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final String WEIGHTED_V2_POOL =
      "/dex/splash-spectrum/weighted-v2/pool-2435.properties";
  private static final SplashWeightedDatumDecoder DECODER = new SplashWeightedDatumDecoder();

  @Test
  void decodesPinnedWeightedV2DatumFields() {
    PoolFixture fixture = loadPool(WEIGHTED_V2_POOL);

    SplashWeightedDatumDecoder.SplashWeightedDatum datum =
        DECODER.decode(fixture.inlineDatum()).orElseThrow();

    assertEquals("weighted", fixture.apiPoolType());
    assertEquals("v2", fixture.apiVersion());
    assertEquals("v2", datum.version());
    assertEquals(fixture.poolNft(), datum.poolNft().asset().orElseThrow());
    assertTrue(datum.assetX().isAda());
    assertEquals(fixture.assetY(), datum.assetY().asset().orElseThrow());
    assertEquals(fixture.lqToken(), datum.lqToken().asset().orElseThrow());
    assertEquals(BigInteger.valueOf(fixture.apiXWeight()), datum.xWeight());
    assertEquals(BigInteger.valueOf(fixture.apiYWeight()), datum.yWeight());
    assertEquals(BigInteger.valueOf(fixture.apiPoolFeeNumX()), datum.poolFeeNumerator());
    assertEquals(BigInteger.valueOf(100_000), datum.poolFeeDenominator());
    assertEquals(fixture.apiPoolFeeNumX(), fixture.apiPoolFeeNumY());
    assertEquals(BigInteger.valueOf(fixture.apiTreasuryFee()), datum.treasuryFee());
    assertEquals(BigInteger.valueOf(fixture.apiTreasuryX()), datum.treasuryX());
    assertEquals(BigInteger.valueOf(fixture.apiTreasuryY()), datum.treasuryY());
    assertArrayEquals(fixture.expectedStakingCredential(), datum.stakingCredential());
    assertArrayEquals(fixture.expectedTailBytes(), datum.tailBytes());
  }

  @Test
  void returnedByteArraysAreDefensiveCopies() {
    PoolFixture fixture = loadPool(WEIGHTED_V2_POOL);
    SplashWeightedDatumDecoder.SplashWeightedDatum datum =
        DECODER.decode(fixture.inlineDatum()).orElseThrow();

    byte[] stakingCredential = datum.stakingCredential();
    byte[] tailBytes = datum.tailBytes();
    stakingCredential[0] ^= 1;
    tailBytes[0] ^= 1;

    assertArrayEquals(fixture.expectedStakingCredential(), datum.stakingCredential());
    assertArrayEquals(fixture.expectedTailBytes(), datum.tailBytes());
  }

  @Test
  void rejectsCfmmAndMalformedDatums() {
    for (String resource :
        List.of(
            "/dex/splash-spectrum/cfmm-v1/pool-e022.properties",
            "/dex/splash-spectrum/cfmm-v5/pool-a866.properties",
            "/dex/splash-spectrum/cfmm-v6/pool-89bb.properties")) {
      assertTrue(DECODER.decode(inlineDatum(resource)).isEmpty(), resource);
    }

    assertTrue(DECODER.decode(null).isEmpty());
    assertTrue(DECODER.decode(new byte[] {0x01, 0x02}).isEmpty());
  }

  @Test
  void localDatumParsingDoesNotRegisterSplashOrSpectrumCoverage() {
    PoolFixture fixture = loadPool(WEIGHTED_V2_POOL);

    assertFalse(fixture.decoderRegistered());
    assertFalse(fixture.publicCoverageVerified());
    assertTrue(DexRegistry.mainnet().poolDexOf(fixture.value()).isEmpty());
    assertTrue(new SplashCfmmDatumDecoder().decode(fixture.inlineDatum()).isEmpty());
    assertFalse(
        DexRegistry.mainnet().defs().stream()
            .anyMatch(
                d -> {
                  String name = d.displayName().toLowerCase();
                  return name.contains("splash") || name.contains("spectrum");
                }));
  }

  private static PoolFixture loadPool(String resource) {
    Properties p = loadProperties(resource);
    return new PoolFixture(
        hex(p, "inline_datum"),
        required(p, "api_pool_type"),
        required(p, "api_version"),
        Long.parseLong(required(p, "api_x_weight")),
        Long.parseLong(required(p, "api_y_weight")),
        Long.parseLong(required(p, "api_pool_fee_num_x")),
        Long.parseLong(required(p, "api_pool_fee_num_y")),
        Long.parseLong(required(p, "api_treasury_fee")),
        Long.parseLong(required(p, "api_treasury_x")),
        Long.parseLong(required(p, "api_treasury_y")),
        asset(p, "pool_nft"),
        asset(p, "asset_y"),
        asset(p, "lq_token"),
        optionalHex(p, "expected_staking_credential"),
        optionalHex(p, "expected_tail_bytes"),
        Boolean.parseBoolean(required(p, "decoder_registered")),
        Boolean.parseBoolean(required(p, "public_coverage_verified")));
  }

  private static byte[] inlineDatum(String resource) {
    return hex(loadProperties(resource), "inline_datum");
  }

  private static Properties loadProperties(String resource) {
    Properties p = new Properties();
    try (InputStream in = SplashWeightedDatumDecoderTest.class.getResourceAsStream(resource)) {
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

  private static byte[] hex(Properties p, String key) {
    return HEX.parseHex(required(p, key));
  }

  private static byte[] optionalHex(Properties p, String key) {
    String value = p.getProperty(key, "").trim();
    return value.isEmpty() ? new byte[0] : HEX.parseHex(value);
  }

  private static String required(Properties p, String key) {
    String value = p.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("missing " + key);
    }
    return value.trim();
  }

  private record PoolFixture(
      byte[] inlineDatum,
      String apiPoolType,
      String apiVersion,
      long apiXWeight,
      long apiYWeight,
      long apiPoolFeeNumX,
      long apiPoolFeeNumY,
      long apiTreasuryFee,
      long apiTreasuryX,
      long apiTreasuryY,
      AssetId poolNft,
      AssetId assetY,
      AssetId lqToken,
      byte[] expectedStakingCredential,
      byte[] expectedTailBytes,
      boolean decoderRegistered,
      boolean publicCoverageVerified) {
    PoolFixture {
      inlineDatum = inlineDatum.clone();
      expectedStakingCredential = expectedStakingCredential.clone();
      expectedTailBytes = expectedTailBytes.clone();
    }

    @Override
    public byte[] inlineDatum() {
      return inlineDatum.clone();
    }

    @Override
    public byte[] expectedStakingCredential() {
      return expectedStakingCredential.clone();
    }

    @Override
    public byte[] expectedTailBytes() {
      return expectedTailBytes.clone();
    }

    MultiAsset value() {
      return new MultiAsset(
          Map.of(poolNft, BigInteger.ONE, assetY, BigInteger.ONE, lqToken, BigInteger.ONE));
    }
  }
}
