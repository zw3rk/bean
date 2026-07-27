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
import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** SundaeSwap V3 pool-state decoding from live and synthetic pool datum fixtures. */
final class SundaeSwapV3PoolDecoderTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final SundaeSwapV3 DEF = new SundaeSwapV3();
  private static final LivePoolFixture LIVE =
      loadLivePoolFixture("/dex/sundae-v3/pools/ada-chairman-meow.properties");
  private static final LivePoolFixture ADA_NIKEGIRL =
      loadLivePoolFixture("/dex/sundae-v3/pools/ada-nikegirl.properties");
  private static final LivePoolFixture ADA_ROBERT_KENNEDY_ASYMMETRIC =
      loadLivePoolFixture("/dex/sundae-v3/pools/ada-robertkennedy-asymmetric.properties");
  private static final LivePoolFixture NIGHT_USDM_BEFORE =
      loadLivePoolFixture("/dex/sundae-v3/pools/night-usdm-before-ecbc.properties");
  private static final LivePoolFixture NIGHT_USDM_AFTER =
      loadLivePoolFixture("/dex/sundae-v3/pools/night-usdm-after-ecbc.properties");
  private static final LivePoolFixture NIGHT_USDA_BEFORE =
      loadLivePoolFixture("/dex/sundae-v3/pools/night-usda-before-9ecf.properties");
  private static final LivePoolFixture NIGHT_USDA_AFTER =
      loadLivePoolFixture("/dex/sundae-v3/pools/night-usda-after-9ecf.properties");
  private static final ScoopFixture NIGHT_USDM_SCOOP =
      loadScoopFixture("/dex/sundae-v3/scoops/night-usdm-ecbc.properties");
  private static final ScoopFixture NIGHT_USDA_SCOOP =
      loadScoopFixture("/dex/sundae-v3/scoops/night-usda-9ecf.properties");
  private static final byte[] POOL_ID = LIVE.poolId();
  private static final byte[] LIVE_DATUM = LIVE.inlineDatum();
  private static final AssetId POOL_NFT = LIVE.poolNft();
  private static final AssetId CHAIRMAN_MEOW = LIVE.token();
  private static final AssetId EXTRA =
      asset("01010101010101010101010101010101010101010101010101010101", "58");

  @Test
  void liveAdaChairmanMeowPoolDecodesValueReservesAndProtocolFees() {
    PoolState p = decode(LIVE);

    assertEquals(Dex.SUNDAESWAP_V3, p.dex());
    assertEquals(HEX.formatHex(POOL_ID), p.poolId());
    assertTrue(p.isAdaA(), "datum asset order puts ADA first");
    assertEquals(LIVE.bidFee(), LIVE.askFee(), "this fixture stays in the symmetric-fee gate");
    assertEquals(
        BigInteger.valueOf(LIVE.coin()).subtract(LIVE.protocolFees()),
        LIVE.expectedReserveA(),
        "fixture reserve arithmetic is explicit");
    assertEquals(LIVE.expectedReserveA(), p.reserveA(), "coin minus protocol fees");
    assertEquals(CHAIRMAN_MEOW, p.assetB().orElseThrow());
    assertEquals(LIVE.expectedReserveB(), p.reserveB());
    assertEquals(LIVE.bidFee(), p.feeNumerator(), "live fixture has equal bid/ask fees");
    assertEquals(10_000, p.feeDenominator());
    assertEquals(LIVE.bidFee(), p.bidFeeNumerator());
    assertEquals(LIVE.askFee(), p.askFeeNumerator());
    assertFalse(p.hasDirectionalFees());
  }

  @Test
  void liveAdaNikeGirlPoolDecodesFromDurableFixture() {
    PoolState p = decode(ADA_NIKEGIRL);

    assertTrue(p.isAdaA(), "datum asset order puts ADA first");
    assertEquals(ADA_NIKEGIRL.expectedReserveA(), p.reserveA(), "coin minus protocol fees");
    assertEquals(ADA_NIKEGIRL.assetB().orElseThrow(), p.assetB().orElseThrow());
    assertEquals(ADA_NIKEGIRL.expectedReserveB(), p.reserveB());
    assertEquals(30, p.feeNumerator());
  }

  @Test
  void liveAdaRobertKennedyPoolPreservesDirectionalFeesFromDurableFixture() {
    PoolState p = decode(ADA_ROBERT_KENNEDY_ASYMMETRIC);

    assertTrue(p.isAdaA(), "datum asset order puts ADA first");
    assertEquals(ADA_ROBERT_KENNEDY_ASYMMETRIC.expectedReserveA(), p.reserveA());
    assertEquals(ADA_ROBERT_KENNEDY_ASYMMETRIC.assetB().orElseThrow(), p.assetB().orElseThrow());
    assertEquals(ADA_ROBERT_KENNEDY_ASYMMETRIC.expectedReserveB(), p.reserveB());
    assertEquals(100, p.feeNumerator(), "legacy fee field keeps bid side");
    assertEquals(100, p.bidFeeNumerator());
    assertEquals(30, p.askFeeNumerator());
    assertTrue(p.hasDirectionalFees());
  }

  @Test
  void liveNightUsdmScoopPoolFixturesDecodeBeforeAndAfter() {
    PoolState before = decode(NIGHT_USDM_BEFORE);
    PoolState after = decode(NIGHT_USDM_AFTER);

    assertFalse(before.isAdaA());
    assertFalse(before.isAdaB());
    assertEquals(before.assetA(), after.assetA());
    assertEquals(before.assetB(), after.assetB());
    assertEquals(NIGHT_USDM_SCOOP.expectedDeltaA(), after.reserveA().subtract(before.reserveA()));
    assertEquals(NIGHT_USDM_SCOOP.expectedDeltaB(), after.reserveB().subtract(before.reserveB()));
  }

  @Test
  void liveNightUsdaScoopPoolFixturesDecodeBeforeAndAfter() {
    PoolState before = decode(NIGHT_USDA_BEFORE);
    PoolState after = decode(NIGHT_USDA_AFTER);

    assertFalse(before.isAdaA());
    assertFalse(before.isAdaB());
    assertEquals(before.assetA(), after.assetA());
    assertEquals(before.assetB(), after.assetB());
    assertEquals(NIGHT_USDA_SCOOP.expectedDeltaA(), after.reserveA().subtract(before.reserveA()));
    assertEquals(NIGHT_USDA_SCOOP.expectedDeltaB(), after.reserveB().subtract(before.reserveB()));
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
        DEF.decodePool(
                value, 9_999_999L, datum, scriptAddress(SundaeSwapV3.POOL_POLICY), 1, 1, "tx")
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
  void mainnetRegistryExposesSundaeAfterContextOnlyTradeGuard() {
    assertEquals(
        Dex.SUNDAESWAP_V3, DexRegistry.mainnet().poolDexOf(liveValue()).orElseThrow().dex());
    assertTrue(DexRegistry.mainnet().defs().stream().anyMatch(d -> d.dex() == Dex.SUNDAESWAP_V3));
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
    AssetId wrongPolicy =
        asset("04040404040404040404040404040404040404040404040404040404", POOL_NFT.assetName());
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
  void directionalFeesDecodeIntoBidAndAskFeeFields() {
    byte[] directionalFee =
        datum(POOL_ID, Optional.empty(), Optional.of(CHAIRMAN_MEOW), 30, 31, 177_896_000L);

    PoolState p =
        DEF.decodePool(
                liveValue(),
                738_123_299L,
                directionalFee,
                scriptAddress(SundaeSwapV3.POOL_POLICY),
                1,
                1,
                "tx")
            .orElseThrow();

    assertEquals(30, p.feeNumerator(), "legacy fee keeps the bid side for old consumers");
    assertEquals(10_000, p.feeDenominator());
    assertEquals(30, p.bidFeeNumerator());
    assertEquals(10_000, p.bidFeeDenominator());
    assertEquals(31, p.askFeeNumerator());
    assertEquals(10_000, p.askFeeDenominator());
    assertTrue(p.hasDirectionalFees());
  }

  private static MultiAsset liveValue() {
    return LIVE.value();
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

  private static LivePoolFixture loadLivePoolFixture(String resource) {
    Properties p = new Properties();
    try (InputStream in = SundaeSwapV3PoolDecoderTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + resource, e);
    }
    byte[] poolId = hex(p, "pool_id");
    Optional<AssetId> assetA = assetRef(p, "asset_a");
    Optional<AssetId> assetB = assetRef(p, "asset_b");
    return new LivePoolFixture(
        poolId,
        asset(SundaeSwapV3.POOL_POLICY, hex(p, "pool_nft_name")),
        assetA,
        bigInt(p, "asset_a_quantity"),
        assetB,
        bigInt(p, "asset_b_quantity"),
        longValue(p, "coin"),
        hex(p, "inline_datum"),
        longValue(p, "slot"),
        longValue(p, "block_no"),
        intValue(p, "bid_fee"),
        intValue(p, "ask_fee"),
        bigInt(p, "protocol_fees"),
        bigInt(p, "expected_reserve_a"),
        bigInt(p, "expected_reserve_b"));
  }

  private static PoolState decode(LivePoolFixture fixture) {
    PoolState p =
        DEF.decodePool(
                fixture.value(),
                fixture.coin(),
                fixture.inlineDatum(),
                scriptAddress(SundaeSwapV3.POOL_POLICY),
                fixture.slot(),
                fixture.blockNo(),
                "tx")
            .orElseThrow();
    assertEquals(HEX.formatHex(fixture.poolId()), p.poolId());
    assertEquals(fixture.assetA(), p.assetA());
    assertEquals(fixture.expectedReserveA(), p.reserveA());
    assertEquals(fixture.assetB(), p.assetB());
    assertEquals(fixture.expectedReserveB(), p.reserveB());
    assertEquals(fixture.bidFee(), p.feeNumerator());
    assertEquals(10_000, p.feeDenominator());
    assertEquals(fixture.bidFee(), p.bidFeeNumerator());
    assertEquals(10_000, p.bidFeeDenominator());
    assertEquals(fixture.askFee(), p.askFeeNumerator());
    assertEquals(10_000, p.askFeeDenominator());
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

  private static ScoopFixture loadScoopFixture(String resource) {
    Properties p = new Properties();
    try (InputStream in = SundaeSwapV3PoolDecoderTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + resource, e);
    }
    return new ScoopFixture(bigInt(p, "expected_delta_a"), bigInt(p, "expected_delta_b"));
  }

  private static byte[] hex(Properties p, String key) {
    return HEX.parseHex(required(p, key));
  }

  private static int intValue(Properties p, String key) {
    return Integer.parseInt(required(p, key));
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

  private record LivePoolFixture(
      byte[] poolId,
      AssetId poolNft,
      Optional<AssetId> assetA,
      BigInteger assetAQuantity,
      Optional<AssetId> assetB,
      BigInteger assetBQuantity,
      long coin,
      byte[] inlineDatum,
      long slot,
      long blockNo,
      int bidFee,
      int askFee,
      BigInteger protocolFees,
      BigInteger expectedReserveA,
      BigInteger expectedReserveB) {
    MultiAsset value() {
      Map<AssetId, BigInteger> quantities = new LinkedHashMap<>();
      quantities.put(poolNft, BigInteger.ONE);
      assetA.ifPresent(asset -> quantities.put(asset, assetAQuantity));
      assetB.ifPresent(asset -> quantities.put(asset, assetBQuantity));
      return new MultiAsset(quantities);
    }

    AssetId token() {
      return assetA.or(() -> assetB).orElseThrow();
    }

    BigInteger tokenQuantity() {
      return assetA.isPresent() ? assetAQuantity : assetBQuantity;
    }
  }

  private record ScoopFixture(BigInteger expectedDeltaA, BigInteger expectedDeltaB) {}
}
