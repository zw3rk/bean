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
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.dex.pending.PendingDexOrder;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.InMemoryIndex.MetadataEntry;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.OutputRef;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.ScriptEntry;
import com.zw3rk.bean.index.TxRecord;
import com.zw3rk.bean.index.ingest.ChainEvent;
import com.zw3rk.bean.index.ingest.ChainEventBus;
import com.zw3rk.bean.index.ingest.IndexIngestor;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** MuesliSwap AMM pool decoding from live fixture seeds. */
final class MuesliSwapAmmPoolDecoderTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final MuesliSwapAmm DEF = new MuesliSwapAmm();
  private static final PoolFixture POOL_BEFORE =
      loadPool("/dex/muesliswap/amm/pool-muesliswaptestpool-before-6cba.properties");
  private static final PoolFixture POOL =
      loadPool("/dex/muesliswap/amm/pool-muesliswaptestpool-6cba.properties");
  private static final SwapFixture POOL_SWAP =
      loadSwap("/dex/muesliswap/amm/swap-muesliswaptestpool-6cba.properties");
  private static final PoolFixture WORLD_MOBILE_BEFORE =
      loadPool("/dex/muesliswap/amm/pool-worldmobile-before-2812.properties");
  private static final PoolFixture WORLD_MOBILE_AFTER =
      loadPool("/dex/muesliswap/amm/pool-worldmobile-after-2812.properties");
  private static final SwapFixture WORLD_MOBILE_SWAP =
      loadSwap("/dex/muesliswap/amm/swap-worldmobile-2812.properties");
  private static final BatchOrderFixture BATCH_ORDER =
      loadBatchOrder("/dex/muesliswap/amm/batch-order-a6cf.properties");
  private static final PoolFixture WORLD_MOBILE_WITHDRAW_BEFORE =
      loadPool("/dex/muesliswap/amm/pool-worldmobile-withdraw-before-1750.properties");
  private static final PoolFixture WORLD_MOBILE_WITHDRAW_AFTER =
      loadPool("/dex/muesliswap/amm/pool-worldmobile-withdraw-after-1750.properties");
  private static final BatchOrderFixture WORLD_MOBILE_WITHDRAW_ORDER =
      loadBatchOrder("/dex/muesliswap/amm/batch-order-withdraw-worldmobile-c4ba.properties");
  private static final NonSwapFixture WORLD_MOBILE_WITHDRAW =
      loadNonSwap("/dex/muesliswap/amm/withdraw-worldmobile-1750.properties");
  private static final PoolFixture SUNDAE_DEPOSIT_BEFORE =
      loadPool("/dex/muesliswap/amm/pool-sundae-deposit-before-7169.properties");
  private static final PoolFixture SUNDAE_DEPOSIT_AFTER =
      loadPool("/dex/muesliswap/amm/pool-sundae-deposit-after-7169.properties");
  private static final BatchOrderFixture SUNDAE_DEPOSIT_ORDER =
      loadBatchOrder("/dex/muesliswap/amm/batch-order-deposit-sundae-fae7.properties");
  private static final NonSwapFixture SUNDAE_DEPOSIT =
      loadNonSwap("/dex/muesliswap/amm/deposit-sundae-7169.properties");

  @Test
  void livePoolDatumDecodesPoolIdFeeAndReserves() {
    PoolState p = decode(POOL);

    assertEquals(Dex.MUESLISWAP_AMM, p.dex());
    assertEquals(POOL.poolNftNameHex(), p.poolId());
    assertTrue(p.isAdaA(), "datum side A is ADA");
    assertEquals(BigInteger.valueOf(POOL.coin()), p.reserveA());
    assertEquals(Optional.of(POOL.poolToken()), p.assetB());
    assertEquals(POOL.poolTokenQuantity(), p.reserveB());
    assertEquals(30, p.feeNumerator());
    assertEquals(10_000, p.feeDenominator());
    assertFalse(p.hasDirectionalFees());
  }

  @Test
  void localDecoderIdentifiesPoolButMainnetRegistryDoesNotExposeMuesliCoverage() {
    assertEquals(POOL.poolNftNameHex(), DEF.poolIdOf(POOL.value()).orElseThrow());
    assertTrue(DexRegistry.mainnet().poolDexOf(POOL.value()).isEmpty());
    assertTrue(DexRegistry.mainnet().defs().stream().noneMatch(d -> d.dex() == Dex.MUESLISWAP_AMM));
  }

  @Test
  void localRegistryCanEmitPoolRowButMainnetRegistryStaysSilent() {
    IngestBlock block = blockWithPoolOutput();

    assertTrue(new DexCntEnricher(DexRegistry.mainnet()).enrich(block).pools().isEmpty());

    DexCntEnricher.BlockDexRows rows =
        new DexCntEnricher(new DexRegistry(List.of(DEF))).enrich(block);
    assertEquals(1, rows.pools().size());
    assertEquals(Dex.MUESLISWAP_AMM, rows.pools().getFirst().dex());
    assertTrue(
        DexCntEnricher.poolStateRow("mainnet", rows.pools().getFirst())
            .contains("\"dex\":\"MUESLISWAP_AMM\""));
  }

  @Test
  void liveOldNewPoolVectorsProduceReserveDeltaSwaps() {
    assertReserveDeltaSwap(POOL_BEFORE, POOL, POOL_SWAP);
    assertReserveDeltaSwap(WORLD_MOBILE_BEFORE, WORLD_MOBILE_AFTER, WORLD_MOBILE_SWAP);
  }

  @Test
  void localTrackerAndEnricherEmitOldNewSwapVectors() {
    assertTrackerAndEnricherSwap(POOL_BEFORE, POOL, POOL_SWAP);
    assertTrackerAndEnricherSwap(WORLD_MOBILE_BEFORE, WORLD_MOBILE_AFTER, WORLD_MOBILE_SWAP);
  }

  @Test
  void liveNonSwapBatchOrderVectorsDoNotProduceReserveDeltaSwaps() {
    assertReserveDeltaNoSwap(
        WORLD_MOBILE_WITHDRAW_BEFORE, WORLD_MOBILE_WITHDRAW_AFTER, WORLD_MOBILE_WITHDRAW);
    assertBatchOrderDoesNotDecodeAsPool(WORLD_MOBILE_WITHDRAW_ORDER, WORLD_MOBILE_WITHDRAW.slot());
    assertReserveDeltaNoSwap(SUNDAE_DEPOSIT_BEFORE, SUNDAE_DEPOSIT_AFTER, SUNDAE_DEPOSIT);
    assertBatchOrderDoesNotDecodeAsPool(SUNDAE_DEPOSIT_ORDER, SUNDAE_DEPOSIT.slot());
  }

  @Test
  void localTrackerAndEnricherDoNotEmitNonSwapBatchOrdersAsSwaps() {
    assertTrackerAndEnricherNoSwap(
        WORLD_MOBILE_WITHDRAW_BEFORE, WORLD_MOBILE_WITHDRAW_AFTER, WORLD_MOBILE_WITHDRAW);
    assertTrackerAndEnricherNoSwap(SUNDAE_DEPOSIT_BEFORE, SUNDAE_DEPOSIT_AFTER, SUNDAE_DEPOSIT);
  }

  @Test
  void syntheticOneSideDepositReserveMovementDoesNotProduceSwap() {
    PoolFixture after =
        oneSideAdaDepositAfter(POOL_BEFORE, "33".repeat(32), POOL_BEFORE.blockNo() + 1, 1_000_000L);
    long slot = 1_000L;
    IngestBlock beforeBlock = blockWithPoolOutput(POOL_BEFORE, slot - 1);
    IngestBlock afterBlock = blockWithPoolOutput(after, slot);

    PoolState before = decode(POOL_BEFORE, slot - 1);
    PoolState current = decode(after, slot);
    assertEquals(BigInteger.valueOf(1_000_000L), current.reserveA().subtract(before.reserveA()));
    assertEquals(BigInteger.ZERO, current.reserveB().subtract(before.reserveB()));
    assertTrue(Swaps.fromDelta(before, current).isEmpty());

    DexRegistry localRegistry = new DexRegistry(List.of(DEF));
    DexTradeTracker tracker =
        new DexTradeTracker(
            localRegistry,
            InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH,
            null,
            DexTransactionContextTradeDecoders.none());
    tracker.apply(beforeBlock);
    tracker.apply(afterBlock);
    assertTrue(tracker.pairs().isEmpty(), "one-sided Muesli reserve movement is not a swap");

    DexCntEnricher enricher = new DexCntEnricher(localRegistry);
    assertEquals(1, enricher.enrich(beforeBlock).pools().size());
    DexCntEnricher.BlockDexRows rows = enricher.enrich(afterBlock);
    assertEquals(1, rows.pools().size());
    assertTrue(rows.swaps().isEmpty(), "one-sided Muesli movement must not export a swap row");
    assertTrue(rows.orderBookFills().isEmpty(), "AMM movement must not export order-book fills");
    assertTrue(new DexCntEnricher(DexRegistry.mainnet()).enrich(afterBlock).pools().isEmpty());
  }

  private static void assertTrackerAndEnricherNoSwap(
      PoolFixture beforeFixture, PoolFixture afterFixture, NonSwapFixture nonSwap) {
    IngestBlock beforeBlock = blockWithPoolOutput(beforeFixture, nonSwap.slot() - 1);
    IngestBlock afterBlock = blockWithPoolOutput(afterFixture, nonSwap.slot());
    DexRegistry localRegistry = new DexRegistry(List.of(DEF));
    DexTradeTracker tracker =
        new DexTradeTracker(
            localRegistry,
            InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH,
            null,
            DexTransactionContextTradeDecoders.none());

    tracker.apply(beforeBlock);
    tracker.apply(afterBlock);

    assertTrue(tracker.pairs().isEmpty(), "non-swap deltas must not create a trade pair");

    DexCntEnricher enricher = new DexCntEnricher(localRegistry);
    DexCntEnricher.BlockDexRows seedRows = enricher.enrich(beforeBlock);
    assertEquals(1, seedRows.pools().size());
    assertTrue(seedRows.swaps().isEmpty());

    DexCntEnricher.BlockDexRows rows = enricher.enrich(afterBlock);
    assertEquals(1, rows.pools().size());
    assertTrue(rows.swaps().isEmpty(), "non-swap deltas must not export a swap row");
    assertTrue(new DexCntEnricher(DexRegistry.mainnet()).enrich(afterBlock).pools().isEmpty());
  }

  private static PoolFixture oneSideAdaDepositAfter(
      PoolFixture before, String txId, long blockNo, long adaDelta) {
    return new PoolFixture(
        txId,
        Math.addExact(before.coin(), adaDelta),
        before.inlineDatum(),
        blockNo,
        before.poolNft(),
        before.poolToken(),
        before.poolTokenQuantity(),
        before.factory());
  }

  private static void assertReserveDeltaSwap(
      PoolFixture beforeFixture, PoolFixture afterFixture, SwapFixture swap) {
    PoolState before = decode(beforeFixture, swap.slot() - 1);
    PoolState after = decode(afterFixture, swap.slot());

    assertEquals(swap.poolId(), before.poolId());
    assertEquals(before.poolId(), after.poolId());
    assertEquals(Optional.empty(), before.assetA());
    assertEquals(Optional.of(swap.assetOut()), before.assetB());
    assertEquals(swap.expectedDeltaReserveA(), after.reserveA().subtract(before.reserveA()));
    assertEquals(swap.expectedDeltaReserveB(), after.reserveB().subtract(before.reserveB()));

    DexTrade trade = Swaps.fromDelta(before, after).orElseThrow();
    assertEquals(Dex.MUESLISWAP_AMM, trade.dex());
    assertEquals(swap.poolId(), trade.poolId());
    assertTrue(trade.assetIn().isEmpty(), "ADA reserve increased");
    assertEquals(swap.expectedAmountIn(), trade.amountIn());
    assertEquals(Optional.of(swap.assetOut()), trade.assetOut());
    assertEquals(swap.expectedAmountOut(), trade.amountOut());
    assertEquals(swap.slot(), trade.slot());
    assertEquals(swap.blockNo(), trade.blockNo());
    assertEquals(swap.txId(), trade.txId());
  }

  private static void assertReserveDeltaNoSwap(
      PoolFixture beforeFixture, PoolFixture afterFixture, NonSwapFixture nonSwap) {
    PoolState before = decode(beforeFixture, nonSwap.slot() - 1);
    PoolState after = decode(afterFixture, nonSwap.slot());

    assertEquals(nonSwap.poolId(), before.poolId());
    assertEquals(before.poolId(), after.poolId());
    assertEquals(nonSwap.txId(), after.txId());
    assertEquals(nonSwap.blockNo(), after.blockNo());
    assertEquals(Optional.empty(), before.assetA());
    assertEquals(Optional.of(nonSwap.poolToken()), before.assetB());
    assertEquals(nonSwap.expectedDeltaReserveA(), after.reserveA().subtract(before.reserveA()));
    assertEquals(nonSwap.expectedDeltaReserveB(), after.reserveB().subtract(before.reserveB()));
    int signA = nonSwap.expectedDeltaReserveA().signum();
    int signB = nonSwap.expectedDeltaReserveB().signum();
    assertEquals(signA, signB, "non-swap liquidity movements must be same-sign");
    assertTrue(signA != 0, "non-swap fixture must change reserves");
    assertTrue(Swaps.fromDelta(before, after).isEmpty());
  }

  private static void assertTrackerAndEnricherSwap(
      PoolFixture beforeFixture, PoolFixture afterFixture, SwapFixture swap) {
    IngestBlock beforeBlock = blockWithPoolOutput(beforeFixture, swap.slot() - 1);
    IngestBlock afterBlock = blockWithPoolOutput(afterFixture, swap.slot());
    DexRegistry localRegistry = new DexRegistry(List.of(DEF));
    DexTradeTracker tracker =
        new DexTradeTracker(
            localRegistry,
            InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH,
            null,
            DexTransactionContextTradeDecoders.none());

    tracker.apply(beforeBlock);
    assertTrue(tracker.pairs().isEmpty(), "first Muesli pool sighting is not a trade");
    tracker.apply(afterBlock);

    assertEquals(1, tracker.pairs().size());
    DexTrade tracked = tracker.recentTrades(tracker.pairs().iterator().next()).getFirst();
    assertEquals(swap.expectedAmountIn(), tracked.amountIn());
    assertEquals(swap.expectedAmountOut(), tracked.amountOut());
    assertEquals(swap.txId(), tracked.txId());

    DexCntEnricher enricher = new DexCntEnricher(localRegistry);
    DexCntEnricher.BlockDexRows seedRows = enricher.enrich(beforeBlock);
    assertEquals(1, seedRows.pools().size());
    assertTrue(seedRows.swaps().isEmpty());

    DexCntEnricher.BlockDexRows rows = enricher.enrich(afterBlock);
    assertEquals(1, rows.pools().size());
    assertEquals(1, rows.swaps().size());
    assertEquals(swap.expectedAmountIn(), rows.swaps().getFirst().amountIn());
    assertEquals(swap.expectedAmountOut(), rows.swaps().getFirst().amountOut());
    assertTrue(new DexCntEnricher(DexRegistry.mainnet()).enrich(afterBlock).pools().isEmpty());
  }

  @Test
  void hashOnlyPoolDatumRequiresIndexResolution() {
    IngestBlock block = blockWithHashOnlyPoolOutput();
    DexRegistry localRegistry = new DexRegistry(List.of(DEF));

    assertTrue(Pools.latestPerPool(block, localRegistry).isEmpty());
    assertTrue(new DexCntEnricher(localRegistry).enrich(block).pools().isEmpty());

    InMemoryIndex index = new InMemoryIndex();
    index.apply(block);

    Map<String, PoolState> pools = Pools.latestPerPool(block, localRegistry, index);
    assertEquals(1, pools.size());
    PoolState pool = pools.values().iterator().next();
    assertEquals(Dex.MUESLISWAP_AMM, pool.dex());
    assertEquals(POOL.poolNftNameHex(), pool.poolId());

    DexCntEnricher.BlockDexRows rows =
        new DexCntEnricher(localRegistry, index, DexTransactionContextTradeDecoders.none())
            .enrich(block);
    assertEquals(1, rows.pools().size());
    assertEquals(POOL.poolNftNameHex(), rows.pools().getFirst().poolId());
    assertTrue(new DexCntEnricher(DexRegistry.mainnet()).enrich(block).pools().isEmpty());
  }

  @Test
  void hashOnlyPoolDatumResolverFailsClosedOnMismatchedBytes() {
    IngestBlock block = blockWithHashOnlyPoolOutput();
    DexRegistry localRegistry = new DexRegistry(List.of(DEF));
    byte[] datumHash = Blake2b.hash256(POOL.inlineDatum());
    QueryIndex mismatchedDatumIndex =
        new DatumOnlyIndex(Map.of(HEX.formatHex(datumHash), new byte[] {0x01, 0x02}));

    assertTrue(Pools.latestPerPool(block, localRegistry, mismatchedDatumIndex).isEmpty());
  }

  @Test
  void poolOutputWithoutDatumFailsClosedThroughProjectionBoundary() {
    Transaction.Output out =
        new Transaction.Output(
            poolAddress(),
            new Transaction.Value(POOL.coin(), KalxasFixtures.toLedger(POOL.value())));
    IngestBlock block =
        new IngestBlock(
            Fixtures.point(10, 0x54),
            POOL.blockNo(),
            List.of(Fixtures.btx(Fixtures.tx(0x55, List.of(), List.of(out)))));

    assertBlockFoldingFindsNoMuesliPool(new DexRegistry(List.of(DEF)), block);
  }

  @Test
  void poolTrackerSeesHashOnlyDatumAfterIndexIngestPublishesLiveEvent() {
    IngestBlock block = blockWithHashOnlyPoolOutput();
    InMemoryIndex index = new InMemoryIndex();
    ChainEventBus bus = new ChainEventBus();
    DexPoolTracker tracker =
        new DexPoolTracker(
            new DexRegistry(List.of(DEF)), InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH, index);
    tracker.subscribe(bus);

    new IndexIngestor(index, bus).ingest(new ChainEvent.RollForward(block));

    assertEquals(1, tracker.poolCount());
    assertEquals(Dex.MUESLISWAP_AMM, tracker.latest(POOL.poolNftNameHex()).orElseThrow().dex());
  }

  @Test
  void tradeTrackerUsesIndexResolvedHashOnlyPoolDatumForReserveDelta() {
    IngestBlock first = blockWithHashOnlyPoolOutput();
    IngestBlock second =
        blockWithHashOnlyPoolOutput(
            POOL.coin() + 100,
            POOL.poolTokenQuantity().subtract(BigInteger.TEN),
            0x56,
            11,
            0x55,
            POOL.blockNo() + 1);
    InMemoryIndex index = new InMemoryIndex();
    DexTradeTracker tracker =
        new DexTradeTracker(
            new DexRegistry(List.of(DEF)),
            InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH,
            index,
            DexTransactionContextTradeDecoders.none());

    index.apply(first);
    tracker.apply(first);
    index.apply(second);
    tracker.apply(second);

    assertEquals(1, tracker.pairs().size());
    DexTrade trade = tracker.recentTrades(tracker.pairs().iterator().next()).getFirst();
    assertEquals(Dex.MUESLISWAP_AMM, trade.dex());
    assertTrue(trade.assetIn().isEmpty(), "ADA reserve increased");
    assertEquals(BigInteger.valueOf(100), trade.amountIn());
    assertEquals(Optional.of(POOL.poolToken()), trade.assetOut());
    assertEquals(BigInteger.TEN, trade.amountOut());
  }

  @Test
  void missingDuplicateNonOnePoolNftFactoryOrDatumRejects() {
    Map<AssetId, BigInteger> noPoolNft = new LinkedHashMap<>(POOL.value().quantities());
    noPoolNft.remove(POOL.poolNft());
    Map<AssetId, BigInteger> zeroPoolNft = new LinkedHashMap<>(POOL.value().quantities());
    zeroPoolNft.put(POOL.poolNft(), BigInteger.ZERO);
    Map<AssetId, BigInteger> negativePoolNft = new LinkedHashMap<>(POOL.value().quantities());
    negativePoolNft.put(POOL.poolNft(), BigInteger.valueOf(-1));
    Map<AssetId, BigInteger> nonOnePoolNft = new LinkedHashMap<>(POOL.value().quantities());
    nonOnePoolNft.put(POOL.poolNft(), BigInteger.TWO);
    Map<AssetId, BigInteger> duplicatePoolNft = new LinkedHashMap<>(POOL.value().quantities());
    duplicatePoolNft.put(
        asset("909133088303c49f3a30f1cc8ed553a73857a29779f6c6561cd8093f", "aa"), BigInteger.ONE);
    Map<AssetId, BigInteger> noFactory = new LinkedHashMap<>(POOL.value().quantities());
    noFactory.remove(POOL.factory());
    Map<AssetId, BigInteger> nonOneFactory = new LinkedHashMap<>(POOL.value().quantities());
    nonOneFactory.put(POOL.factory(), BigInteger.TWO);

    assertTrue(DEF.poolIdOf(new MultiAsset(noPoolNft)).isEmpty());
    assertTrue(DEF.poolIdOf(new MultiAsset(zeroPoolNft)).isEmpty());
    assertTrue(DEF.poolIdOf(new MultiAsset(negativePoolNft)).isEmpty());
    assertTrue(DEF.poolIdOf(new MultiAsset(nonOnePoolNft)).isEmpty());
    assertTrue(DEF.poolIdOf(new MultiAsset(duplicatePoolNft)).isEmpty());
    assertTrue(
        DEF.decodePool(
                new MultiAsset(noFactory),
                POOL.coin(),
                POOL.inlineDatum(),
                poolAddress(),
                1,
                POOL.blockNo(),
                POOL.txId())
            .isEmpty());
    assertTrue(
        DEF.decodePool(
                new MultiAsset(nonOneFactory),
                POOL.coin(),
                POOL.inlineDatum(),
                poolAddress(),
                1,
                POOL.blockNo(),
                POOL.txId())
            .isEmpty());
    assertTrue(
        DEF.decodePool(
                POOL.value(), POOL.coin(), null, poolAddress(), 1, POOL.blockNo(), POOL.txId())
            .isEmpty());
  }

  @Test
  void batchOrderFixtureDoesNotDecodeAsPool() {
    assertTrue(DEF.poolIdOf(BATCH_ORDER.value()).isEmpty());
    assertTrue(DEF.poolIdOf(WORLD_MOBILE_WITHDRAW_ORDER.value()).isEmpty());
    assertTrue(DEF.poolIdOf(SUNDAE_DEPOSIT_ORDER.value()).isEmpty());
    assertBatchOrderDoesNotDecodeAsPool(BATCH_ORDER, 1);
    assertBatchOrderDoesNotDecodeAsPool(WORLD_MOBILE_WITHDRAW_ORDER, 1);
    assertBatchOrderDoesNotDecodeAsPool(SUNDAE_DEPOSIT_ORDER, 1);
  }

  @Test
  void batchOrderStepRecognizerClassifiesPinnedDepositAndWithdrawButKeepsIntentEmpty() {
    assertTrue(DEF.isOrderAddress(batchOrderAddress()));
    assertEquals(
        MuesliSwapAmm.BatchOrderStep.WITHDRAW,
        DEF.batchOrderStepOf(batchOrderAddress(), WORLD_MOBILE_WITHDRAW_ORDER.inlineDatum())
            .orElseThrow());
    assertEquals(
        WORLD_MOBILE_WITHDRAW_ORDER.expectedStep().orElseThrow(),
        DEF.batchOrderStepOf(batchOrderAddress(), WORLD_MOBILE_WITHDRAW_ORDER.inlineDatum())
            .orElseThrow());
    assertEquals(
        MuesliSwapAmm.BatchOrderStep.DEPOSIT,
        DEF.batchOrderStepOf(batchOrderAddress(), SUNDAE_DEPOSIT_ORDER.inlineDatum())
            .orElseThrow());
    assertEquals(
        SUNDAE_DEPOSIT_ORDER.expectedStep().orElseThrow(),
        DEF.batchOrderStepOf(batchOrderAddress(), SUNDAE_DEPOSIT_ORDER.inlineDatum())
            .orElseThrow());

    assertTrue(
        DEF.decodeOrderIntent(
                WORLD_MOBILE_WITHDRAW_ORDER.value(),
                WORLD_MOBILE_WITHDRAW_ORDER.coin(),
                WORLD_MOBILE_WITHDRAW_ORDER.inlineDatum())
            .isEmpty());
    assertTrue(
        DEF.decodeOrderIntent(
                SUNDAE_DEPOSIT_ORDER.value(),
                SUNDAE_DEPOSIT_ORDER.coin(),
                SUNDAE_DEPOSIT_ORDER.inlineDatum())
            .isEmpty());
  }

  @Test
  void batchOrderStepRecognizerReservesOneSideDepositConstructorAndFailsClosed() {
    assertEquals(
        MuesliSwapAmm.BatchOrderStep.ONE_SIDE_DEPOSIT,
        DEF.batchOrderStepOf(
                batchOrderAddress(),
                batchOrderDatumWithOneSideDepositStep(Optional.empty(), BigInteger.ONE))
            .orElseThrow());

    assertTrue(DEF.batchOrderStepOf(poolAddress(), SUNDAE_DEPOSIT_ORDER.inlineDatum()).isEmpty());
    assertTrue(DEF.batchOrderStepOf(batchOrderAddress(), new byte[] {0x01, 0x02}).isEmpty());
    assertTrue(DEF.batchOrderStepOf(batchOrderAddress(), batchOrderDatumWithStep(0, 2)).isEmpty());
    assertTrue(DEF.batchOrderStepOf(batchOrderAddress(), batchOrderDatumWithStep(1, 1)).isEmpty());
    assertTrue(DEF.batchOrderStepOf(batchOrderAddress(), batchOrderDatumWithStep(2, 0)).isEmpty());
    assertTrue(DEF.batchOrderStepOf(batchOrderAddress(), batchOrderDatumWithStep(2, 1)).isEmpty());
    assertTrue(DEF.batchOrderStepOf(batchOrderAddress(), batchOrderDatumWithStep(2, 3)).isEmpty());
    assertTrue(DEF.batchOrderStepOf(batchOrderAddress(), batchOrderDatumWithStep(3, 0)).isEmpty());
  }

  @Test
  void localPendingDetectorSurfacesAmmBatchOrdersUndecodedButMainnetStaysSilent() {
    DexRegistry localRegistry = new DexRegistry(List.of(DEF));
    Transaction tx =
        Fixtures.tx(
            0x71,
            List.of(),
            List.of(
                batchOrderOutput(WORLD_MOBILE_WITHDRAW_ORDER),
                batchOrderOutput(SUNDAE_DEPOSIT_ORDER)));

    List<PendingDexOrder> orders =
        new PendingOrderTransactionDetector(localRegistry).detect(tx, "tx-muesli-amm");

    assertEquals(2, orders.size());
    assertEquals(Dex.MUESLISWAP_AMM, orders.get(0).dex());
    assertEquals(WORLD_MOBILE_WITHDRAW_ORDER.coin(), orders.get(0).coin());
    assertEquals(WORLD_MOBILE_WITHDRAW_ORDER.value(), orders.get(0).value());
    assertTrue(orders.get(0).datum().isPresent());
    assertTrue(orders.get(0).intent().isEmpty());

    assertEquals(Dex.MUESLISWAP_AMM, orders.get(1).dex());
    assertEquals(SUNDAE_DEPOSIT_ORDER.coin(), orders.get(1).coin());
    assertEquals(SUNDAE_DEPOSIT_ORDER.value(), orders.get(1).value());
    assertTrue(orders.get(1).datum().isPresent());
    assertTrue(orders.get(1).intent().isEmpty());

    assertTrue(new PendingOrderTransactionDetector().detect(tx, "tx-muesli-amm").isEmpty());
  }

  private static void assertBatchOrderDoesNotDecodeAsPool(BatchOrderFixture order, long slot) {
    assertTrue(DEF.poolIdOf(order.value()).isEmpty());
    assertTrue(
        DEF.decodePool(
                order.value(),
                order.coin(),
                order.inlineDatum(),
                batchOrderAddress(),
                slot,
                order.blockNo(),
                order.txId())
            .isEmpty());
  }

  @Test
  void malformedDatumWrongAddressAndAssetMismatchReject() {
    byte[] wrongPoolCredential = HEX.parseHex(MuesliSwapAmm.POOL_CRED_HEX);
    wrongPoolCredential[0] ^= 1;
    MultiAsset extra =
        new MultiAsset(
            withExtra(
                POOL.value(),
                asset("11111111111111111111111111111111111111111111111111111111", "58")));
    Map<AssetId, BigInteger> noReserve = new LinkedHashMap<>(POOL.value().quantities());
    noReserve.remove(POOL.poolToken());

    assertTrue(
        DEF.decodePool(
                POOL.value(),
                POOL.coin(),
                POOL.inlineDatum(),
                scriptAddress(wrongPoolCredential),
                1,
                POOL.blockNo(),
                POOL.txId())
            .isEmpty());
    assertTrue(
        DEF.decodePool(
                POOL.value(), POOL.coin(), new byte[] {0x01, 0x02}, poolAddress(), 1, 1, "tx")
            .isEmpty());
    assertTrue(
        DEF.decodePool(extra, POOL.coin(), POOL.inlineDatum(), poolAddress(), 1, 1, "tx")
            .isEmpty());
    assertTrue(
        DEF.decodePool(
                new MultiAsset(noReserve),
                POOL.coin(),
                POOL.inlineDatum(),
                poolAddress(),
                1,
                1,
                "tx")
            .isEmpty());
  }

  @Test
  void blockFoldingRejectsWrongAddressAndMalformedPoolDatumLookalikes() {
    DexRegistry localRegistry = new DexRegistry(List.of(DEF));
    byte[] wrongPoolCredential = HEX.parseHex(MuesliSwapAmm.POOL_CRED_HEX);
    wrongPoolCredential[0] ^= 1;
    IngestBlock wrongAddress =
        blockWithPoolOutput(POOL, scriptAddress(wrongPoolCredential), POOL.inlineDatum(), 20);
    IngestBlock malformedDatum =
        blockWithPoolOutput(POOL, poolAddress(), new byte[] {0x01, 0x02}, 21);

    assertTrue(DEF.poolIdOf(POOL.value()).isPresent(), "fixture value must look like a pool");
    assertBlockFoldingFindsNoMuesliPool(localRegistry, wrongAddress);
    assertBlockFoldingFindsNoMuesliPool(localRegistry, malformedDatum);
  }

  @Test
  void spoofedBatchOrderAddressOrDatumDoesNotDecodeAsPool() {
    DexRegistry localRegistry = new DexRegistry(List.of(DEF));
    IngestBlock poolValueAtBatchOrderAddress =
        blockWithPoolOutput(POOL, batchOrderAddress(), POOL.inlineDatum(), 22);
    IngestBlock batchOrderDatumAtPoolAddress =
        blockWithPoolOutput(POOL, poolAddress(), BATCH_ORDER.inlineDatum(), 23);

    assertTrue(
        DEF.decodePool(
                POOL.value(),
                POOL.coin(),
                POOL.inlineDatum(),
                batchOrderAddress(),
                1,
                POOL.blockNo(),
                POOL.txId())
            .isEmpty());
    assertTrue(
        DEF.decodePool(
                POOL.value(),
                POOL.coin(),
                BATCH_ORDER.inlineDatum(),
                poolAddress(),
                1,
                POOL.blockNo(),
                POOL.txId())
            .isEmpty());
    assertBlockFoldingFindsNoMuesliPool(localRegistry, poolValueAtBatchOrderAddress);
    assertBlockFoldingFindsNoMuesliPool(localRegistry, batchOrderDatumAtPoolAddress);
  }

  @Test
  void structuredMalformedPoolDatumsRejectAndFeeFallbackDoesNotThrow() {
    assertRejectsDatum(muesliPoolDatumWithTopAlternative(1));
    assertRejectsDatum(muesliPoolDatumWithFieldCount(3));
    assertRejectsDatum(muesliPoolDatumWithNonConstrAssetRef());
    assertRejectsDatum(
        muesliPoolDatumWithRawAssetRef(
            new byte[27], new byte[] {0x58}, Optional.of(POOL.poolToken())));
    assertRejectsDatum(
        muesliPoolDatumWithRawAssetRef(new byte[28], new byte[33], Optional.of(POOL.poolToken())));
    assertRejectsDatum(
        muesliPoolDatum(
            Optional.empty(), Optional.empty(), BigInteger.ONE, BigInteger.valueOf(30)));
    assertRejectsDatum(
        muesliPoolDatum(
            Optional.empty(),
            Optional.of(POOL.poolToken()),
            BigInteger.ZERO,
            BigInteger.valueOf(30)));
    assertRejectsDatum(
        muesliPoolDatum(
            Optional.empty(),
            Optional.of(POOL.poolToken()),
            BigInteger.ONE,
            BigInteger.valueOf(-1)));

    byte[] oversizedFee =
        muesliPoolDatum(
            Optional.empty(),
            Optional.of(POOL.poolToken()),
            BigInteger.ONE,
            BigInteger.valueOf(Integer.MAX_VALUE).add(BigInteger.ONE));
    assertRejectsDatum(oversizedFee);
    assertEquals(new DexDef.Fee(0, 10_000), DEF.feeOf(oversizedFee));
  }

  private static void assertBlockFoldingFindsNoMuesliPool(
      DexRegistry localRegistry, IngestBlock block) {
    assertTrue(Pools.latestPerPool(block, localRegistry).isEmpty());
    assertTrue(new DexCntEnricher(localRegistry).enrich(block).pools().isEmpty());

    InMemoryIndex index = new InMemoryIndex();
    index.apply(block);

    assertTrue(Pools.latestPerPool(block, localRegistry, index).isEmpty());
    assertTrue(
        new DexCntEnricher(localRegistry, index, DexTransactionContextTradeDecoders.none())
            .enrich(block)
            .pools()
            .isEmpty());
  }

  private static void assertRejectsDatum(byte[] datum) {
    assertTrue(
        DEF.decodePool(
                POOL.value(), POOL.coin(), datum, poolAddress(), 1, POOL.blockNo(), POOL.txId())
            .isEmpty());
  }

  private static byte[] muesliPoolDatum(
      Optional<AssetId> assetA,
      Optional<AssetId> assetB,
      BigInteger totalLiquidity,
      BigInteger fee) {
    CborWriter w = new CborWriter();
    writeConstr(w, 0, 4);
    writeMuesliAssetRef(w, assetA);
    writeMuesliAssetRef(w, assetB);
    w.writeInteger(totalLiquidity);
    w.writeInteger(fee);
    return w.toByteArray();
  }

  private static byte[] muesliPoolDatumWithTopAlternative(long alternative) {
    CborWriter w = new CborWriter();
    writeConstr(w, alternative, 4);
    writeMuesliAssetRef(w, Optional.empty());
    writeMuesliAssetRef(w, Optional.of(POOL.poolToken()));
    w.writeInteger(BigInteger.ONE);
    w.writeInteger(BigInteger.valueOf(30));
    return w.toByteArray();
  }

  private static byte[] muesliPoolDatumWithFieldCount(long fields) {
    CborWriter w = new CborWriter();
    writeConstr(w, 0, fields);
    writeMuesliAssetRef(w, Optional.empty());
    writeMuesliAssetRef(w, Optional.of(POOL.poolToken()));
    w.writeInteger(BigInteger.ONE);
    return w.toByteArray();
  }

  private static byte[] muesliPoolDatumWithNonConstrAssetRef() {
    CborWriter w = new CborWriter();
    writeConstr(w, 0, 4);
    w.writeBytes(new byte[0]);
    writeMuesliAssetRef(w, Optional.of(POOL.poolToken()));
    w.writeInteger(BigInteger.ONE);
    w.writeInteger(BigInteger.valueOf(30));
    return w.toByteArray();
  }

  private static byte[] muesliPoolDatumWithRawAssetRef(
      byte[] policyA, byte[] nameA, Optional<AssetId> assetB) {
    CborWriter w = new CborWriter();
    writeConstr(w, 0, 4);
    writeRawMuesliAssetRef(w, policyA, nameA);
    writeMuesliAssetRef(w, assetB);
    w.writeInteger(BigInteger.ONE);
    w.writeInteger(BigInteger.valueOf(30));
    return w.toByteArray();
  }

  private static void writeMuesliAssetRef(CborWriter w, Optional<AssetId> asset) {
    if (asset.isEmpty()) {
      writeRawMuesliAssetRef(w, new byte[0], new byte[0]);
      return;
    }
    AssetId id = asset.orElseThrow();
    writeRawMuesliAssetRef(w, id.policyId(), id.assetName());
  }

  private static void writeRawMuesliAssetRef(CborWriter w, byte[] policy, byte[] name) {
    writeConstr(w, 0, 2);
    w.writeBytes(policy);
    w.writeBytes(name);
  }

  private static void writeConstr(CborWriter w, long alternative, long fields) {
    if (alternative >= 0 && alternative <= 6) {
      w.writeTag(121 + alternative).writeArrayHeader(fields);
    } else {
      w.writeTag(102).writeArrayHeader(2).writeUInt(alternative).writeArrayHeader(fields);
    }
  }

  private static byte[] batchOrderDatumWithStep(long stepAlternative, long stepFields) {
    CborWriter w = new CborWriter();
    writeConstr(w, 0, 8);
    w.writeInteger(BigInteger.ZERO);
    w.writeInteger(BigInteger.ZERO);
    w.writeInteger(BigInteger.ZERO);
    writeConstr(w, stepAlternative, stepFields);
    for (int i = 0; i < stepFields; i++) {
      w.writeInteger(BigInteger.ONE);
    }
    w.writeInteger(BigInteger.ZERO);
    w.writeInteger(BigInteger.ZERO);
    w.writeInteger(BigInteger.ZERO);
    w.writeInteger(BigInteger.ZERO);
    return w.toByteArray();
  }

  private static byte[] batchOrderDatumWithOneSideDepositStep(
      Optional<AssetId> desiredCoin, BigInteger minimumLp) {
    CborWriter w = new CborWriter();
    writeConstr(w, 0, 8);
    w.writeInteger(BigInteger.ZERO);
    w.writeInteger(BigInteger.ZERO);
    w.writeInteger(BigInteger.ZERO);
    writeConstr(w, 2, 2);
    writeMuesliAssetRef(w, desiredCoin);
    w.writeInteger(minimumLp);
    w.writeInteger(BigInteger.ZERO);
    w.writeInteger(BigInteger.ZERO);
    w.writeInteger(BigInteger.ZERO);
    w.writeInteger(BigInteger.ZERO);
    return w.toByteArray();
  }

  private static PoolState decode(PoolFixture fixture) {
    return decode(fixture, 1);
  }

  private static PoolState decode(PoolFixture fixture, long slot) {
    return DEF.decodePool(
            fixture.value(),
            fixture.coin(),
            fixture.inlineDatum(),
            poolAddress(),
            slot,
            fixture.blockNo(),
            fixture.txId())
        .orElseThrow();
  }

  private static IngestBlock blockWithPoolOutput() {
    Transaction.Output out =
        new Transaction.Output(
            poolAddress(),
            new Transaction.Value(POOL.coin(), KalxasFixtures.toLedger(POOL.value())),
            0,
            0,
            null,
            new Transaction.Output.OutputDatum(null, POOL.inlineDatum()));
    return new IngestBlock(
        Fixtures.point(10, 0x54),
        POOL.blockNo(),
        List.of(Fixtures.btx(Fixtures.tx(0x55, List.of(), List.of(out)))));
  }

  private static IngestBlock blockWithPoolOutput(PoolFixture fixture, long slot) {
    return blockWithPoolOutput(fixture, poolAddress(), fixture.inlineDatum(), slot);
  }

  private static IngestBlock blockWithPoolOutput(
      PoolFixture fixture, byte[] address, byte[] inlineDatum, long slot) {
    Transaction.Output out =
        new Transaction.Output(
            address,
            new Transaction.Value(fixture.coin(), KalxasFixtures.toLedger(fixture.value())),
            0,
            0,
            null,
            new Transaction.Output.OutputDatum(null, inlineDatum));
    Transaction tx = new Transaction(HEX.parseHex(fixture.txId()), List.of(), List.of(out), 0L);
    return new IngestBlock(
        Fixtures.point(slot, (int) (slot & 0xff)), fixture.blockNo(), List.of(Fixtures.btx(tx)));
  }

  private static Transaction.Output batchOrderOutput(BatchOrderFixture order) {
    return new Transaction.Output(
        batchOrderAddress(),
        new Transaction.Value(order.coin(), KalxasFixtures.toLedger(order.value())),
        0,
        0,
        null,
        new Transaction.Output.OutputDatum(null, order.inlineDatum()));
  }

  private static IngestBlock blockWithHashOnlyPoolOutput() {
    return blockWithHashOnlyPoolOutput(
        POOL.coin(), POOL.poolTokenQuantity(), 0x55, 10, 0x54, POOL.blockNo());
  }

  private static IngestBlock blockWithHashOnlyPoolOutput(
      long coin, BigInteger poolTokenQuantity, int txFill, long slot, int hashFill, long blockNo) {
    Transaction.Output out =
        new Transaction.Output(
            poolAddress(),
            new Transaction.Value(
                coin, KalxasFixtures.toLedger(valueWithPoolTokenQuantity(poolTokenQuantity))),
            0,
            0,
            null,
            new Transaction.Output.OutputDatum(Blake2b.hash256(POOL.inlineDatum()), null));
    WitnessSet wits =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(POOL.inlineDatum()),
            List.of());
    return new IngestBlock(
        Fixtures.point(slot, hashFill),
        blockNo,
        List.of(Fixtures.btx(Fixtures.tx(txFill, List.of(), List.of(out)), wits, null, true)));
  }

  private static MultiAsset valueWithPoolTokenQuantity(BigInteger poolTokenQuantity) {
    Map<AssetId, BigInteger> quantities = new LinkedHashMap<>(POOL.value().quantities());
    quantities.put(POOL.poolToken(), poolTokenQuantity);
    return new MultiAsset(quantities);
  }

  private static PoolFixture loadPool(String resource) {
    Properties p = load(resource);
    return new PoolFixture(
        required(p, "tx_id"),
        longValue(p, "coin"),
        hex(p, "inline_datum"),
        longValue(p, "block_no"),
        asset(p, "pool_nft"),
        asset(p, "pool_token"),
        bigInt(p, "pool_token_quantity"),
        asset(p, "factory"));
  }

  private static BatchOrderFixture loadBatchOrder(String resource) {
    Properties p = load(resource);
    String prefix = p.containsKey("lp_token_policy") ? "lp_token" : "deposit_token";
    return new BatchOrderFixture(
        required(p, "tx_id"),
        longValue(p, "coin"),
        hex(p, "inline_datum"),
        longValue(p, "block_no"),
        asset(p, prefix),
        bigInt(p, prefix + "_quantity"),
        optionalStep(p));
  }

  private static SwapFixture loadSwap(String resource) {
    Properties p = load(resource);
    return new SwapFixture(
        required(p, "tx_id"),
        longValue(p, "slot"),
        longValue(p, "block_no"),
        required(p, "pool_nft_name"),
        asset(p, "asset_out"),
        bigInt(p, "expected_delta_reserve_a"),
        bigInt(p, "expected_delta_reserve_b"),
        bigInt(p, "expected_amount_in"),
        bigInt(p, "expected_amount_out"));
  }

  private static NonSwapFixture loadNonSwap(String resource) {
    Properties p = load(resource);
    return new NonSwapFixture(
        required(p, "tx_id"),
        longValue(p, "slot"),
        longValue(p, "block_no"),
        required(p, "pool_nft_name"),
        asset(p, "pool_token"),
        bigInt(p, "expected_delta_reserve_a"),
        bigInt(p, "expected_delta_reserve_b"));
  }

  private static Map<AssetId, BigInteger> withExtra(MultiAsset value, AssetId extra) {
    Map<AssetId, BigInteger> out = new LinkedHashMap<>(value.quantities());
    out.put(extra, BigInteger.ONE);
    return out;
  }

  private static byte[] poolAddress() {
    return scriptAddress(HEX.parseHex(MuesliSwapAmm.POOL_CRED_HEX));
  }

  private static byte[] batchOrderAddress() {
    return scriptAddress(
        hex(load("/dex/muesliswap/amm/batch-order-a6cf.properties"), "payment_credential"));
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

  private static AssetId asset(Properties p, String prefix) {
    return asset(required(p, prefix + "_policy"), required(p, prefix + "_name"));
  }

  private static AssetId asset(String policyHex, String nameHex) {
    return new AssetId(HEX.parseHex(policyHex), HEX.parseHex(nameHex));
  }

  private static Properties load(String resource) {
    Properties p = new Properties();
    try (InputStream in = MuesliSwapAmmPoolDecoderTest.class.getResourceAsStream(resource)) {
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

  private static Optional<MuesliSwapAmm.BatchOrderStep> optionalStep(Properties p) {
    String value = p.getProperty("expected_order_step", "").trim();
    if (value.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(
        switch (value) {
          case "Deposit" -> MuesliSwapAmm.BatchOrderStep.DEPOSIT;
          case "Withdraw" -> MuesliSwapAmm.BatchOrderStep.WITHDRAW;
          case "OneSideDeposit" -> MuesliSwapAmm.BatchOrderStep.ONE_SIDE_DEPOSIT;
          default -> throw new IllegalStateException("unknown batch-order step " + value);
        });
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
      long coin,
      byte[] inlineDatum,
      long blockNo,
      AssetId poolNft,
      AssetId poolToken,
      BigInteger poolTokenQuantity,
      AssetId factory) {
    String poolNftNameHex() {
      return HEX.formatHex(poolNft.assetName());
    }

    MultiAsset value() {
      Map<AssetId, BigInteger> quantities = new LinkedHashMap<>();
      quantities.put(poolNft, BigInteger.ONE);
      quantities.put(poolToken, poolTokenQuantity);
      quantities.put(factory, BigInteger.ONE);
      return new MultiAsset(quantities);
    }
  }

  private record BatchOrderFixture(
      String txId,
      long coin,
      byte[] inlineDatum,
      long blockNo,
      AssetId asset,
      BigInteger quantity,
      Optional<MuesliSwapAmm.BatchOrderStep> expectedStep) {
    MultiAsset value() {
      return new MultiAsset(Map.of(asset, quantity));
    }
  }

  private record SwapFixture(
      String txId,
      long slot,
      long blockNo,
      String poolId,
      AssetId assetOut,
      BigInteger expectedDeltaReserveA,
      BigInteger expectedDeltaReserveB,
      BigInteger expectedAmountIn,
      BigInteger expectedAmountOut) {}

  private record NonSwapFixture(
      String txId,
      long slot,
      long blockNo,
      String poolId,
      AssetId poolToken,
      BigInteger expectedDeltaReserveA,
      BigInteger expectedDeltaReserveB) {}

  private static final class DatumOnlyIndex implements QueryIndex {
    private final Map<String, byte[]> datums;

    DatumOnlyIndex(Map<String, byte[]> datums) {
      this.datums = datums;
    }

    @Override
    public Optional<IndexPoint> tip() {
      return Optional.empty();
    }

    @Override
    public int matchCount() {
      return 0;
    }

    @Override
    public Optional<Match> getMatch(OutputRef ref) {
      return Optional.empty();
    }

    @Override
    public List<Match> matchesByAddress(byte[] address) {
      return List.of();
    }

    @Override
    public List<Match> matchesByPaymentCredential(Credential cred) {
      return List.of();
    }

    @Override
    public List<Match> matchesByStakeCredential(Credential cred) {
      return List.of();
    }

    @Override
    public List<Match> matchesByAsset(com.zw3rk.bean.kalxas.model.AssetId asset) {
      return List.of();
    }

    @Override
    public List<Match> matchesByPolicy(byte[] policyId) {
      return List.of();
    }

    @Override
    public List<Match> createdBy(byte[] txId) {
      return List.of();
    }

    @Override
    public List<Match> spentBy(byte[] txId) {
      return List.of();
    }

    @Override
    public Optional<byte[]> datum(byte[] hash) {
      return Optional.ofNullable(datums.get(HEX.formatHex(hash))).map(byte[]::clone);
    }

    @Override
    public Optional<ScriptEntry> script(byte[] hash) {
      return Optional.empty();
    }

    @Override
    public List<MetadataEntry> metadata(long slot) {
      return List.of();
    }

    @Override
    public Optional<TxRecord> tx(byte[] txId) {
      return Optional.empty();
    }

    @Override
    public BigInteger assetSupply(com.zw3rk.bean.kalxas.model.AssetId asset) {
      return BigInteger.ZERO;
    }

    @Override
    public OptionalLong assetFirstMintSlot(com.zw3rk.bean.kalxas.model.AssetId asset) {
      return OptionalLong.empty();
    }

    @Override
    public List<com.zw3rk.bean.kalxas.model.AssetId> mintedAssets() {
      return List.of();
    }

    @Override
    public List<Match> allMatches() {
      return List.of();
    }
  }
}
