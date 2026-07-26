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
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.OutputRef;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Minswap pool decoding: reserves from the UTxO value (ADA = coin), fee constant (V1) or from the
 * inline datum (V2). Synthetic pool UTxOs; real on-chain golden vectors land with the harness
 * (#48). Rules 4/8.
 */
final class MinswapPoolDecoderTest {

  private static final byte[] TOKEN = tokenPolicy();

  private static byte[] tokenPolicy() {
    byte[] p = new byte[28];
    p[0] = (byte) 0xCC;
    return p;
  }

  private static AssetId a(byte[] policy, byte[] name) {
    return new AssetId(policy, name);
  }

  private static AssetId token(String n) {
    return new AssetId(TOKEN, n.getBytes(StandardCharsets.UTF_8));
  }

  private static Match pool(MultiAsset assets, long coin, Match.DatumRef datum) {
    return pool(assets, coin, datum, Fixtures.baseAddress(0x01, 0x02));
  }

  private static Match pool(MultiAsset assets, long coin, Match.DatumRef datum, byte[] address) {
    return Match.created(
        new OutputRef(Fixtures.txId(0x10), 0L),
        0,
        address,
        coin,
        assets,
        datum,
        null,
        Fixtures.point(100, 0xA1));
  }

  @Test
  void v1AdaPairReservesFromValueAndCoinFixedFee() {
    byte[] poolId = "v1pool".getBytes(StandardCharsets.UTF_8);
    MultiAsset value =
        new MultiAsset(
            Map.of(
                a(MinswapV1.POOL_NFT_POLICY, poolId), BigInteger.ONE,
                a(MinswapV1.LP_POLICY, poolId), BigInteger.valueOf(999),
                token("MIN"), BigInteger.valueOf(5000)));
    PoolState p =
        new MinswapV1()
            .decodePool(pool(value, 2_000_000L, Match.DatumRef.NONE), 100, 1)
            .orElseThrow();
    assertEquals(Dex.MINSWAP_V1, p.dex());
    assertEquals(HexFormat.of().formatHex(poolId), p.poolId());
    assertTrue(p.isAdaA(), "ADA side is A");
    assertEquals(BigInteger.valueOf(2_000_000L), p.reserveA(), "ADA reserve = coin");
    assertEquals(token("MIN"), p.assetB().orElseThrow());
    assertEquals(BigInteger.valueOf(5000), p.reserveB());
    assertEquals(3, p.feeNumerator());
    assertEquals(1000, p.feeDenominator());
  }

  @Test
  void v1TokenPairBothReservesFromValue() {
    byte[] poolId = "v1tp".getBytes(StandardCharsets.UTF_8);
    MultiAsset value =
        new MultiAsset(
            Map.of(
                a(MinswapV1.POOL_NFT_POLICY, poolId), BigInteger.ONE,
                token("AAA"), BigInteger.valueOf(10),
                token("BBB"), BigInteger.valueOf(20)));
    PoolState p =
        new MinswapV1()
            .decodePool(pool(value, 1_500_000L, Match.DatumRef.NONE), 100, 1)
            .orElseThrow();
    assertFalse(p.isAdaA());
    assertFalse(p.isAdaB());
    assertEquals(token("AAA"), p.assetA().orElseThrow(), "sorted: AAA before BBB");
    assertEquals(BigInteger.valueOf(10), p.reserveA());
    assertEquals(token("BBB"), p.assetB().orElseThrow());
    assertEquals(BigInteger.valueOf(20), p.reserveB());
  }

  @Test
  void v2FeeReadFromInlineDatum() {
    byte[] lp = HexFormat.of().parseHex("aabb");
    MultiAsset value =
        new MultiAsset(
            Map.of(
                a(MinswapV2.AUTHEN_POLICY, MinswapV2.MSP), BigInteger.ONE,
                a(MinswapV2.AUTHEN_POLICY, lp), BigInteger.valueOf(100),
                token("SNEK"), BigInteger.valueOf(7777)));
    // Constr 0 with 10 fields, field 6 (baseFeeANumerator) = 50.
    byte[] datum = HexFormat.of().parseHex("d8798a0000000000001832000000");
    Match.DatumRef inline = Match.DatumRef.ofInline(Fixtures.hash32(0xAA), datum);
    PoolState p =
        new MinswapV2()
            .decodePool(pool(value, 3_000_000L, inline, minswapV2PoolAddress()), 200, 2)
            .orElseThrow();
    assertEquals(Dex.MINSWAP_V2, p.dex());
    assertEquals("aabb", p.poolId(), "pool id = LP token name");
    assertEquals(50, p.feeNumerator(), "fee numerator read from datum field 6");
    assertEquals(10_000, p.feeDenominator());
    assertTrue(p.isAdaA());
    assertEquals(BigInteger.valueOf(3_000_000L), p.reserveA());
    assertEquals(token("SNEK"), p.assetB().orElseThrow());
  }

  @Test
  void v2DefaultFeeWhenNoDatum() {
    byte[] lp = HexFormat.of().parseHex("ccdd");
    MultiAsset value =
        new MultiAsset(
            Map.of(
                a(MinswapV2.AUTHEN_POLICY, MinswapV2.MSP), BigInteger.ONE,
                a(MinswapV2.AUTHEN_POLICY, lp), BigInteger.valueOf(100),
                token("HOSKY"), BigInteger.valueOf(42)));
    PoolState p =
        new MinswapV2()
            .decodePool(
                pool(value, 1_000_000L, Match.DatumRef.NONE, minswapV2PoolAddress()), 200, 2)
            .orElseThrow();
    assertEquals(30, p.feeNumerator(), "default 0.3% when the datum is absent");
    assertEquals(10_000, p.feeDenominator());
  }

  @Test
  void v2PoolNftWithoutLpTokenDecodesToEmpty() {
    MultiAsset value =
        new MultiAsset(
            Map.of(
                a(MinswapV2.AUTHEN_POLICY, MinswapV2.MSP),
                BigInteger.ONE,
                token("SNEK"),
                BigInteger.valueOf(7777)));
    assertTrue(
        new MinswapV2()
            .decodePool(
                pool(value, 3_000_000L, Match.DatumRef.NONE, minswapV2PoolAddress()), 200, 2)
            .isEmpty());
  }

  @Test
  void v2PoolLookingValueAtWrongCredentialDecodesToEmpty() {
    byte[] lp = HexFormat.of().parseHex("aabb");
    MultiAsset value =
        new MultiAsset(
            Map.of(
                a(MinswapV2.AUTHEN_POLICY, MinswapV2.MSP), BigInteger.ONE,
                a(MinswapV2.AUTHEN_POLICY, lp), BigInteger.valueOf(100),
                token("SNEK"), BigInteger.valueOf(7777)));
    assertTrue(
        new MinswapV2()
            .decodePool(
                pool(value, 3_000_000L, Match.DatumRef.NONE, Fixtures.baseAddress(0x01, 0x02)),
                200,
                2)
            .isEmpty());
  }

  @Test
  void nonPoolUtxoDecodesToEmpty() {
    MultiAsset value = new MultiAsset(Map.of(token("RANDOM"), BigInteger.ONE));
    assertTrue(
        new MinswapV1().decodePool(pool(value, 1_000_000L, Match.DatumRef.NONE), 100, 1).isEmpty());
  }

  @Test
  void poolWithNoPairedTokenDecodesToEmpty() {
    byte[] poolId = "lonely".getBytes(StandardCharsets.UTF_8);
    MultiAsset value =
        new MultiAsset(
            Map.of(
                a(MinswapV1.POOL_NFT_POLICY, poolId), BigInteger.ONE,
                a(MinswapV1.LP_POLICY, poolId), BigInteger.ONE));
    assertTrue(
        new MinswapV1().decodePool(pool(value, 1_000_000L, Match.DatumRef.NONE), 100, 1).isEmpty(),
        "NFT+LP with no paired token is not a 2-asset pool");
  }

  private static byte[] minswapV2PoolAddress() {
    byte[] credential = HexFormat.of().parseHex(MinswapV2.POOL_CRED_HEX);
    byte[] address = new byte[57];
    address[0] = 0x31;
    System.arraycopy(credential, 0, address, 1, credential.length);
    for (int i = 29; i < address.length; i++) {
      address[i] = 0x07;
    }
    return address;
  }
}
