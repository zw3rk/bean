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

import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** Local-only Splash current CFMM datum parsing for pinned v5/v6 fixtures. */
final class SplashCfmmDatumDecoderTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final SplashCfmmDatumDecoder DECODER = new SplashCfmmDatumDecoder();

  @Test
  void decodesPinnedCfmmV5DatumFields() {
    PoolFixture fixture = loadPool("/dex/splash-spectrum/cfmm-v5/pool-a866.properties");

    SplashCfmmDatumDecoder.SplashCfmmDatum datum =
        DECODER.decode(fixture.inlineDatum()).orElseThrow();

    assertEquals("v5", datum.version());
    assertEquals(fixture.poolNft(), datum.poolNft().asset().orElseThrow());
    assertTrue(datum.assetX().isAda());
    assertEquals(fixture.assetY(), datum.assetY().asset().orElseThrow());
    assertEquals(fixture.lqToken(), datum.lqToken().asset().orElseThrow());
    assertEquals(BigInteger.valueOf(fixture.apiPoolFeeNumX()), datum.poolFeeNumerator());
    assertEquals(BigInteger.valueOf(fixture.apiTreasuryFee()), datum.treasuryFee());
    assertEquals(BigInteger.valueOf(fixture.apiTreasuryX()), datum.treasuryX());
    assertEquals(BigInteger.valueOf(fixture.apiTreasuryY()), datum.treasuryY());
    assertEquals(BigInteger.ZERO, datum.royaltyFee());
    assertEquals(BigInteger.ZERO, datum.royaltyX());
    assertEquals(BigInteger.ZERO, datum.royaltyY());
    assertEquals(BigInteger.ZERO, datum.royaltyNonce());
    assertEquals(BigInteger.ZERO, datum.poolLqBound());
    assertArrayEquals(fixture.expectedStakingCredential(), datum.stakingCredential());
    assertArrayEquals(fixture.expectedTailBytes(), datum.tailBytes());
    assertArrayEquals(new byte[0], datum.royaltyPk());
  }

  @Test
  void decodesPinnedCfmmV6DatumFields() {
    PoolFixture fixture = loadPool("/dex/splash-spectrum/cfmm-v6/pool-89bb.properties");

    SplashCfmmDatumDecoder.SplashCfmmDatum datum =
        DECODER.decode(fixture.inlineDatum()).orElseThrow();

    assertEquals("v6", datum.version());
    assertEquals(fixture.poolNft(), datum.poolNft().asset().orElseThrow());
    assertTrue(datum.assetX().isAda());
    assertEquals(fixture.assetY(), datum.assetY().asset().orElseThrow());
    assertEquals(fixture.lqToken(), datum.lqToken().asset().orElseThrow());
    assertEquals(BigInteger.valueOf(fixture.apiPoolFeeNumX()), datum.poolFeeNumerator());
    assertEquals(BigInteger.valueOf(fixture.apiTreasuryFee()), datum.treasuryFee());
    assertEquals(BigInteger.valueOf(fixture.apiTreasuryX()), datum.treasuryX());
    assertEquals(BigInteger.valueOf(fixture.apiTreasuryY()), datum.treasuryY());
    assertEquals(BigInteger.valueOf(fixture.apiRoyaltyFee()), datum.royaltyFee());
    assertEquals(BigInteger.valueOf(fixture.apiRoyaltyX()), datum.royaltyX());
    assertEquals(BigInteger.valueOf(fixture.apiRoyaltyY()), datum.royaltyY());
    assertEquals(BigInteger.valueOf(fixture.apiRoyaltyNonce()), datum.royaltyNonce());
    assertEquals(BigInteger.ZERO, datum.poolLqBound());
    assertArrayEquals(fixture.expectedStakingCredential(), datum.stakingCredential());
    assertArrayEquals(fixture.expectedTailBytes(), datum.tailBytes());
    assertArrayEquals(fixture.apiRoyaltyPk(), datum.royaltyPk());
  }

  @Test
  void rejectsLegacyCfmmV1WeightedV2AndMalformedDatums() {
    for (String resource :
        List.of(
            "/dex/splash-spectrum/cfmm-v1/pool-e022.properties",
            "/dex/splash-spectrum/weighted-v2/pool-2435.properties")) {
      assertTrue(DECODER.decode(loadPool(resource).inlineDatum()).isEmpty(), resource);
    }

    assertTrue(DECODER.decode(null).isEmpty());
    assertTrue(DECODER.decode(new byte[] {0x01, 0x02}).isEmpty());
  }

  @Test
  void localDatumParsingDoesNotRegisterSplashOrSpectrumCoverage() {
    for (String resource :
        List.of(
            "/dex/splash-spectrum/cfmm-v5/pool-a866.properties",
            "/dex/splash-spectrum/cfmm-v6/pool-89bb.properties")) {
      PoolFixture fixture = loadPool(resource);

      assertFalse(fixture.decoderRegistered(), resource);
      assertFalse(fixture.publicCoverageVerified(), resource);
      assertTrue(DexRegistry.mainnet().poolDexOf(fixture.value()).isEmpty(), resource);
      assertFalse(
          DexRegistry.mainnet().defs().stream()
              .anyMatch(
                  d -> {
                    String name = d.displayName().toLowerCase();
                    return name.contains("splash") || name.contains("spectrum");
                  }),
          resource);
    }
  }

  private static PoolFixture loadPool(String resource) {
    Properties p = loadProperties(resource);
    return new PoolFixture(
        hex(p, "inline_datum"),
        asset(p, "pool_nft"),
        asset(p, "asset_y"),
        asset(p, "lq_token"),
        Long.parseLong(required(p, "api_pool_fee_num_x")),
        Long.parseLong(required(p, "api_treasury_fee")),
        Long.parseLong(required(p, "api_treasury_x")),
        Long.parseLong(required(p, "api_treasury_y")),
        Long.parseLong(p.getProperty("api_royalty_fee", "0").trim()),
        Long.parseLong(p.getProperty("api_royalty_x", "0").trim()),
        Long.parseLong(p.getProperty("api_royalty_y", "0").trim()),
        Long.parseLong(p.getProperty("api_royalty_nonce", "0").trim()),
        optionalHex(p, "api_royalty_pk"),
        optionalHex(p, "expected_staking_credential"),
        optionalHex(p, "expected_tail_bytes"),
        Boolean.parseBoolean(required(p, "decoder_registered")),
        Boolean.parseBoolean(required(p, "public_coverage_verified")));
  }

  private static Properties loadProperties(String resource) {
    Properties p = new Properties();
    try (InputStream in = SplashCfmmDatumDecoderTest.class.getResourceAsStream(resource)) {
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
      AssetId poolNft,
      AssetId assetY,
      AssetId lqToken,
      long apiPoolFeeNumX,
      long apiTreasuryFee,
      long apiTreasuryX,
      long apiTreasuryY,
      long apiRoyaltyFee,
      long apiRoyaltyX,
      long apiRoyaltyY,
      long apiRoyaltyNonce,
      byte[] apiRoyaltyPk,
      byte[] expectedStakingCredential,
      byte[] expectedTailBytes,
      boolean decoderRegistered,
      boolean publicCoverageVerified) {
    PoolFixture {
      inlineDatum = inlineDatum.clone();
      apiRoyaltyPk = apiRoyaltyPk.clone();
      expectedStakingCredential = expectedStakingCredential.clone();
      expectedTailBytes = expectedTailBytes.clone();
    }

    @Override
    public byte[] inlineDatum() {
      return inlineDatum.clone();
    }

    @Override
    public byte[] apiRoyaltyPk() {
      return apiRoyaltyPk.clone();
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
          java.util.Map.of(
              poolNft, BigInteger.ONE, assetY, BigInteger.ONE, lqToken, BigInteger.ONE));
    }
  }
}
