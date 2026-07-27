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
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.index.http.DexApi;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Splash current CFMM v5/v6 local pool decoder against pinned live fixtures. */
final class SplashCurrentCfmmPoolDecoderTest {

  private static final SplashCurrentCfmm DEF = new SplashCurrentCfmm();
  private static final BigInteger NEGATIVE = BigInteger.valueOf(-1);

  @Test
  void liveCfmmV5AndV6PoolsDecodeGrossReservesAndFees() {
    for (SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture : currentCfmmFixtures()) {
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
    for (SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture : currentCfmmFixtures()) {
      assertEquals(
          fixture.poolId(), DEF.poolIdOf(fixture.value()).orElseThrow(), fixture.surface());
      assertTrue(DexRegistry.mainnet().poolDexOf(fixture.value()).isEmpty(), fixture.surface());
    }
    assertTrue(
        DexRegistry.mainnet().defs().stream().noneMatch(d -> d.dex() == Dex.SPLASH_CURRENT_CFMM));
  }

  @Test
  void broadPoolIdCandidateStillNeedsFullDecodeBoundaryToEmitRows() {
    DexRegistry localRegistry = SpectrumLegacyCfmmFixtureSupport.splashCurrentLocalRegistry();

    for (SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture : currentCfmmFixtures()) {
      MultiAsset candidateOnly = new MultiAsset(Map.of(extraAsset(), BigInteger.ONE));

      assertTrue(DEF.poolIdOf(candidateOnly).isPresent(), fixture.surface());
      assertTrue(localRegistry.poolDexOf(candidateOnly).isPresent(), fixture.surface());
      assertTrue(DexRegistry.mainnet().poolDexOf(candidateOnly).isEmpty(), fixture.surface());

      DexCntEnricher noDatum = new DexCntEnricher(localRegistry);
      assertNoDexRows(
          noDatum.enrich(
              block(
                  fixture.addressBytes(),
                  fixture.coin(),
                  candidateOnly,
                  null,
                  0x51,
                  fixture.blockNo())));

      DexCntEnricher missingBoundary = new DexCntEnricher(localRegistry);
      assertNoDexRows(
          missingBoundary.enrich(
              block(
                  fixture.addressBytes(),
                  fixture.coin(),
                  candidateOnly,
                  fixture.inlineDatum(),
                  0x52,
                  fixture.blockNo())));

      DexCntEnricher completeBoundary = new DexCntEnricher(localRegistry);
      DexCntEnricher.BlockDexRows rows = completeBoundary.enrich(fixture.block(0x53, 0x53));
      assertEquals(1, rows.pools().size(), fixture.surface());
      assertTrue(rows.swaps().isEmpty(), fixture.surface());
      assertTrue(rows.orderBookFills().isEmpty(), fixture.surface());
    }
  }

  @Test
  void wrongAddressMalformedDatumMissingReserveAndExtraAssetRejectForCurrentCfmmVersions() {
    for (SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture : currentCfmmFixtures()) {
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
              .isEmpty(),
          fixture.surface());
      assertTrue(
          DEF.decodePool(
                  fixture.value(),
                  fixture.coin(),
                  new byte[] {1, 2},
                  fixture.addressBytes(),
                  0,
                  fixture.blockNo(),
                  fixture.txId())
              .isEmpty(),
          fixture.surface());
      assertTrue(
          DEF.decodePool(
                  new MultiAsset(missingReserve),
                  fixture.coin(),
                  fixture.inlineDatum(),
                  fixture.addressBytes(),
                  0,
                  fixture.blockNo(),
                  fixture.txId())
              .isEmpty(),
          fixture.surface());
      assertTrue(
          DEF.decodePool(
                  new MultiAsset(extraAsset),
                  fixture.coin(),
                  fixture.inlineDatum(),
                  fixture.addressBytes(),
                  0,
                  fixture.blockNo(),
                  fixture.txId())
              .isEmpty(),
          fixture.surface());
    }
  }

  @Test
  void poolNftAndLiquidityTokenAreRequiredForCurrentCfmmVersions() {
    for (SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture : currentCfmmFixtures()) {
      Map<AssetId, BigInteger> missingPoolNft = new LinkedHashMap<>(fixture.value().quantities());
      missingPoolNft.remove(fixture.poolNft());
      Map<AssetId, BigInteger> duplicatePoolNft = new LinkedHashMap<>(fixture.value().quantities());
      duplicatePoolNft.put(fixture.poolNft(), BigInteger.TWO);
      Map<AssetId, BigInteger> missingLq = new LinkedHashMap<>(fixture.value().quantities());
      missingLq.remove(fixture.lqToken());

      assertTrue(DEF.poolIdOf(new MultiAsset(missingPoolNft)).isEmpty(), fixture.surface());
      assertTrue(DEF.poolIdOf(new MultiAsset(duplicatePoolNft)).isEmpty(), fixture.surface());
      assertTrue(
          DEF.decodePool(
                  new MultiAsset(missingLq),
                  fixture.coin(),
                  fixture.inlineDatum(),
                  fixture.addressBytes(),
                  0,
                  fixture.blockNo(),
                  fixture.txId())
              .isEmpty(),
          fixture.surface());
    }
  }

  @Test
  void nonPositiveReservesAndSystemAssetQuantitiesRejectForCurrentCfmm() {
    for (SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture : currentCfmmFixtures()) {
      Map<AssetId, BigInteger> zeroReserve = new LinkedHashMap<>(fixture.value().quantities());
      zeroReserve.put(fixture.assetY(), BigInteger.ZERO);
      Map<AssetId, BigInteger> negativeReserve = new LinkedHashMap<>(fixture.value().quantities());
      negativeReserve.put(fixture.assetY(), NEGATIVE);
      Map<AssetId, BigInteger> zeroLq = new LinkedHashMap<>(fixture.value().quantities());
      zeroLq.put(fixture.lqToken(), BigInteger.ZERO);
      Map<AssetId, BigInteger> negativeLq = new LinkedHashMap<>(fixture.value().quantities());
      negativeLq.put(fixture.lqToken(), NEGATIVE);
      Map<AssetId, BigInteger> zeroPoolNft = new LinkedHashMap<>(fixture.value().quantities());
      zeroPoolNft.put(fixture.poolNft(), BigInteger.ZERO);
      Map<AssetId, BigInteger> negativePoolNft = new LinkedHashMap<>(fixture.value().quantities());
      negativePoolNft.put(fixture.poolNft(), NEGATIVE);

      assertTrue(
          DEF.decodePool(
                  fixture.value(),
                  0,
                  fixture.inlineDatum(),
                  fixture.addressBytes(),
                  0,
                  fixture.blockNo(),
                  fixture.txId())
              .isEmpty(),
          fixture.surface());
      assertRejectsValue(fixture, new MultiAsset(zeroReserve));
      assertRejectsValue(fixture, new MultiAsset(negativeReserve));
      assertRejectsValue(fixture, new MultiAsset(zeroLq));
      assertRejectsValue(fixture, new MultiAsset(negativeLq));
      assertTrue(DEF.poolIdOf(new MultiAsset(zeroPoolNft)).isEmpty(), fixture.surface());
      assertTrue(DEF.poolIdOf(new MultiAsset(negativePoolNft)).isEmpty(), fixture.surface());
      assertRejectsValue(fixture, new MultiAsset(zeroPoolNft));
      assertRejectsValue(fixture, new MultiAsset(negativePoolNft));
    }
  }

  @Test
  void invalidFeeKeepNumeratorsReject() {
    SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture =
        SpectrumLegacyCfmmFixtureSupport.cfmmV5();
    SplashCfmmDatumDecoder.SplashCfmmDatum datum =
        new SplashCfmmDatumDecoder().decode(fixture.inlineDatum()).orElseThrow();

    for (BigInteger keep :
        List.of(
            BigInteger.ZERO,
            BigInteger.valueOf(100_001L),
            BigInteger.valueOf(Integer.MAX_VALUE).add(BigInteger.ONE))) {
      assertTrue(
          DEF.decodePool(
                  fixture.value(),
                  fixture.coin(),
                  cfmmDatum(datum, keep),
                  fixture.addressBytes(),
                  0,
                  fixture.blockNo(),
                  fixture.txId())
              .isEmpty(),
          "keep numerator " + keep + " must fail closed");
    }
  }

  @Test
  void negativeTreasuryRoyaltyAndLqBoundAccountingReject() {
    SpectrumLegacyCfmmFixtureSupport.PoolFixture v5 = SpectrumLegacyCfmmFixtureSupport.cfmmV5();
    SplashCfmmDatumDecoder.SplashCfmmDatum v5Datum =
        new SplashCfmmDatumDecoder().decode(v5.inlineDatum()).orElseThrow();

    assertRejects(v5, cfmmDatum(v5Datum, null, NEGATIVE, null, null, null, null, null, null, null));
    assertRejects(v5, cfmmDatum(v5Datum, null, null, NEGATIVE, null, null, null, null, null, null));
    assertRejects(v5, cfmmDatum(v5Datum, null, null, null, NEGATIVE, null, null, null, null, null));
    assertRejects(v5, cfmmDatum(v5Datum, null, null, null, null, null, null, null, null, NEGATIVE));

    SpectrumLegacyCfmmFixtureSupport.PoolFixture v6 = SpectrumLegacyCfmmFixtureSupport.cfmmV6();
    SplashCfmmDatumDecoder.SplashCfmmDatum v6Datum =
        new SplashCfmmDatumDecoder().decode(v6.inlineDatum()).orElseThrow();

    assertRejects(v6, cfmmDatum(v6Datum, null, null, null, null, NEGATIVE, null, null, null, null));
    assertRejects(v6, cfmmDatum(v6Datum, null, null, null, null, null, NEGATIVE, null, null, null));
    assertRejects(v6, cfmmDatum(v6Datum, null, null, null, null, null, null, NEGATIVE, null, null));
    assertRejects(v6, cfmmDatum(v6Datum, null, null, null, null, null, null, null, NEGATIVE, null));
  }

  @Test
  void sameAssetDatumRejectsForCurrentCfmmVersions() {
    for (SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture : currentCfmmFixtures()) {
      SplashCfmmDatumDecoder.SplashCfmmDatum datum =
          new SplashCfmmDatumDecoder().decode(fixture.inlineDatum()).orElseThrow();

      assertRejects(
          fixture,
          cfmmDatum(datum, null, null, null, null, null, null, null, null, null, datum.assetX()));
    }
  }

  @Test
  void localRowsReachEnricherAndApiButReserveDeltaTradesStayDisabled() {
    assertLocalRowsReachEnricherAndApiButReserveDeltaTradesStayDisabled(
        SpectrumLegacyCfmmFixtureSupport.cfmmV5(), 0x70);
  }

  @Test
  void cfmmV6LocalRowsReachEnricherAndApiButReserveDeltaTradesStayDisabled() {
    assertLocalRowsReachEnricherAndApiButReserveDeltaTradesStayDisabled(
        SpectrumLegacyCfmmFixtureSupport.cfmmV6(), 0x76);
  }

  private static void assertLocalRowsReachEnricherAndApiButReserveDeltaTradesStayDisabled(
      SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture, int hashBase) {
    DexRegistry localRegistry = SpectrumLegacyCfmmFixtureSupport.splashCurrentLocalRegistry();
    DexCntEnricher enricher = new DexCntEnricher(localRegistry);

    DexCntEnricher.BlockDexRows rows = enricher.enrich(fixture.block(hashBase, hashBase));

    assertEquals(1, rows.pools().size());
    assertEquals(Dex.SPLASH_CURRENT_CFMM, rows.pools().getFirst().dex());
    assertTrue(rows.swaps().isEmpty());
    assertTrue(rows.orderBookFills().isEmpty());

    DexPoolTracker poolTracker =
        new DexPoolTracker(localRegistry, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
    DexTradeTracker tradeTracker =
        new DexTradeTracker(localRegistry, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
    poolTracker.apply(fixture.block(hashBase + 1, hashBase + 1));
    tradeTracker.apply(fixture.block(hashBase + 1, hashBase + 1));

    DexApi api = new DexApi(poolTracker, tradeTracker);
    String pools = api.pools();
    assertTrue(pools.contains("\"dex\":\"SPLASH_CURRENT_CFMM\""), pools);
    assertTrue(pools.contains("\"pool_id\":\"" + fixture.poolId() + "\""), pools);
    assertTrue(pools.contains("\"fee_numerator\":" + (100_000 - fixture.apiPoolFeeNumX())), pools);
    assertEquals("[]", api.volumes(), "current Splash CFMM local rows do not imply swap rows");

    SpectrumLegacyCfmmFixtureSupport.PoolFixture changed =
        fixture.withBalances(
            fixture.coin() + 10_000_000L, fixture.assetYQuantity().subtract(BigInteger.TEN));
    DexCntEnricher.BlockDexRows secondRows =
        enricher.enrich(changed.block(hashBase + 2, hashBase + 2));
    assertEquals(1, secondRows.pools().size());
    assertTrue(
        secondRows.swaps().isEmpty(), "reserve-delta trades are disabled for Splash current");
  }

  @Test
  void localRegistryKeepsLegacyAndWeightedFamiliesOutOfCurrentCfmmDecoder() {
    DexRegistry localRegistry = SpectrumLegacyCfmmFixtureSupport.splashCurrentLocalRegistry();

    for (SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture :
        List.of(
            SpectrumLegacyCfmmFixtureSupport.legacyCfmmV1(),
            SpectrumLegacyCfmmFixtureSupport.weightedV2())) {
      DexCntEnricher.BlockDexRows rows =
          new DexCntEnricher(localRegistry).enrich(fixture.block(0x73, 0x73));

      assertTrue(rows.pools().isEmpty(), fixture.surface());
      assertTrue(rows.swaps().isEmpty(), fixture.surface());
      assertTrue(rows.orderBookFills().isEmpty(), fixture.surface());
    }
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

  private static List<SpectrumLegacyCfmmFixtureSupport.PoolFixture> currentCfmmFixtures() {
    return List.of(
        SpectrumLegacyCfmmFixtureSupport.cfmmV5(), SpectrumLegacyCfmmFixtureSupport.cfmmV6());
  }

  private static void assertNoDexRows(DexCntEnricher.BlockDexRows rows) {
    assertTrue(rows.pools().isEmpty());
    assertTrue(rows.swaps().isEmpty());
    assertTrue(rows.orderBookFills().isEmpty());
  }

  private static IngestBlock block(
      byte[] address, long coin, MultiAsset value, byte[] inlineDatum, int hashFill, long blockNo) {
    Transaction.Output out =
        new Transaction.Output(
            address,
            new Transaction.Value(coin, KalxasFixtures.toLedger(value)),
            0,
            0,
            null,
            inlineDatum == null ? null : new Transaction.Output.OutputDatum(null, inlineDatum));
    return new IngestBlock(
        Fixtures.point(blockNo, hashFill),
        blockNo,
        List.of(Fixtures.btx(Fixtures.tx(hashFill, List.of(), List.of(out)))));
  }

  private static void assertRejects(
      SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture, byte[] inlineDatum) {
    assertTrue(
        DEF.decodePool(
                fixture.value(),
                fixture.coin(),
                inlineDatum,
                fixture.addressBytes(),
                0,
                fixture.blockNo(),
                fixture.txId())
            .isEmpty());
  }

  private static void assertRejectsValue(
      SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture, MultiAsset value) {
    assertTrue(
        DEF.decodePool(
                value,
                fixture.coin(),
                fixture.inlineDatum(),
                fixture.addressBytes(),
                0,
                fixture.blockNo(),
                fixture.txId())
            .isEmpty(),
        fixture.surface());
  }

  private static byte[] cfmmDatum(
      SplashCfmmDatumDecoder.SplashCfmmDatum datum, BigInteger poolFeeNumerator) {
    return cfmmDatum(datum, poolFeeNumerator, null, null, null, null, null, null, null, null);
  }

  private static byte[] cfmmDatum(
      SplashCfmmDatumDecoder.SplashCfmmDatum datum,
      BigInteger poolFeeNumerator,
      BigInteger treasuryFee,
      BigInteger treasuryX,
      BigInteger treasuryY,
      BigInteger royaltyFee,
      BigInteger royaltyX,
      BigInteger royaltyY,
      BigInteger royaltyNonce,
      BigInteger poolLqBound) {
    return cfmmDatum(
        datum,
        poolFeeNumerator,
        treasuryFee,
        treasuryX,
        treasuryY,
        royaltyFee,
        royaltyX,
        royaltyY,
        royaltyNonce,
        poolLqBound,
        null);
  }

  private static byte[] cfmmDatum(
      SplashCfmmDatumDecoder.SplashCfmmDatum datum,
      BigInteger poolFeeNumerator,
      BigInteger treasuryFee,
      BigInteger treasuryX,
      BigInteger treasuryY,
      BigInteger royaltyFee,
      BigInteger royaltyX,
      BigInteger royaltyY,
      BigInteger royaltyNonce,
      BigInteger poolLqBound,
      SplashCfmmDatumDecoder.AssetRef assetY) {
    CborWriter w = new CborWriter();
    boolean v6 = "v6".equals(datum.version());
    writeConstr(w, 0, v6 ? 15 : 11);
    writeAssetRef(w, datum.poolNft());
    writeAssetRef(w, datum.assetX());
    writeAssetRef(w, assetY == null ? datum.assetY() : assetY);
    writeAssetRef(w, datum.lqToken());
    w.writeInteger(poolFeeNumerator == null ? datum.poolFeeNumerator() : poolFeeNumerator);
    w.writeInteger(treasuryFee == null ? datum.treasuryFee() : treasuryFee);
    if (v6) {
      w.writeInteger(royaltyFee == null ? datum.royaltyFee() : royaltyFee);
    }
    w.writeInteger(treasuryX == null ? datum.treasuryX() : treasuryX);
    w.writeInteger(treasuryY == null ? datum.treasuryY() : treasuryY);
    if (v6) {
      w.writeInteger(royaltyX == null ? datum.royaltyX() : royaltyX);
      w.writeInteger(royaltyY == null ? datum.royaltyY() : royaltyY);
      writeStakingCredential(w, datum.stakingCredential());
      w.writeBytes(datum.tailBytes());
      w.writeBytes(datum.royaltyPk());
      w.writeInteger(royaltyNonce == null ? datum.royaltyNonce() : royaltyNonce);
    } else {
      writeStakingCredential(w, datum.stakingCredential());
      w.writeInteger(poolLqBound == null ? datum.poolLqBound() : poolLqBound);
      w.writeBytes(datum.tailBytes());
    }
    return w.toByteArray();
  }

  private static void writeAssetRef(CborWriter w, SplashCfmmDatumDecoder.AssetRef asset) {
    writeConstr(w, 0, 2);
    if (asset.isAda()) {
      w.writeBytes(new byte[0]).writeBytes(new byte[0]);
    } else {
      AssetId id = asset.asset().orElseThrow();
      w.writeBytes(id.policyId()).writeBytes(id.assetName());
    }
  }

  private static void writeStakingCredential(CborWriter w, byte[] credential) {
    w.writeArrayHeader(1);
    writeConstr(w, 0, 1);
    writeConstr(w, 1, 1);
    w.writeBytes(credential);
  }

  private static void writeConstr(CborWriter w, long alternative, long fields) {
    w.writeTag(121 + alternative).writeArrayHeader(fields);
  }

  private static AssetId extraAsset() {
    byte[] policy = new byte[28];
    policy[0] = 0x11;
    return new AssetId(policy, new byte[] {0x58});
  }
}
