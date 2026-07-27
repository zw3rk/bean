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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Trade aggregation: net swaps per block accrue per-pair ADA volume, rollback-aware (rules 4/8/9).
 */
final class DexTradeTrackerTest {

  private static final byte[] TOKEN = tokenPolicy();

  private static byte[] tokenPolicy() {
    byte[] p = new byte[28];
    p[0] = (byte) 0xCC;
    return p;
  }

  /** A V1 ADA/MIN pool UTxO at a block: reserveA = ada (coin), reserveB = min. */
  private static IngestBlock poolBlock(
      long slot, int hashFill, long blockNo, int txid, long ada, long min) {
    MultiAsset value =
        new MultiAsset(
            Map.of(
                new AssetId(MinswapV1.POOL_NFT_POLICY, "p".getBytes(UTF_8)),
                BigInteger.ONE,
                new AssetId(TOKEN, "MIN".getBytes(UTF_8)),
                BigInteger.valueOf(min)));
    Transaction.Output out =
        Fixtures.assetOut(
            Fixtures.baseAddress(0x09, 0x09), ada, KalxasFixtures.toLedger(value));
    return new IngestBlock(
        Fixtures.point(slot, hashFill),
        blockNo,
        List.of(Fixtures.btx(Fixtures.tx(txid, List.of(), List.of(out)))));
  }

  private static DexRegistry registryWithSundae() {
    return new DexRegistry(List.of(new MinswapV1(), new MinswapV2(), new SundaeSwapV3()));
  }

  private static IngestBlock previousSundaePoolBlock(SundaeSwapV3FixtureSupport.Case c) {
    Match match = c.pool().match();
    Transaction.Output out =
        new Transaction.Output(
            match.address(),
            new Transaction.Value(
                match.coin(), KalxasFixtures.toLedger(match.assets())),
            0,
            0,
            null,
            new Transaction.Output.OutputDatum(null, c.pool().inlineDatum()));
    return new IngestBlock(
        Fixtures.point(c.scoop().slot() - 1, 0x51),
        c.scoop().blockNo() - 1,
        List.of(Fixtures.btx(Fixtures.tx(0x51, List.of(), List.of(out)))));
  }

  @Test
  void accumulatesAdaVolumeAcrossSwapsThenRollsBack() {
    DexTradeTracker t = new DexTradeTracker();

    // Block 1: the pool first appears — no previous state, so not a trade.
    t.apply(poolBlock(100, 0xA1, 1, 0x10, 1000, 100));
    assertTrue(t.pairs().isEmpty(), "first sighting is not a trade");

    // Block 2: 100 ADA in, MIN out (a buy) — volume 100, 1 trade.
    t.apply(poolBlock(200, 0xB2, 2, 0x20, 1100, 91));
    String key = t.pairs().iterator().next();
    assertEquals(BigInteger.valueOf(100), t.volume(key).orElseThrow().adaVolume());
    assertEquals(1, t.volume(key).orElseThrow().tradeCount());
    assertEquals(1, t.recentTrades(key).size());

    // Block 3: another buy, 150 ADA in — cumulative volume 250, 2 trades.
    t.apply(poolBlock(300, 0xC3, 3, 0x30, 1250, 81));
    assertEquals(BigInteger.valueOf(250), t.volume(key).orElseThrow().adaVolume());
    assertEquals(2, t.volume(key).orElseThrow().tradeCount());

    // Roll back block 3: volume + trades unwind to the block-2 state.
    t.rollbackTo(Fixtures.point(200, 0xB2));
    assertEquals(
        BigInteger.valueOf(100), t.volume(key).orElseThrow().adaVolume(), "volume unwound");
    assertEquals(1, t.volume(key).orElseThrow().tradeCount());
    assertEquals(1, t.recentTrades(key).size(), "the block-3 trade was removed");

    // Roll back to origin: everything clears.
    t.rollbackToOrigin();
    assertTrue(t.pairs().isEmpty());
  }

  @Test
  void snapshotPreservesPrevPoolSoFirstPostRestoreSwapIsRecorded() {
    DexTradeTracker t = new DexTradeTracker();
    t.apply(poolBlock(100, 0xA1, 1, 0x10, 1000, 100));

    DexTradeTracker restored = new DexTradeTracker();
    restored.restore(t.snapshot());
    restored.apply(poolBlock(200, 0xB2, 2, 0x20, 1100, 91));

    String key = restored.pairs().iterator().next();
    assertEquals(BigInteger.valueOf(100), restored.volume(key).orElseThrow().adaVolume());
    assertEquals(1, restored.volume(key).orElseThrow().tradeCount());
    assertEquals(1, restored.recentTrades(key).size());
  }

  @Test
  void snapshotRoundTripsVolumesTradesAndRestoresToSettledBaseline() {
    DexTradeTracker t = new DexTradeTracker();
    t.apply(poolBlock(100, 0xA1, 1, 0x10, 1000, 100));
    t.apply(poolBlock(200, 0xB2, 2, 0x20, 1100, 91));
    IndexPoint baseline = t.tip().orElseThrow();
    String key = t.pairs().iterator().next();

    DexTradeTracker restored = new DexTradeTracker();
    restored.restore(t.snapshot());
    assertEquals(t.tip(), restored.tip());
    assertEquals(t.pairs(), restored.pairs());
    assertEquals(t.volume(key), restored.volume(key));
    assertEquals(t.recentTrades(key), restored.recentTrades(key));

    restored.apply(poolBlock(300, 0xC3, 3, 0x30, 1250, 81));
    restored.rollbackTo(baseline);
    assertEquals(BigInteger.valueOf(100), restored.volume(key).orElseThrow().adaVolume());
    assertEquals(1, restored.volume(key).orElseThrow().tradeCount());
    assertThrows(
        IllegalArgumentException.class, () -> restored.rollbackTo(Fixtures.point(100, 0xA1)));
    assertEquals(BigInteger.valueOf(100), restored.volume(key).orElseThrow().adaVolume());
  }

  @Test
  void optionalContextDecoderRecordsSundaeTradeWithoutPublicRegistryExposure() {
    SundaeSwapV3FixtureSupport.Case c = SundaeSwapV3FixtureSupport.nightUsdm();
    DexTradeTracker defaultTracker =
        new DexTradeTracker(DexRegistry.mainnet(), InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
    defaultTracker.apply(c.block());
    assertTrue(defaultTracker.pairs().isEmpty(), "Sundae trades require the context decoder");

    DexTradeTracker tracker =
        new DexTradeTracker(
            DexRegistry.mainnet(),
            InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH,
            c.index(),
            DexTransactionContextTradeDecoders.sundaeSwapV3());
    tracker.apply(c.block());

    String key = tracker.pairs().iterator().next();
    DexTrade trade = tracker.recentTrades(key).getFirst();
    assertEquals(Dex.SUNDAESWAP_V3, trade.dex());
    assertEquals(c.pool().poolId(), trade.poolId());
    assertEquals(c.pool().assetA(), trade.assetIn());
    assertEquals(c.scoop().expectedDeltaA(), trade.amountIn());
    assertEquals(c.pool().assetB(), trade.assetOut());
    assertEquals(c.scoop().expectedDeltaB().negate(), trade.amountOut());
    assertEquals(c.scoop().slot(), trade.slot());
    assertEquals(c.scoop().blockNo(), trade.blockNo());
    assertEquals(c.scoop().txId(), trade.txId());
    DexTrade.OrderDetail detail = trade.orderDetail().orElseThrow();
    assertEquals(c.order().ref().txIdHex() + "#" + c.order().ref().index(), detail.orderRef());
    assertEquals(c.order().offerAmount(), detail.grossInputAmount());
    assertEquals(trade.amountOut(), detail.grossOutputAmount());
    assertEquals(c.order().minimumReceiveAmount(), detail.minimumOutputAmount());
    assertEquals(trade.amountOut(), detail.payoutAmount());
    assertEquals("symmetric", detail.feeSide());
    assertEquals(BigInteger.ZERO, trade.adaVolume().orElse(BigInteger.ZERO));
    assertEquals(BigInteger.ZERO, tracker.volume(key).orElseThrow().adaVolume());
    assertEquals(1, tracker.volume(key).orElseThrow().tradeCount());

    tracker.rollbackToOrigin();
    assertTrue(tracker.pairs().isEmpty());
  }

  @Test
  void registeredContextOnlySundaeUsesExactContextTradeOnly() {
    SundaeSwapV3FixtureSupport.Case c = SundaeSwapV3FixtureSupport.nightUsdm();
    DexTradeTracker tracker =
        new DexTradeTracker(
            registryWithSundae(),
            InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH,
            c.index(),
            DexTransactionContextTradeDecoders.sundaeSwapV3());

    tracker.apply(previousSundaePoolBlock(c));
    assertTrue(tracker.pairs().isEmpty(), "first registered Sundae pool sighting is not a trade");

    tracker.apply(c.block());

    assertEquals(1, tracker.pairs().size(), "exact context row must not be duplicated by fallback");
    String key = tracker.pairs().iterator().next();
    assertEquals(1, tracker.recentTrades(key).size());
    DexTrade trade = tracker.recentTrades(key).getFirst();
    assertEquals(Dex.SUNDAESWAP_V3, trade.dex());
    assertEquals(c.pool().poolId(), trade.poolId());
    assertEquals(c.pool().assetA(), trade.assetIn());
    assertEquals(c.scoop().expectedDeltaA(), trade.amountIn());
    assertEquals(c.pool().assetB(), trade.assetOut());
    assertEquals(c.scoop().expectedDeltaB().negate(), trade.amountOut());
    assertEquals(
        c.order().ref().txIdHex() + "#" + c.order().ref().index(),
        trade.orderDetail().orElseThrow().orderRef());
    assertEquals(1, tracker.volume(key).orElseThrow().tradeCount());
  }

  @Test
  void registeredContextOnlySundaeHandlesAllDurableScoopFixtures() {
    for (SundaeSwapV3FixtureSupport.Case c : SundaeSwapV3FixtureSupport.scoopCases()) {
      DexTradeTracker tracker =
          new DexTradeTracker(
              registryWithSundae(),
              InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH,
              c.index(),
              DexTransactionContextTradeDecoders.sundaeSwapV3());

      tracker.apply(previousSundaePoolBlock(c));
      tracker.apply(c.block());

      assertEquals(1, tracker.pairs().size(), c.pool().poolId());
      String key = tracker.pairs().iterator().next();
      assertEquals(1, tracker.recentTrades(key).size(), c.pool().poolId());
      DexTrade trade = tracker.recentTrades(key).getFirst();
      assertSundaeTradeMatchesFixture(c, trade);
      assertEquals(1, tracker.volume(key).orElseThrow().tradeCount(), c.pool().poolId());
      assertEquals(
          expectedAdaVolume(trade), tracker.volume(key).orElseThrow().adaVolume(), c.pool().poolId());
    }
  }

  @Test
  void registeredContextOnlySundaeDoesNotUseReserveDeltaWithoutContextDecoder() {
    SundaeSwapV3FixtureSupport.Case c = SundaeSwapV3FixtureSupport.nightUsdm();
    DexTradeTracker tracker =
        new DexTradeTracker(registryWithSundae(), InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);

    tracker.apply(previousSundaePoolBlock(c));
    tracker.apply(c.block());

    assertTrue(
        tracker.pairs().isEmpty(),
        "registered context-only DEXs must fail closed instead of emitting reserve-delta trades");
  }

  private static void assertSundaeTradeMatchesFixture(
      SundaeSwapV3FixtureSupport.Case c, DexTrade trade) {
    assertEquals(Dex.SUNDAESWAP_V3, trade.dex(), c.pool().poolId());
    assertEquals(c.pool().poolId(), trade.poolId(), c.pool().poolId());
    assertEquals(c.order().offerAsset(), trade.assetIn(), c.pool().poolId());
    assertEquals(c.order().minimumReceiveAsset(), trade.assetOut(), c.pool().poolId());
    assertEquals(c.scoop().slot(), trade.slot(), c.pool().poolId());
    assertEquals(c.scoop().blockNo(), trade.blockNo(), c.pool().poolId());
    assertEquals(c.scoop().txId(), trade.txId(), c.pool().poolId());
    DexTrade.OrderDetail detail = trade.orderDetail().orElseThrow();
    assertEquals(c.order().ref().txIdHex() + "#" + c.order().ref().index(), detail.orderRef());
    assertEquals(c.order().offerAmount(), detail.grossInputAmount());
    assertEquals(c.order().minimumReceiveAmount(), detail.minimumOutputAmount());
    assertEquals(trade.amountOut(), detail.grossOutputAmount());
    assertEquals(trade.amountOut(), detail.payoutAmount());
    assertEquals(expectedFeeSide(c, trade), detail.feeSide(), c.pool().poolId());
  }

  private static BigInteger expectedAdaVolume(DexTrade trade) {
    if (trade.assetIn().isEmpty()) {
      return trade.amountIn();
    }
    if (trade.assetOut().isEmpty()) {
      return trade.amountOut();
    }
    return BigInteger.ZERO;
  }

  private static String expectedFeeSide(SundaeSwapV3FixtureSupport.Case c, DexTrade trade) {
    if (c.pool().bidFee() == c.pool().askFee()) {
      return "symmetric";
    }
    if (trade.assetIn().equals(c.pool().assetA()) && trade.assetOut().equals(c.pool().assetB())) {
      return "bid";
    }
    if (trade.assetIn().equals(c.pool().assetB()) && trade.assetOut().equals(c.pool().assetA())) {
      return "ask";
    }
    return "directional";
  }

  @Test
  void wingRidersReserveDeltaTradeUsesTreasuryAdjustedReserves() {
    WingRidersV2FixtureSupport.Case c = WingRidersV2FixtureSupport.adaWrt();
    DexTradeTracker tracker =
        new DexTradeTracker(DexRegistry.mainnet(), InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);

    tracker.apply(c.beforeBlock());
    assertTrue(tracker.pairs().isEmpty(), "first WingRiders pool sighting is not a trade");
    tracker.apply(c.afterBlock());

    String key = tracker.pairs().iterator().next();
    DexTrade trade = tracker.recentTrades(key).getFirst();
    assertEquals(Dex.WINGRIDERS_V2, trade.dex());
    assertEquals(c.after().poolId(), trade.poolId());
    assertEquals(Optional.of(c.after().assetB()), trade.assetIn());
    assertEquals(c.scoop().expectedDeltaReserveB(), trade.amountIn());
    assertTrue(trade.assetOut().isEmpty(), "WRT-to-ADA trade outputs ADA");
    assertEquals(c.scoop().expectedDeltaReserveA().negate(), trade.amountOut());
    assertEquals(c.scoop().expectedDeltaReserveA().negate(), trade.adaVolume().orElseThrow());
    assertTrue(trade.orderDetail().isEmpty(), "reserve-delta WingRiders trades are aggregate rows");
    assertEquals(1, tracker.volume(key).orElseThrow().tradeCount());
  }

  @Test
  void wingRidersAdaToWrtReserveDeltaTradeUsesTreasuryAdjustedReserves() {
    WingRidersV2FixtureSupport.Case c = WingRidersV2FixtureSupport.adaWrtAdaToWrt();
    DexTradeTracker tracker =
        new DexTradeTracker(DexRegistry.mainnet(), InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);

    tracker.apply(c.beforeBlock());
    assertTrue(tracker.pairs().isEmpty(), "first WingRiders pool sighting is not a trade");
    tracker.apply(c.afterBlock());

    String key = tracker.pairs().iterator().next();
    DexTrade trade = tracker.recentTrades(key).getFirst();
    assertEquals(Dex.WINGRIDERS_V2, trade.dex());
    assertEquals(c.after().poolId(), trade.poolId());
    assertTrue(trade.assetIn().isEmpty(), "ADA-to-WRT trade inputs ADA");
    assertEquals(c.scoop().expectedDeltaReserveA(), trade.amountIn());
    assertEquals(Optional.of(c.after().assetB()), trade.assetOut());
    assertEquals(c.scoop().expectedDeltaReserveB().negate(), trade.amountOut());
    assertEquals(c.scoop().expectedDeltaReserveA(), trade.adaVolume().orElseThrow());
    assertTrue(trade.orderDetail().isEmpty(), "reserve-delta WingRiders trades are aggregate rows");
    assertEquals(1, tracker.volume(key).orElseThrow().tradeCount());
  }

  @Test
  void wingRidersAddLiquiditySameSignReserveDeltaDoesNotRecordTrade() {
    WingRidersV2FixtureSupport.Case c = WingRidersV2FixtureSupport.adaWrtAddLiquidity();
    DexTradeTracker tracker =
        new DexTradeTracker(DexRegistry.mainnet(), InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);

    tracker.apply(c.beforeBlock());
    tracker.apply(c.afterBlock());

    assertTrue(
        c.scoop().expectedDeltaReserveA().signum() > 0
            && c.scoop().expectedDeltaReserveB().signum() > 0,
        "fixture must be a same-sign add-liquidity reserve movement");
    assertTrue(tracker.pairs().isEmpty(), "add-liquidity must not create a swap trade");
  }

  @Test
  void wingRidersWithdrawLiquiditySameSignReserveDeltaDoesNotRecordTrade() {
    WingRidersV2FixtureSupport.Case c = WingRidersV2FixtureSupport.adaWrtWithdrawLiquidity();
    DexTradeTracker tracker =
        new DexTradeTracker(DexRegistry.mainnet(), InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);

    tracker.apply(c.beforeBlock());
    tracker.apply(c.afterBlock());

    assertTrue(
        c.scoop().expectedDeltaReserveA().signum() < 0
            && c.scoop().expectedDeltaReserveB().signum() < 0,
        "fixture must be a same-sign withdraw-liquidity reserve movement");
    assertTrue(tracker.pairs().isEmpty(), "withdraw-liquidity must not create a swap trade");
  }

  @Test
  void wingRidersTreasuryOnlyReserveMovementDoesNotRecordTrade() {
    WingRidersV2FixtureSupport.Case c = WingRidersV2FixtureSupport.adaWrtTreasuryExtraction();
    DexTradeTracker tracker =
        new DexTradeTracker(DexRegistry.mainnet(), InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);

    tracker.apply(c.beforeBlock());
    tracker.apply(c.afterBlock());

    assertEquals(BigInteger.ZERO, c.scoop().expectedDeltaReserveA());
    assertEquals(BigInteger.ZERO, c.scoop().expectedDeltaReserveB());
    assertEquals(c.before().expectedReserveA(), c.after().expectedReserveA());
    assertEquals(c.before().expectedReserveB(), c.after().expectedReserveB());
    assertTrue(
        tracker.pairs().isEmpty(),
        "treasury-only gross balance movement must not create a swap trade");
  }

  @Test
  void wingRidersTreasuryRewardAccrualDoesNotRecordTrade() {
    WingRidersV2FixtureSupport.Case c = WingRidersV2FixtureSupport.adaWrtTreasuryRewardAccrual();
    DexTradeTracker tracker =
        new DexTradeTracker(DexRegistry.mainnet(), InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);

    tracker.apply(c.beforeBlock());
    tracker.apply(c.afterBlock());

    assertEquals(BigInteger.ZERO, c.scoop().expectedDeltaReserveA());
    assertEquals(BigInteger.ZERO, c.scoop().expectedDeltaReserveB());
    assertEquals(c.before().expectedReserveA(), c.after().expectedReserveA());
    assertEquals(c.before().expectedReserveB(), c.after().expectedReserveB());
    assertTrue(
        tracker.pairs().isEmpty(),
        "treasury reward accrual must not create a swap trade");
  }
}
