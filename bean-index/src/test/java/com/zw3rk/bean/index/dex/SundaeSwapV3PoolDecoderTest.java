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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** SundaeSwap V3 pool-state decoding from live and synthetic pool datum fixtures. */
final class SundaeSwapV3PoolDecoderTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final SundaeSwapV3 DEF = new SundaeSwapV3();
  private static final byte[] POOL_ID =
      HEX.parseHex("865c2402b4b4fa28357c91ce0bd0ef409b49cb7a312be852675cf2d5");
  private static final byte[] LIVE_DATUM =
      HEX.parseHex(
          "d8799f581c865c2402b4b4fa28357c91ce0bd0ef409b49cb7a312be852675cf2d59f9f4040ff9f581ceda69ce0f80d0f2ff78892b07fe648ec5bf5375afc1ed545278cb1504c43686169726d616e4d656f77ffff1a0557dec2181e181ed87a80001a0a9a7a40ff");
  private static final AssetId POOL_NFT =
      asset(SundaeSwapV3.POOL_POLICY, poolNftName(SundaeSwapV3.POOL_NFT_LABEL, POOL_ID));
  private static final AssetId CHAIRMAN_MEOW =
      asset(
          "eda69ce0f80d0f2ff78892b07fe648ec5bf5375afc1ed545278cb150",
          "43686169726d616e4d656f77");
  private static final AssetId EXTRA = asset("01010101010101010101010101010101010101010101010101010101", "58");

  @Test
  void liveAdaChairmanMeowPoolDecodesValueReservesAndProtocolFees() {
    PoolState p =
        DEF.decodePool(
                liveValue(),
                738_123_299L,
                LIVE_DATUM,
                scriptAddress(SundaeSwapV3.POOL_POLICY),
                190_352_204L,
                13_598_080L,
                "tx")
            .orElseThrow();

    assertEquals(Dex.SUNDAESWAP_V3, p.dex());
    assertEquals(HEX.formatHex(POOL_ID), p.poolId());
    assertTrue(p.isAdaA(), "datum asset order puts ADA first");
    assertEquals(BigInteger.valueOf(560_227_299L), p.reserveA(), "coin minus protocol fees");
    assertEquals(CHAIRMAN_MEOW, p.assetB().orElseThrow());
    assertEquals(BigInteger.valueOf(14_597_756L), p.reserveB());
    assertEquals(30, p.feeNumerator(), "live fixture has equal bid/ask fees");
    assertEquals(10_000, p.feeDenominator());
  }

  @Test
  void syntheticTokenTokenPoolUsesDatumAssetOrderAndIgnoresCoinAsReserve() {
    AssetId first = asset("02020202020202020202020202020202020202020202020202020202", "41");
    AssetId second = asset("03030303030303030303030303030303030303030303030303030303", "42");
    byte[] datum = datum(POOL_ID, Optional.of(first), Optional.of(second), 12, 12, 50);
    MultiAsset value =
        new MultiAsset(
            Map.of(
                POOL_NFT,
                BigInteger.ONE,
                first,
                BigInteger.valueOf(111),
                second,
                BigInteger.valueOf(222)));

    PoolState p =
        DEF.decodePool(value, 9_999_999L, datum, scriptAddress(SundaeSwapV3.POOL_POLICY), 1, 1, "tx")
            .orElseThrow();

    assertFalse(p.isAdaA());
    assertFalse(p.isAdaB());
    assertEquals(first, p.assetA().orElseThrow());
    assertEquals(BigInteger.valueOf(111), p.reserveA());
    assertEquals(second, p.assetB().orElseThrow());
    assertEquals(BigInteger.valueOf(222), p.reserveB());
    assertEquals(12, p.feeNumerator());
  }

  @Test
  void identifiesOrderAddressByPaymentCredential() {
    byte[] cred = HEX.parseHex(SundaeSwapV3.ORDER_CRED_HEX);
    byte[] address = new byte[29];
    address[0] = 0x71;
    System.arraycopy(cred, 0, address, 1, 28);
    assertTrue(DEF.isOrderAddress(address));

    address[2] ^= 1;
    assertFalse(DEF.isOrderAddress(address));
  }

  @Test
  void mainnetRegistryDoesNotExposeSundaeUntilFeesAndTradesAreComplete() {
    assertTrue(DexRegistry.mainnet().poolDexOf(liveValue()).isEmpty());
    assertTrue(DexRegistry.mainnet().defs().stream().noneMatch(d -> d.dex() == Dex.SUNDAESWAP_V3));
  }

  @Test
  void outputAddressMustMatchPoolPaymentCredentialWhenProvided() {
    byte[] wrongCredential = SundaeSwapV3.POOL_POLICY.clone();
    wrongCredential[0] ^= 1;

    assertTrue(
        DEF.decodePool(
                liveValue(),
                738_123_299L,
                LIVE_DATUM,
                scriptAddress(SundaeSwapV3.POOL_POLICY),
                1,
                1,
                "tx")
            .isPresent());
    assertTrue(
        DEF.decodePool(
                liveValue(), 738_123_299L, LIVE_DATUM, scriptAddress(wrongCredential), 1, 1, "tx")
            .isEmpty());
  }

  @Test
  void poolIdRequiresPoolPolicyAndLabel222PoolNft() {
    AssetId wrongPolicy = asset("04040404040404040404040404040404040404040404040404040404", POOL_NFT.assetName());
    AssetId referenceLabel =
        asset(SundaeSwapV3.POOL_POLICY, poolNftName(HEX.parseHex("000643b0"), POOL_ID));

    assertTrue(DEF.poolIdOf(new MultiAsset(Map.of(wrongPolicy, BigInteger.ONE))).isEmpty());
    assertTrue(DEF.poolIdOf(new MultiAsset(Map.of(referenceLabel, BigInteger.ONE))).isEmpty());
  }

  @Test
  void missingPoolNftOrInlineDatumDecodesToEmpty() {
    MultiAsset missingNft = new MultiAsset(Map.of(CHAIRMAN_MEOW, BigInteger.valueOf(14_597_756L)));

    assertTrue(
        DEF.decodePool(
                missingNft,
                738_123_299L,
                LIVE_DATUM,
                scriptAddress(SundaeSwapV3.POOL_POLICY),
                1,
                1,
                "tx")
            .isEmpty());
    assertTrue(
        DEF.decodePool(
                liveValue(),
                738_123_299L,
                null,
                scriptAddress(SundaeSwapV3.POOL_POLICY),
                1,
                1,
                "tx")
            .isEmpty());
  }

  @Test
  void malformedDatumOrPoolIdMismatchDecodesToEmpty() {
    byte[] otherId = POOL_ID.clone();
    otherId[0] ^= 1;
    MultiAsset mismatchedPool =
        new MultiAsset(
            Map.of(
                asset(SundaeSwapV3.POOL_POLICY, poolNftName(SundaeSwapV3.POOL_NFT_LABEL, otherId)),
                BigInteger.ONE,
                CHAIRMAN_MEOW,
                BigInteger.valueOf(14_597_756L)));

    assertTrue(
        DEF.decodePool(
                liveValue(),
                738_123_299L,
                new byte[] {0x01, 0x02},
                scriptAddress(SundaeSwapV3.POOL_POLICY),
                1,
                1,
                "tx")
            .isEmpty());
    assertTrue(
        DEF.decodePool(
                mismatchedPool,
                738_123_299L,
                LIVE_DATUM,
                scriptAddress(SundaeSwapV3.POOL_POLICY),
                1,
                1,
                "tx")
            .isEmpty());
  }

  @Test
  void extraTradedAssetsAndProtocolFeesAboveCoinAreRejected() {
    MultiAsset extra =
        new MultiAsset(
            Map.of(
                POOL_NFT,
                BigInteger.ONE,
                CHAIRMAN_MEOW,
                BigInteger.valueOf(14_597_756L),
                EXTRA,
                BigInteger.ONE));
    byte[] tooMuchProtocolFee =
        datum(POOL_ID, Optional.empty(), Optional.of(CHAIRMAN_MEOW), 30, 30, 1_000_000_000L);

    assertTrue(
        DEF.decodePool(
                extra,
                738_123_299L,
                LIVE_DATUM,
                scriptAddress(SundaeSwapV3.POOL_POLICY),
                1,
                1,
                "tx")
            .isEmpty());
    assertTrue(
        DEF.decodePool(
                liveValue(),
                738_123_299L,
                tooMuchProtocolFee,
                scriptAddress(SundaeSwapV3.POOL_POLICY),
                1,
                1,
                "tx")
            .isEmpty());
  }

  @Test
  void directionalFeesAreRejectedUntilPoolStateCanRepresentThem() {
    byte[] directionalFee =
        datum(POOL_ID, Optional.empty(), Optional.of(CHAIRMAN_MEOW), 30, 31, 177_896_000L);

    assertTrue(
        DEF.decodePool(
                liveValue(),
                738_123_299L,
                directionalFee,
                scriptAddress(SundaeSwapV3.POOL_POLICY),
                1,
                1,
                "tx")
            .isEmpty());
  }

  private static MultiAsset liveValue() {
    return new MultiAsset(
        Map.of(POOL_NFT, BigInteger.ONE, CHAIRMAN_MEOW, BigInteger.valueOf(14_597_756L)));
  }

  private static byte[] datum(
      byte[] poolId,
      Optional<AssetId> assetA,
      Optional<AssetId> assetB,
      long bidFee,
      long askFee,
      long protocolFees) {
    CborWriter w = new CborWriter();
    w.writeTag(121) // Constr 0
        .writeArrayHeader(8)
        .writeBytes(poolId)
        .writeArrayHeader(2);
    writeAsset(w, assetA);
    writeAsset(w, assetB);
    w.writeUInt(1) // circulating_lp, ignored by the pool-state decoder
        .writeUInt(bidFee)
        .writeUInt(askFee)
        .writeUInt(0) // fee_manager, ignored here
        .writeUInt(0) // market_open, ignored here
        .writeUInt(protocolFees);
    return w.toByteArray();
  }

  private static void writeAsset(CborWriter w, Optional<AssetId> asset) {
    w.writeArrayHeader(2);
    if (asset.isEmpty()) {
      w.writeBytes(new byte[0]).writeBytes(new byte[0]);
      return;
    }
    w.writeBytes(asset.get().policyId()).writeBytes(asset.get().assetName());
  }

  private static AssetId asset(String policyHex, String nameHex) {
    return asset(HEX.parseHex(policyHex), HEX.parseHex(nameHex));
  }

  private static AssetId asset(String policyHex, byte[] name) {
    return asset(HEX.parseHex(policyHex), name);
  }

  private static AssetId asset(byte[] policy, byte[] name) {
    return new AssetId(policy, name);
  }

  private static byte[] poolNftName(byte[] label, byte[] poolId) {
    byte[] out = Arrays.copyOf(label, label.length + poolId.length);
    System.arraycopy(poolId, 0, out, label.length, poolId.length);
    return out;
  }

  private static byte[] scriptAddress(byte[] paymentCredential) {
    byte[] address = new byte[57];
    address[0] = 0x31;
    System.arraycopy(paymentCredential, 0, address, 1, paymentCredential.length);
    Arrays.fill(address, 29, address.length, (byte) 0x07);
    return address;
  }
}
