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

/** Splash/Spectrum weighted v2 local pool decoder against a pinned live fixture. */
final class SplashWeightedV2PoolDecoderTest {

  private static final SplashWeightedV2 DEF = new SplashWeightedV2();
  private static final BigInteger NEGATIVE = BigInteger.valueOf(-1);

  @Test
  void liveWeightedV2PoolDecodesGrossReservesAndFees() {
    SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture =
        SpectrumLegacyCfmmFixtureSupport.weightedV2();

    PoolState p = decode(fixture);

    assertEquals(Dex.SPLASH_WEIGHTED_V2, p.dex());
    assertEquals(fixture.poolId(), p.poolId());
    assertTrue(p.isAdaA(), "datum side X is ADA");
    assertEquals(BigInteger.valueOf(fixture.coin()), p.reserveA());
    assertEquals(fixture.assetY(), p.assetB().orElseThrow());
    assertEquals(fixture.assetYQuantity(), p.reserveB());
    assertEquals(100_000 - fixture.apiPoolFeeNumX(), p.feeNumerator());
    assertEquals(100_000, p.feeDenominator());
    assertFalse(p.hasDirectionalFees());
    assertEquals(fixture.blockNo(), p.blockNo());
    assertEquals(fixture.txId(), p.txId());
  }

  @Test
  void localDecoderIdentifiesFixtureButMainnetRegistryStaysSilent() {
    SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture =
        SpectrumLegacyCfmmFixtureSupport.weightedV2();

    assertEquals(fixture.poolId(), DEF.poolIdOf(fixture.value()).orElseThrow());
    assertTrue(DexRegistry.mainnet().poolDexOf(fixture.value()).isEmpty());
    assertTrue(
        DexRegistry.mainnet().defs().stream().noneMatch(d -> d.dex() == Dex.SPLASH_WEIGHTED_V2));
  }

  @Test
  void broadPoolIdCandidateStillNeedsFullDecodeBoundaryToEmitRows() {
    SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture =
        SpectrumLegacyCfmmFixtureSupport.weightedV2();
    DexRegistry localRegistry = SpectrumLegacyCfmmFixtureSupport.splashWeightedLocalRegistry();
    MultiAsset candidateOnly = new MultiAsset(Map.of(extraAsset(), BigInteger.ONE));

    assertTrue(DEF.poolIdOf(candidateOnly).isPresent());
    assertTrue(localRegistry.poolDexOf(candidateOnly).isPresent());
    assertTrue(DexRegistry.mainnet().poolDexOf(candidateOnly).isEmpty());

    DexCntEnricher noDatum = new DexCntEnricher(localRegistry);
    assertNoDexRows(
        noDatum.enrich(
            block(
                fixture.addressBytes(),
                fixture.coin(),
                candidateOnly,
                null,
                0x61,
                fixture.blockNo())));

    DexCntEnricher missingBoundary = new DexCntEnricher(localRegistry);
    assertNoDexRows(
        missingBoundary.enrich(
            block(
                fixture.addressBytes(),
                fixture.coin(),
                candidateOnly,
                fixture.inlineDatum(),
                0x62,
                fixture.blockNo())));

    DexCntEnricher completeBoundary = new DexCntEnricher(localRegistry);
    DexCntEnricher.BlockDexRows rows = completeBoundary.enrich(fixture.block(0x63, 0x63));
    assertEquals(1, rows.pools().size());
    assertTrue(rows.swaps().isEmpty());
    assertTrue(rows.orderBookFills().isEmpty());
  }

  @Test
  void wrongAddressMalformedDatumMissingReserveAndExtraAssetReject() {
    SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture =
        SpectrumLegacyCfmmFixtureSupport.weightedV2();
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
            .isEmpty());
    assertTrue(
        DEF.decodePool(
                fixture.value(),
                fixture.coin(),
                new byte[] {1, 2},
                fixture.addressBytes(),
                0,
                fixture.blockNo(),
                fixture.txId())
            .isEmpty());
    assertTrue(
        DEF.decodePool(
                new MultiAsset(missingReserve),
                fixture.coin(),
                fixture.inlineDatum(),
                fixture.addressBytes(),
                0,
                fixture.blockNo(),
                fixture.txId())
            .isEmpty());
    assertTrue(
        DEF.decodePool(
                new MultiAsset(extraAsset),
                fixture.coin(),
                fixture.inlineDatum(),
                fixture.addressBytes(),
                0,
                fixture.blockNo(),
                fixture.txId())
            .isEmpty());
  }

  @Test
  void poolNftAndLiquidityTokenAreRequired() {
    SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture =
        SpectrumLegacyCfmmFixtureSupport.weightedV2();
    Map<AssetId, BigInteger> missingPoolNft = new LinkedHashMap<>(fixture.value().quantities());
    missingPoolNft.remove(fixture.poolNft());
    Map<AssetId, BigInteger> duplicatePoolNft = new LinkedHashMap<>(fixture.value().quantities());
    duplicatePoolNft.put(fixture.poolNft(), BigInteger.TWO);
    Map<AssetId, BigInteger> missingLq = new LinkedHashMap<>(fixture.value().quantities());
    missingLq.remove(fixture.lqToken());

    assertTrue(DEF.poolIdOf(new MultiAsset(missingPoolNft)).isEmpty());
    assertTrue(DEF.poolIdOf(new MultiAsset(duplicatePoolNft)).isEmpty());
    assertTrue(
        DEF.decodePool(
                new MultiAsset(missingLq),
                fixture.coin(),
                fixture.inlineDatum(),
                fixture.addressBytes(),
                0,
                fixture.blockNo(),
                fixture.txId())
            .isEmpty());
  }

  @Test
  void nonPositiveReservesAndSystemAssetQuantitiesRejectForWeightedV2() {
    SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture =
        SpectrumLegacyCfmmFixtureSupport.weightedV2();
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
            .isEmpty());
    assertRejectsValue(fixture, new MultiAsset(zeroReserve));
    assertRejectsValue(fixture, new MultiAsset(negativeReserve));
    assertRejectsValue(fixture, new MultiAsset(zeroLq));
    assertRejectsValue(fixture, new MultiAsset(negativeLq));
    assertTrue(DEF.poolIdOf(new MultiAsset(zeroPoolNft)).isEmpty());
    assertTrue(DEF.poolIdOf(new MultiAsset(negativePoolNft)).isEmpty());
    assertRejectsValue(fixture, new MultiAsset(zeroPoolNft));
    assertRejectsValue(fixture, new MultiAsset(negativePoolNft));
  }

  @Test
  void invalidFeeKeepNumeratorsReject() {
    SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture =
        SpectrumLegacyCfmmFixtureSupport.weightedV2();
    SplashWeightedDatumDecoder.SplashWeightedDatum datum =
        new SplashWeightedDatumDecoder().decode(fixture.inlineDatum()).orElseThrow();

    for (BigInteger keep :
        List.of(
            BigInteger.ZERO,
            BigInteger.valueOf(100_001L),
            BigInteger.valueOf(Integer.MAX_VALUE).add(BigInteger.ONE))) {
      assertTrue(
          DEF.decodePool(
                  fixture.value(),
                  fixture.coin(),
                  weightedDatum(datum, keep),
                  fixture.addressBytes(),
                  0,
                  fixture.blockNo(),
                  fixture.txId())
              .isEmpty(),
          "keep numerator " + keep + " must fail closed");
    }
  }

  @Test
  void negativeTreasuryAccountingRejects() {
    SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture =
        SpectrumLegacyCfmmFixtureSupport.weightedV2();
    SplashWeightedDatumDecoder.SplashWeightedDatum datum =
        new SplashWeightedDatumDecoder().decode(fixture.inlineDatum()).orElseThrow();

    assertRejects(fixture, weightedDatum(datum, null, NEGATIVE, null, null, null));
    assertRejects(fixture, weightedDatum(datum, null, null, NEGATIVE, null, null));
    assertRejects(fixture, weightedDatum(datum, null, null, null, NEGATIVE, null));
  }

  @Test
  void sameAssetDatumRejects() {
    SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture =
        SpectrumLegacyCfmmFixtureSupport.weightedV2();
    SplashWeightedDatumDecoder.SplashWeightedDatum datum =
        new SplashWeightedDatumDecoder().decode(fixture.inlineDatum()).orElseThrow();

    assertRejects(fixture, weightedDatum(datum, null, null, null, null, datum.assetX()));
  }

  @Test
  void localRowsReachEnricherAndApiButReserveDeltaTradesStayDisabled() {
    SpectrumLegacyCfmmFixtureSupport.PoolFixture weighted =
        SpectrumLegacyCfmmFixtureSupport.weightedV2();
    DexRegistry localRegistry = SpectrumLegacyCfmmFixtureSupport.splashWeightedLocalRegistry();
    DexCntEnricher enricher = new DexCntEnricher(localRegistry);

    DexCntEnricher.BlockDexRows rows = enricher.enrich(weighted.block(0x7B, 0x7B));

    assertEquals(1, rows.pools().size());
    assertEquals(Dex.SPLASH_WEIGHTED_V2, rows.pools().getFirst().dex());
    assertTrue(rows.swaps().isEmpty());
    assertTrue(rows.orderBookFills().isEmpty());

    DexPoolTracker poolTracker =
        new DexPoolTracker(localRegistry, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
    DexTradeTracker tradeTracker =
        new DexTradeTracker(localRegistry, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
    poolTracker.apply(weighted.block(0x7C, 0x7C));
    tradeTracker.apply(weighted.block(0x7C, 0x7C));

    DexApi api = new DexApi(poolTracker, tradeTracker);
    String pools = api.pools();
    assertTrue(pools.contains("\"dex\":\"SPLASH_WEIGHTED_V2\""), pools);
    assertTrue(pools.contains("\"pool_id\":\"" + weighted.poolId() + "\""), pools);
    assertTrue(pools.contains("\"fee_numerator\":" + (100_000 - weighted.apiPoolFeeNumX())), pools);
    assertEquals("[]", api.volumes(), "weighted v2 local rows do not imply swap rows");

    SpectrumLegacyCfmmFixtureSupport.PoolFixture changed =
        weighted.withBalances(
            weighted.coin() + 10_000_000L, weighted.assetYQuantity().subtract(BigInteger.TEN));
    DexCntEnricher.BlockDexRows secondRows = enricher.enrich(changed.block(0x7D, 0x7D));
    assertEquals(1, secondRows.pools().size());
    assertTrue(secondRows.swaps().isEmpty(), "reserve-delta trades are disabled for weighted v2");
  }

  @Test
  void localRegistryKeepsCfmmFamiliesOutOfWeightedDecoder() {
    DexRegistry localRegistry = SpectrumLegacyCfmmFixtureSupport.splashWeightedLocalRegistry();

    for (SpectrumLegacyCfmmFixtureSupport.PoolFixture fixture :
        List.of(
            SpectrumLegacyCfmmFixtureSupport.legacyCfmmV1(),
            SpectrumLegacyCfmmFixtureSupport.cfmmV5(),
            SpectrumLegacyCfmmFixtureSupport.cfmmV6())) {
      DexCntEnricher.BlockDexRows rows =
          new DexCntEnricher(localRegistry).enrich(fixture.block(0x7E, 0x7E));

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
            .isEmpty());
  }

  private static byte[] weightedDatum(
      SplashWeightedDatumDecoder.SplashWeightedDatum datum, BigInteger poolFeeNumerator) {
    return weightedDatum(datum, poolFeeNumerator, null, null, null, null);
  }

  private static byte[] weightedDatum(
      SplashWeightedDatumDecoder.SplashWeightedDatum datum,
      BigInteger poolFeeNumerator,
      BigInteger treasuryFee,
      BigInteger treasuryX,
      BigInteger treasuryY,
      SplashWeightedDatumDecoder.AssetRef assetY) {
    CborWriter w = new CborWriter();
    writeConstr(w, 0, 10);
    writeAssetRef(w, datum.poolNft());
    writeAssetRef(w, datum.assetX());
    writeAssetRef(w, assetY == null ? datum.assetY() : assetY);
    writeAssetRef(w, datum.lqToken());
    w.writeInteger(poolFeeNumerator == null ? datum.poolFeeNumerator() : poolFeeNumerator);
    w.writeInteger(treasuryFee == null ? datum.treasuryFee() : treasuryFee);
    w.writeInteger(treasuryX == null ? datum.treasuryX() : treasuryX);
    w.writeInteger(treasuryY == null ? datum.treasuryY() : treasuryY);
    writeStakingCredential(w, datum.stakingCredential());
    w.writeBytes(datum.tailBytes());
    return w.toByteArray();
  }

  private static void writeAssetRef(CborWriter w, SplashWeightedDatumDecoder.AssetRef asset) {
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
