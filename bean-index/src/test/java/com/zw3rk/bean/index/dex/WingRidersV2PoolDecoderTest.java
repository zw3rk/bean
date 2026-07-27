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
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** WingRiders V2 constant-product pool decoding from live fixture seeds. */
final class WingRidersV2PoolDecoderTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final WingRidersV2 DEF = new WingRidersV2();
  private static final PoolFixture BEFORE_ADA_TO_WRT =
      loadPool("/dex/wingriders-v2/pools/constant-product-ada-wrt-before-9ab50.properties");
  private static final PoolFixture AFTER_ADA_TO_WRT =
      loadPool("/dex/wingriders-v2/pools/constant-product-ada-wrt-before-8c09.properties");
  private static final ScoopFixture ADA_TO_WRT_SCOOP =
      loadScoop("/dex/wingriders-v2/scoops/ada-wrt-9ab50.properties");
  private static final PoolFixture BEFORE_ADD_LIQUIDITY =
      loadPool("/dex/wingriders-v2/pools/constant-product-ada-wrt-before-61d6.properties");
  private static final PoolFixture AFTER_ADD_LIQUIDITY =
      loadPool("/dex/wingriders-v2/pools/constant-product-ada-wrt-61d6.properties");
  private static final ScoopFixture ADD_LIQUIDITY_SCOOP =
      loadScoop("/dex/wingriders-v2/scoops/add-liquidity-ada-wrt-61d6.properties");
  private static final PoolFixture AFTER_WITHDRAW_LIQUIDITY =
      loadPool("/dex/wingriders-v2/pools/constant-product-ada-wrt-1e39.properties");
  private static final ScoopFixture WITHDRAW_LIQUIDITY_SCOOP =
      loadScoop("/dex/wingriders-v2/scoops/withdraw-liquidity-ada-wrt-1e39.properties");
  private static final PoolFixture BEFORE_TREASURY_EXTRACTION =
      loadPool("/dex/wingriders-v2/pools/constant-product-ada-wrt-before-treasury-0c6d.properties");
  private static final PoolFixture AFTER_TREASURY_EXTRACTION =
      loadPool("/dex/wingriders-v2/pools/constant-product-ada-wrt-treasury-0c6d.properties");
  private static final ScoopFixture TREASURY_EXTRACTION_SCOOP =
      loadScoop("/dex/wingriders-v2/scoops/extract-treasury-ada-wrt-0c6d.properties");
  private static final PoolFixture BEFORE_STAKING_REWARD =
      loadPool("/dex/wingriders-v2/pools/constant-product-ada-wrt-before-reward-063b.properties");
  private static final PoolFixture AFTER_STAKING_REWARD =
      loadPool("/dex/wingriders-v2/pools/constant-product-ada-wrt-reward-063b.properties");
  private static final ScoopFixture STAKING_REWARD_SCOOP =
      loadScoop("/dex/wingriders-v2/scoops/add-staking-rewards-ada-wrt-063b.properties");
  private static final RawPoolFixture STABLESWAP =
      loadRawPool("/dex/wingriders-v2/pools/stableswap-djed-usdm-b648.properties");
  private static final PoolFixture BEFORE =
      loadPool("/dex/wingriders-v2/pools/constant-product-ada-wrt-before-8c09.properties");
  private static final PoolFixture AFTER =
      loadPool("/dex/wingriders-v2/pools/constant-product-ada-wrt-8c09.properties");
  private static final ScoopFixture SCOOP =
      loadScoop("/dex/wingriders-v2/scoops/ada-wrt-8c09.properties");

  @Test
  void liveAdaWrtPoolDecodesLpPoolIdFeeAndTreasuryAdjustedReserves() {
    PoolState p = decode(AFTER);

    assertEquals(Dex.WINGRIDERS_V2, p.dex());
    assertEquals(AFTER.lpTokenNameHex(), p.poolId());
    assertTrue(p.isAdaA(), "datum asset order keeps ADA as side A");
    assertEquals(AFTER.expectedReserveA(), p.reserveA(), "coin minus treasury A");
    assertEquals(AFTER.assetB(), p.assetB().orElseThrow());
    assertEquals(AFTER.expectedReserveB(), p.reserveB(), "asset B quantity minus treasury B");
    assertEquals(35, p.feeNumerator());
    assertEquals(10_000, p.feeDenominator());
    assertFalse(p.hasDirectionalFees());
  }

  @Test
  void liveAdaWrtBeforeAfterPoolFixturesDecodeReserveDelta() {
    PoolState before = decode(BEFORE);
    PoolState after = decode(AFTER);

    assertEquals(before.poolId(), after.poolId());
    assertEquals(SCOOP.expectedDeltaReserveA(), after.reserveA().subtract(before.reserveA()));
    assertEquals(SCOOP.expectedDeltaReserveB(), after.reserveB().subtract(before.reserveB()));
  }

  @Test
  void liveAdaToWrtBeforeAfterPoolFixturesDecodeReserveDelta() {
    PoolState before = decode(BEFORE_ADA_TO_WRT);
    PoolState after = decode(AFTER_ADA_TO_WRT);

    assertEquals(before.poolId(), after.poolId());
    assertTrue(
        ADA_TO_WRT_SCOOP.expectedDeltaReserveA().signum() > 0,
        "ADA-to-WRT increases the ADA reserve");
    assertTrue(
        ADA_TO_WRT_SCOOP.expectedDeltaReserveB().signum() < 0,
        "ADA-to-WRT decreases the WRT reserve");
    assertEquals(
        ADA_TO_WRT_SCOOP.expectedDeltaReserveA(), after.reserveA().subtract(before.reserveA()));
    assertEquals(
        ADA_TO_WRT_SCOOP.expectedDeltaReserveB(), after.reserveB().subtract(before.reserveB()));
  }

  @Test
  void liveAddLiquidityPoolFixturesDecodeSameSignReserveDelta() {
    PoolState before = decode(BEFORE_ADD_LIQUIDITY);
    PoolState after = decode(AFTER_ADD_LIQUIDITY);

    assertEquals(before.poolId(), after.poolId());
    assertTrue(
        ADD_LIQUIDITY_SCOOP.expectedDeltaReserveA().signum() > 0,
        "add-liquidity increases the ADA reserve");
    assertTrue(
        ADD_LIQUIDITY_SCOOP.expectedDeltaReserveB().signum() > 0,
        "add-liquidity increases the WRT reserve");
    assertEquals(
        ADD_LIQUIDITY_SCOOP.expectedDeltaReserveA(), after.reserveA().subtract(before.reserveA()));
    assertEquals(
        ADD_LIQUIDITY_SCOOP.expectedDeltaReserveB(), after.reserveB().subtract(before.reserveB()));
  }

  @Test
  void liveWithdrawLiquidityPoolFixturesDecodeSameSignReserveDelta() {
    PoolState before = decode(AFTER_ADD_LIQUIDITY);
    PoolState after = decode(AFTER_WITHDRAW_LIQUIDITY);

    assertEquals(before.poolId(), after.poolId());
    assertTrue(
        WITHDRAW_LIQUIDITY_SCOOP.expectedDeltaReserveA().signum() < 0,
        "withdraw-liquidity decreases the ADA reserve");
    assertTrue(
        WITHDRAW_LIQUIDITY_SCOOP.expectedDeltaReserveB().signum() < 0,
        "withdraw-liquidity decreases the WRT reserve");
    assertEquals(
        WITHDRAW_LIQUIDITY_SCOOP.expectedDeltaReserveA(),
        after.reserveA().subtract(before.reserveA()));
    assertEquals(
        WITHDRAW_LIQUIDITY_SCOOP.expectedDeltaReserveB(),
        after.reserveB().subtract(before.reserveB()));
  }

  @Test
  void syntheticTreasuryExtractionKeepsAdjustedReservesUnchangedAndEmitsNoSwap() {
    WingRidersV2FixtureSupport.Case c = WingRidersV2FixtureSupport.adaWrtTreasuryExtraction();
    PoolState before =
        DEF.decodePool(
                c.before().value(),
                c.before().coin(),
                c.before().inlineDatum(),
                poolAddress(),
                1,
                c.before().blockNo(),
                c.before().txId())
            .orElseThrow();
    PoolState after =
        DEF.decodePool(
                c.after().value(),
                c.after().coin(),
                c.after().inlineDatum(),
                poolAddress(),
                2,
                c.after().blockNo(),
                c.after().txId())
            .orElseThrow();

    assertEquals(before.reserveA(), after.reserveA());
    assertEquals(before.reserveB(), after.reserveB());
    assertEquals(BigInteger.ZERO, c.scoop().expectedDeltaReserveA());
    assertEquals(BigInteger.ZERO, c.scoop().expectedDeltaReserveB());
    assertTrue(
        Swaps.fromDelta(before, after).isEmpty(),
        "treasury-only gross balance movement must not reconstruct a swap");
  }

  @Test
  void liveTreasuryExtractionKeepsAdjustedReservesUnchangedAndEmitsNoSwap() {
    PoolState before = decode(BEFORE_TREASURY_EXTRACTION);
    PoolState after = decode(AFTER_TREASURY_EXTRACTION);

    assertEquals(before.poolId(), after.poolId());
    assertEquals(
        TREASURY_EXTRACTION_SCOOP.expectedDeltaReserveA(),
        after.reserveA().subtract(before.reserveA()));
    assertEquals(
        TREASURY_EXTRACTION_SCOOP.expectedDeltaReserveB(),
        after.reserveB().subtract(before.reserveB()));
    assertEquals(BigInteger.ZERO, after.reserveA().subtract(before.reserveA()));
    assertEquals(BigInteger.ZERO, after.reserveB().subtract(before.reserveB()));
    assertEquals(BigInteger.ZERO, AFTER_TREASURY_EXTRACTION.treasuryA());
    assertEquals(BigInteger.ZERO, AFTER_TREASURY_EXTRACTION.treasuryB());
    assertTrue(
        Swaps.fromDelta(before, after).isEmpty(),
        "real treasury extraction must not reconstruct a swap");
  }

  @Test
  void syntheticTreasuryRewardAccrualKeepsAdjustedReservesUnchangedAndEmitsNoSwap() {
    WingRidersV2FixtureSupport.Case c = WingRidersV2FixtureSupport.adaWrtTreasuryRewardAccrual();
    PoolState before =
        DEF.decodePool(
                c.before().value(),
                c.before().coin(),
                c.before().inlineDatum(),
                poolAddress(),
                1,
                c.before().blockNo(),
                c.before().txId())
            .orElseThrow();
    PoolState after =
        DEF.decodePool(
                c.after().value(),
                c.after().coin(),
                c.after().inlineDatum(),
                poolAddress(),
                2,
                c.after().blockNo(),
                c.after().txId())
            .orElseThrow();

    assertEquals(before.reserveA(), after.reserveA());
    assertEquals(before.reserveB(), after.reserveB());
    assertEquals(BigInteger.ZERO, c.scoop().expectedDeltaReserveA());
    assertEquals(BigInteger.ZERO, c.scoop().expectedDeltaReserveB());
    assertTrue(
        Swaps.fromDelta(before, after).isEmpty(),
        "treasury reward accrual must not reconstruct a swap");
  }

  @Test
  void liveStakingRewardIncreasesAdaReserveOnlyAndEmitsNoSwap() {
    PoolState before = decode(BEFORE_STAKING_REWARD);
    PoolState after = decode(AFTER_STAKING_REWARD);

    assertEquals(before.poolId(), after.poolId());
    assertEquals(
        STAKING_REWARD_SCOOP.expectedDeltaReserveA(), after.reserveA().subtract(before.reserveA()));
    assertEquals(
        STAKING_REWARD_SCOOP.expectedDeltaReserveB(), after.reserveB().subtract(before.reserveB()));
    assertTrue(STAKING_REWARD_SCOOP.expectedDeltaReserveA().signum() > 0);
    assertEquals(BigInteger.ZERO, STAKING_REWARD_SCOOP.expectedDeltaReserveB());
    assertEquals(BEFORE_STAKING_REWARD.treasuryA(), AFTER_STAKING_REWARD.treasuryA());
    assertEquals(BEFORE_STAKING_REWARD.treasuryB(), AFTER_STAKING_REWARD.treasuryB());
    assertTrue(
        Swaps.fromDelta(before, after).isEmpty(),
        "real one-sided staking reward must not reconstruct a swap");
  }

  @Test
  void mainnetRegistryIdentifiesWingRidersPoolByValidityAndLpToken() {
    DexDef def = DexRegistry.mainnet().poolDexOf(AFTER.value()).orElseThrow();

    assertEquals(Dex.WINGRIDERS_V2, def.dex());
    assertEquals(AFTER.lpTokenNameHex(), def.poolIdOf(AFTER.value()).orElseThrow());
  }

  @Test
  void missingValidityOrLpTokenDoesNotIdentifyPool() {
    Map<AssetId, BigInteger> noValidity = new LinkedHashMap<>(AFTER.value().quantities());
    noValidity.remove(AFTER.validityToken());
    Map<AssetId, BigInteger> noLp = new LinkedHashMap<>(AFTER.value().quantities());
    noLp.remove(AFTER.lpToken());
    Map<AssetId, BigInteger> invalidValidityQuantity =
        new LinkedHashMap<>(AFTER.value().quantities());
    invalidValidityQuantity.put(AFTER.validityToken(), BigInteger.TWO);

    assertTrue(DEF.poolIdOf(new MultiAsset(noValidity)).isEmpty());
    assertTrue(DEF.poolIdOf(new MultiAsset(noLp)).isEmpty());
    assertTrue(DEF.poolIdOf(new MultiAsset(invalidValidityQuantity)).isEmpty());
  }

  @Test
  void wrongPoolAddressMalformedDatumExtraAssetsAndTreasuryFailuresReject() {
    byte[] wrongPoolCredential = HEX.parseHex(WingRidersV2.POOL_CRED_HEX);
    wrongPoolCredential[0] ^= 1;
    MultiAsset extra =
        new MultiAsset(
            withExtra(
                AFTER.value(),
                asset("11111111111111111111111111111111111111111111111111111111", "58")));
    Map<AssetId, BigInteger> assetBTreasuryOverflow =
        new LinkedHashMap<>(AFTER.value().quantities());
    assetBTreasuryOverflow.put(AFTER.assetB(), AFTER.treasuryB());

    assertTrue(
        DEF.decodePool(
                AFTER.value(),
                AFTER.coin(),
                AFTER.inlineDatum(),
                scriptAddress(wrongPoolCredential),
                AFTER.slot(),
                AFTER.blockNo(),
                "tx")
            .isEmpty());
    assertTrue(
        DEF.decodePool(
                AFTER.value(), AFTER.coin(), new byte[] {0x01, 0x02}, poolAddress(), 1, 1, "tx")
            .isEmpty());
    assertTrue(
        DEF.decodePool(extra, AFTER.coin(), AFTER.inlineDatum(), poolAddress(), 1, 1, "tx")
            .isEmpty());
    assertTrue(
        DEF.decodePool(AFTER.value(), 1_000_000L, AFTER.inlineDatum(), poolAddress(), 1, 1, "tx")
            .isEmpty(),
        "treasury A above coin reserve rejects");
    assertTrue(
        DEF.decodePool(
                new MultiAsset(assetBTreasuryOverflow),
                AFTER.coin(),
                AFTER.inlineDatum(),
                poolAddress(),
                1,
                1,
                "tx")
            .isEmpty(),
        "treasury B equal to native asset reserve rejects");
  }

  @Test
  void wrongRequestHashDuplicateDatumAssetsAndMissingDatumReserveReject() {
    byte[] wrongRequestHash = new byte[28];
    for (int i = 0; i < wrongRequestHash.length; i++) {
      wrongRequestHash[i] = (byte) (0xa0 + i);
    }
    AssetId missingAsset =
        asset("22222222222222222222222222222222222222222222222222222222", "4d495353");

    assertTrue(
        DEF.decodePool(
                AFTER.value(),
                AFTER.coin(),
                compactPoolDatum(wrongRequestHash, Optional.empty(), Optional.of(AFTER.assetB())),
                poolAddress(),
                1,
                1,
                "tx")
            .isEmpty(),
        "compact WingRiders pool datum must name the registered request validator");
    assertTrue(
        DEF.decodePool(
                AFTER.value(),
                AFTER.coin(),
                compactPoolDatum(requestCredentialHash(), Optional.empty(), Optional.empty()),
                poolAddress(),
                1,
                1,
                "tx")
            .isEmpty(),
        "duplicate datum assets must not decode as a pool");
    assertTrue(
        DEF.decodePool(
                AFTER.value(),
                AFTER.coin(),
                compactPoolDatum(
                    requestCredentialHash(), Optional.empty(), Optional.of(missingAsset)),
                poolAddress(),
                1,
                1,
                "tx")
            .isEmpty(),
        "datum asset names must be backed by the pool UTxO reserve value");
  }

  @Test
  void validPoolIdentityWithoutInlineDatumFailsClosed() {
    assertTrue(
        DEF.decodePool(AFTER.value(), AFTER.coin(), null, poolAddress(), 1, 1, "tx").isEmpty(),
        "WingRiders pool rows need inline datum to decode reserves");
  }

  @Test
  void stableswapPolicyIsNotRegisteredAsWingRidersConstantProduct() {
    AssetId stableValidity =
        asset("980e8c567670d34d4ec13a0c3b6de6199f260ae5dc9dc9e867bc5c93", "4c");
    AssetId stableLp =
        asset(
            "980e8c567670d34d4ec13a0c3b6de6199f260ae5dc9dc9e867bc5c93",
            "8a6d657393de1cd4eb05cbc3de55530fd11e2dca6a01a8f61cb874061c36");

    assertTrue(
        DexRegistry.mainnet()
            .poolDexOf(
                new MultiAsset(Map.of(stableValidity, BigInteger.ONE, stableLp, BigInteger.ONE)))
            .isEmpty());
  }

  @Test
  void realStableswapPoolFixtureIsNotConstantProductCoverage() {
    assertTrue(DexRegistry.mainnet().poolDexOf(STABLESWAP.value()).isEmpty());
    assertTrue(DEF.poolIdOf(STABLESWAP.value()).isEmpty());
    assertTrue(
        DEF.decodePool(
                STABLESWAP.value(),
                STABLESWAP.coin(),
                STABLESWAP.inlineDatum(),
                scriptAddress(STABLESWAP.paymentCredential()),
                STABLESWAP.slot(),
                STABLESWAP.blockNo(),
                STABLESWAP.txId())
            .isEmpty());
  }

  private static PoolState decode(PoolFixture fixture) {
    PoolState p =
        DEF.decodePool(
                fixture.value(),
                fixture.coin(),
                fixture.inlineDatum(),
                poolAddress(),
                fixture.slot(),
                fixture.blockNo(),
                fixture.txId())
            .orElseThrow();
    assertEquals(fixture.expectedReserveA(), p.reserveA());
    assertEquals(fixture.expectedReserveB(), p.reserveB());
    return p;
  }

  private static PoolFixture loadPool(String resource) {
    Properties p = load(resource);
    Optional<AssetId> assetB = assetRef(p, "asset_b");
    return new PoolFixture(
        required(p, "tx_id"),
        longValue(p, "output_index"),
        longValue(p, "coin"),
        hex(p, "inline_datum"),
        longValue(p, "block_no"),
        asset(p, "validity_token"),
        asset(p, "lp_token"),
        assetB.orElseThrow(),
        bigInt(p, "asset_b_quantity"),
        bigInt(p, "treasury_a"),
        bigInt(p, "treasury_b"),
        bigInt(p, "expected_reserve_a"),
        bigInt(p, "expected_reserve_b"));
  }

  private static ScoopFixture loadScoop(String resource) {
    Properties p = load(resource);
    return new ScoopFixture(
        bigInt(p, "expected_delta_reserve_a"), bigInt(p, "expected_delta_reserve_b"));
  }

  private static RawPoolFixture loadRawPool(String resource) {
    Properties p = load(resource);
    return new RawPoolFixture(
        required(p, "tx_id"),
        longValue(p, "coin"),
        hex(p, "payment_credential"),
        hex(p, "inline_datum"),
        longValue(p, "block_no"),
        asset(p, "validity_token"),
        asset(p, "asset_a"),
        asset(p, "asset_b"));
  }

  private static Map<AssetId, BigInteger> withExtra(MultiAsset value, AssetId extra) {
    Map<AssetId, BigInteger> out = new LinkedHashMap<>(value.quantities());
    out.put(extra, BigInteger.ONE);
    return out;
  }

  private static byte[] compactPoolDatum(
      byte[] requestHash, Optional<AssetId> assetA, Optional<AssetId> assetB) {
    CborWriter w = new CborWriter();
    w.writeTag(121).writeArrayHeader(2);
    w.writeBytes(requestHash);
    w.writeTag(121).writeArrayHeader(4);
    writeAssetPair(w, assetA, assetB);
    w.writeUInt(1);
    w.writeUInt(0);
    w.writeUInt(0);
    return w.toByteArray();
  }

  private static void writeAssetPair(
      CborWriter w, Optional<AssetId> assetA, Optional<AssetId> assetB) {
    w.writeTag(121).writeArrayHeader(2);
    writeAsset(w, assetA);
    writeAsset(w, assetB);
  }

  private static void writeAsset(CborWriter w, Optional<AssetId> asset) {
    w.writeTag(121).writeArrayHeader(2);
    if (asset.isEmpty()) {
      w.writeBytes(new byte[0]).writeBytes(new byte[0]);
    } else {
      w.writeBytes(asset.get().policyId()).writeBytes(asset.get().assetName());
    }
  }

  private static byte[] poolAddress() {
    return scriptAddress(HEX.parseHex(WingRidersV2.POOL_CRED_HEX));
  }

  private static byte[] requestCredentialHash() {
    return HEX.parseHex(WingRidersV2.REQUEST_CRED_HEX);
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
    return new AssetId(HEX.parseHex(policyHex), HEX.parseHex(nameHex));
  }

  private static Properties load(String resource) {
    Properties p = new Properties();
    try (InputStream in = WingRidersV2PoolDecoderTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + resource, e);
    }
    return p;
  }

  private static byte[] hex(Properties p, String key) {
    return HEX.parseHex(required(p, key));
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

  private record PoolFixture(
      String txId,
      long outputIndex,
      long coin,
      byte[] inlineDatum,
      long blockNo,
      AssetId validityToken,
      AssetId lpToken,
      AssetId assetB,
      BigInteger assetBQuantity,
      BigInteger treasuryA,
      BigInteger treasuryB,
      BigInteger expectedReserveA,
      BigInteger expectedReserveB) {
    long slot() {
      return 0;
    }

    String lpTokenNameHex() {
      return HEX.formatHex(lpToken.assetName());
    }

    MultiAsset value() {
      Map<AssetId, BigInteger> quantities = new LinkedHashMap<>();
      quantities.put(validityToken, BigInteger.ONE);
      quantities.put(lpToken, BigInteger.ONE);
      quantities.put(assetB, assetBQuantity);
      return new MultiAsset(quantities);
    }
  }

  private record ScoopFixture(BigInteger expectedDeltaReserveA, BigInteger expectedDeltaReserveB) {}

  private record RawPoolFixture(
      String txId,
      long coin,
      byte[] paymentCredential,
      byte[] inlineDatum,
      long blockNo,
      AssetId validityToken,
      AssetId assetA,
      AssetId assetB) {
    long slot() {
      return 0;
    }

    MultiAsset value() {
      return new MultiAsset(
          Map.of(validityToken, BigInteger.ONE, assetA, BigInteger.ONE, assetB, BigInteger.ONE));
    }
  }
}
