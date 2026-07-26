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
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * The DEX pool golden-vector harness (ADR-0028, P2.T2.4 / rule 3): each vector is a pool UTxO
 * (value + coin + inline datum) with its expected decode, run through the relevant {@link
 * DexRegistry}. This is the extensible table — <b>append real on-chain captures here</b> (see {@code
 * lode/research/dex/differential-harness.md} for the capture + the gated differential-vs-oracle
 * procedure the operator runs live). Public vectors use {@link DexRegistry#mainnet()} so registry
 * drift is caught by the same fixtures as the decoder.
 * The seed vectors below are <em>schema-derived</em> (built to the documented Minswap layouts),
 * exercising the V1 (constant-fee, ADA pair) and V2 (fee-from-datum) paths end-to-end through
 * registry identification + reserve/fee decode.
 */
final class DexGoldenVectorsTest {

  private static final byte[] TOKEN = tokenPolicy();

  private static byte[] tokenPolicy() {
    byte[] p = new byte[28];
    p[0] = (byte) 0xCC;
    return p;
  }

  /**
   * A pool golden vector: a UTxO + its expected decode. Real captures append rows of this shape.
   */
  private record Vector(
      String name,
      MultiAsset value,
      long coin,
      byte[] inlineDatum,
      Dex expectedDex,
      String expectedPoolId,
      BigInteger expectedReserveA,
      BigInteger expectedReserveB,
      int expectedFeeNumerator,
      int expectedFeeDenominator) {}

  private record LocalPoolVector(
      String name,
      DexRegistry registry,
      SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture,
      Dex expectedDex,
      int expectedFeeDenominator) {}

  private static AssetId asset(byte[] policy, String name) {
    return new AssetId(policy, name.getBytes(UTF_8));
  }

  private static AssetId asset(byte[] policy, byte[] name) {
    return new AssetId(policy, name);
  }

  private static final List<Vector> VECTORS =
      List.of(
          // Minswap V1, ADA/MIN: NFT name = pool id; reserves from value+coin; fee 3/1000.
          new Vector(
              "minswap-v1-ada-min",
              new MultiAsset(
                  Map.of(
                      asset(MinswapV1.POOL_NFT_POLICY, HexFormat.of().parseHex("abcd")),
                          BigInteger.ONE,
                      asset(MinswapV1.LP_POLICY, HexFormat.of().parseHex("abcd")),
                          BigInteger.valueOf(123),
                      asset(TOKEN, "MIN"), BigInteger.valueOf(5_000_000))),
              10_000_000L,
              null,
              Dex.MINSWAP_V1,
              "abcd",
              BigInteger.valueOf(10_000_000),
              BigInteger.valueOf(5_000_000),
              3,
              1000),
          // Minswap V2, ADA/SNEK: MSP marks the pool, LP name = pool id; fee from datum field 6 =
          // 25.
          new Vector(
              "minswap-v2-ada-snek",
              new MultiAsset(
                  Map.of(
                      asset(MinswapV2.AUTHEN_POLICY, MinswapV2.MSP), BigInteger.ONE,
                      asset(MinswapV2.AUTHEN_POLICY, HexFormat.of().parseHex("beef")),
                          BigInteger.valueOf(100),
                      asset(TOKEN, "SNEK"), BigInteger.valueOf(7_000_000))),
              20_000_000L,
              HexFormat.of().parseHex("d8798a0000000000001819000000"), // Constr0[..,field6=25,..]
              Dex.MINSWAP_V2,
              "beef",
              BigInteger.valueOf(20_000_000),
              BigInteger.valueOf(7_000_000),
              25,
              10_000));

  @TestFactory
  java.util.stream.Stream<DynamicTest> goldenPoolVectors() {
    DexRegistry registry = DexRegistry.mainnet();
    return VECTORS.stream()
        .map(
            v ->
                DynamicTest.dynamicTest(
                    v.name(),
                    () -> {
                      DexDef def = registry.poolDexOf(v.value()).orElseThrow();
                      assertEquals(v.expectedDex(), def.dex(), "identified DEX");
                      PoolState p =
                          def.decodePool(v.value(), v.coin(), v.inlineDatum(), 1, 1, "golden")
                              .orElseThrow();
                      assertEquals(v.expectedPoolId(), p.poolId(), "pool id");
                      assertEquals(v.expectedReserveA(), p.reserveA(), "reserve A");
                      assertEquals(v.expectedReserveB(), p.reserveB(), "reserve B");
                      assertEquals(v.expectedFeeNumerator(), p.feeNumerator(), "fee numerator");
                      assertEquals(
                          v.expectedFeeDenominator(), p.feeDenominator(), "fee denominator");
                      // ADA must be one side of these pairs.
                      assertEquals(Optional.empty(), p.assetA(), "ADA is side A for an ADA pair");
                    }));
  }

  @TestFactory
  java.util.stream.Stream<DynamicTest> sundaePoolVectors() {
    DexRegistry registry = DexRegistry.mainnet();
    return SundaeSwapV3FixtureSupport.scoopCases().stream()
        .map(
            c ->
                DynamicTest.dynamicTest(
                    "sundae-v3-" + c.pool().poolId(),
                    () -> assertSundaePoolVector(registry, c)));
  }

  @TestFactory
  Stream<DynamicTest> splashSpectrumLocalPoolVectors() {
    return splashSpectrumLocalPoolCases()
        .map(
            v ->
                DynamicTest.dynamicTest(
                    v.name(),
                    () -> {
                      assertSplashSpectrumLocalPoolVector(v);
                      assertSplashSpectrumMainnetRegistryStaysSilent(v);
                    }));
  }

  @Test
  void wingRidersV2LiveAdaWrtPoolVector() {
    Properties p = loadProperties("/dex/wingriders-v2/pools/constant-product-ada-wrt-8c09.properties");
    Optional<AssetId> assetB = assetRef(p, "asset_b");
    Map<AssetId, BigInteger> quantities = new LinkedHashMap<>();
    quantities.put(asset(p, "validity_token"), BigInteger.ONE);
    quantities.put(asset(p, "lp_token"), BigInteger.ONE);
    quantities.put(assetB.orElseThrow(), bigInt(p, "asset_b_quantity"));
    MultiAsset value = new MultiAsset(quantities);

    DexDef def = DexRegistry.mainnet().poolDexOf(value).orElseThrow();
    PoolState pool =
        def.decodePool(
                value,
                longValue(p, "coin"),
                hex(p, "inline_datum"),
                scriptAddress(HexFormat.of().parseHex(WingRidersV2.POOL_CRED_HEX)),
                0,
                longValue(p, "block_no"),
                required(p, "tx_id"))
            .orElseThrow();

    assertEquals(Dex.WINGRIDERS_V2, def.dex());
    assertEquals(required(p, "lp_token_name"), pool.poolId());
    assertEquals(Optional.empty(), pool.assetA());
    assertEquals(bigInt(p, "expected_reserve_a"), pool.reserveA());
    assertEquals(assetB, pool.assetB());
    assertEquals(bigInt(p, "expected_reserve_b"), pool.reserveB());
    assertEquals(35, pool.feeNumerator());
    assertEquals(10_000, pool.feeDenominator());
  }

  private static void assertSundaePoolVector(DexRegistry registry, SundaeSwapV3FixtureSupport.Case c) {
    Match m = c.pool().match();
    DexDef def = registry.poolDexOf(m.assets()).orElseThrow();
    assertEquals(Dex.SUNDAESWAP_V3, def.dex(), "identified DEX");
    PoolState p =
        def.decodePool(
                m.assets(),
                m.coin(),
                m.datum().inline(),
                m.address(),
                m.createdAt().slot(),
                1,
                "golden-sundae")
            .orElseThrow();

    assertEquals(c.pool().poolId(), p.poolId(), "pool id");
    assertEquals(c.pool().assetA(), p.assetA(), "asset A");
    assertEquals(c.pool().expectedReserveA(), p.reserveA(), "reserve A");
    assertEquals(c.pool().assetB(), p.assetB(), "asset B");
    assertEquals(c.pool().expectedReserveB(), p.reserveB(), "reserve B");
    assertEquals(c.pool().bidFee(), p.bidFeeNumerator(), "bid fee numerator");
    assertEquals(c.pool().askFee(), p.askFeeNumerator(), "ask fee numerator");
    if (c.pool().bidFee() == c.pool().askFee()) {
      assertEquals(c.pool().bidFee(), p.feeNumerator(), "fee numerator");
    } else {
      assertTrue(p.hasDirectionalFees(), "fixture carries directional fees");
    }
    assertEquals(10_000, p.feeDenominator(), "fee denominator");
  }

  private static Stream<LocalPoolVector> splashSpectrumLocalPoolCases() {
    return Stream.of(
        new LocalPoolVector(
            "splash-spectrum-legacy-cfmm-v1",
            SpectrumLegacyCfmmFixtureSupport.localRegistry(),
            SpectrumLegacyCfmmFixtureSupport.legacyCfmmV1(),
            Dex.SPECTRUM_LEGACY_CFMM,
            1000),
        new LocalPoolVector(
            "splash-spectrum-current-cfmm-v5",
            SpectrumLegacyCfmmFixtureSupport.splashCurrentLocalRegistry(),
            SpectrumLegacyCfmmFixtureSupport.cfmmV5(),
            Dex.SPLASH_CURRENT_CFMM,
            100_000),
        new LocalPoolVector(
            "splash-spectrum-current-cfmm-v6",
            SpectrumLegacyCfmmFixtureSupport.splashCurrentLocalRegistry(),
            SpectrumLegacyCfmmFixtureSupport.cfmmV6(),
            Dex.SPLASH_CURRENT_CFMM,
            100_000),
        new LocalPoolVector(
            "splash-spectrum-weighted-v2",
            SpectrumLegacyCfmmFixtureSupport.splashWeightedLocalRegistry(),
            SpectrumLegacyCfmmFixtureSupport.weightedV2(),
            Dex.SPLASH_WEIGHTED_V2,
            100_000));
  }

  private static void assertSplashSpectrumLocalPoolVector(LocalPoolVector v) {
    SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture = v.fixture();
    DexDef def = v.registry().poolDexOf(fixture.value()).orElseThrow();
    PoolState p =
        def.decodePool(
                fixture.value(),
                fixture.coin(),
                fixture.inlineDatum(),
                fixture.addressBytes(),
                0,
                fixture.blockNo(),
                fixture.txId())
            .orElseThrow();

    assertEquals(v.expectedDex(), def.dex(), "identified DEX");
    assertEquals(v.expectedDex(), p.dex(), "decoded DEX");
    assertEquals(fixture.poolId(), p.poolId(), "pool id");
    assertEquals(Optional.empty(), p.assetA(), "ADA is side A for " + fixture.surface());
    assertEquals(BigInteger.valueOf(fixture.coin()), p.reserveA(), "reserve A");
    assertEquals(fixture.assetY(), p.assetB().orElseThrow(), "asset B");
    assertEquals(fixture.assetYQuantity(), p.reserveB(), "reserve B");
    assertEquals(
        v.expectedFeeDenominator() - (int) fixture.apiPoolFeeNumX(),
        p.feeNumerator(),
        "fee numerator");
    assertEquals(v.expectedFeeDenominator(), p.feeDenominator(), "fee denominator");
    assertEquals(fixture.blockNo(), p.blockNo(), "block number");
    assertEquals(fixture.txId(), p.txId(), "transaction id");
  }

  private static void assertSplashSpectrumMainnetRegistryStaysSilent(LocalPoolVector v) {
    assertTrue(
        DexRegistry.mainnet().poolDexOf(v.fixture().value()).isEmpty(),
        v.name() + " must not claim public coverage through the default registry");
    assertTrue(
        DexRegistry.mainnet().defs().stream().noneMatch(d -> d.dex() == v.expectedDex()),
        v.expectedDex() + " must stay absent from the default mainnet registry");
  }

  private static Properties loadProperties(String resource) {
    Properties p = new Properties();
    try (InputStream in = DexGoldenVectorsTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + resource, e);
    }
    return p;
  }

  private static Optional<AssetId> assetRef(Properties p, String prefix) {
    String policy = p.getProperty(prefix + "_policy", "").trim();
    String name = p.getProperty(prefix + "_name", "").trim();
    if (policy.isEmpty() && name.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(asset(policy, name));
  }

  private static AssetId asset(Properties p, String prefix) {
    return asset(required(p, prefix + "_policy"), required(p, prefix + "_name"));
  }

  private static AssetId asset(String policyHex, String nameHex) {
    return asset(HexFormat.of().parseHex(policyHex), HexFormat.of().parseHex(nameHex));
  }

  private static byte[] hex(Properties p, String key) {
    return HexFormat.of().parseHex(required(p, key));
  }

  private static long longValue(Properties p, String key) {
    return Long.parseLong(required(p, key));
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

  private static byte[] scriptAddress(byte[] paymentCredential) {
    byte[] address = new byte[57];
    address[0] = 0x31;
    System.arraycopy(paymentCredential, 0, address, 1, paymentCredential.length);
    for (int i = 29; i < address.length; i++) {
      address[i] = 0x07;
    }
    return address;
  }
}
