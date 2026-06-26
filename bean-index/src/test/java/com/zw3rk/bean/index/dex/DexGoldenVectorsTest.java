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

import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * The DEX pool golden-vector harness (ADR-0028, P2.T2.4 / rule 3): each vector is a pool UTxO
 * (value + coin + inline datum) with its expected decode, run through the relevant {@link
 * DexRegistry}. This is the extensible table — <b>append real on-chain captures here</b> (see {@code
 * lode/research/dex/differential-harness.md} for the capture + the gated differential-vs-oracle
 * procedure the operator runs live). Public vectors use {@link DexRegistry#mainnet()}; unregistered
 * protocol vectors use an explicit test registry and assert the public registry still excludes them.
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
  java.util.stream.Stream<DynamicTest> unregisteredSundaePoolVectors() {
    DexRegistry registry = new DexRegistry(List.of(new SundaeSwapV3()));
    return java.util.stream.Stream.of(
            SundaeSwapV3FixtureSupport.nightUsdm(), SundaeSwapV3FixtureSupport.nightUsda())
        .map(
            c ->
                DynamicTest.dynamicTest(
                    "sundae-v3-" + c.pool().poolId(),
                    () -> assertUnregisteredSundaePoolVector(registry, c)));
  }

  private static void assertUnregisteredSundaePoolVector(
      DexRegistry registry, SundaeSwapV3FixtureSupport.Case c) {
    Match m = c.pool().match();
    assertTrue(
        DexRegistry.mainnet().poolDexOf(m.assets()).isEmpty(),
        "Sundae vectors must not expose Sundae through the public registry before registration");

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
    assertEquals(c.pool().bidFee(), c.pool().askFee(), "fixture stays inside symmetric-fee gate");
    assertEquals(c.pool().bidFee(), p.feeNumerator(), "fee numerator");
    assertEquals(10_000, p.feeDenominator(), "fee denominator");
  }
}
