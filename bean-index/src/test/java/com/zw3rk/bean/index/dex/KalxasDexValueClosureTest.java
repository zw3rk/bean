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

import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Guards the exact KVM1 lane-E DEX closure against private ledger value-model reuse. */
final class KalxasDexValueClosureTest {

  private static final List<String> PROJECTED_OUTPUT_PATHS =
      List.of(
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/Pools.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/SundaeSwapV3TradeDecoder.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/WingRidersV2ImmutableDbProbeMain.java");

  private static final List<String> PRODUCTION_PATHS =
      List.of(
          "bean-index/src/main/java/com/zw3rk/bean/index/defi/ConstantProductAdapter.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/defi/DexPool.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/defi/MinswapV2Adapter.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/defi/SundaeSwapV3Adapter.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/Arbitrage.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/DexCntEnricher.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/DexDef.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/DexOrderBookFill.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/DexPoolTracker.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/DexRegistry.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/DexTrade.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/DexTradeTracker.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/GeniusYieldConfigDecoder.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/GeniusYieldOrderBookAudit.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/GeniusYieldOrderBookFillDecoder.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/MinswapV1.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/MinswapV2.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/MinswapV2QueryIndexPoolPairResolver.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/MuesliSwapAmm.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/MuesliSwapAmmOneSideDepositAudit.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/MuesliSwapOrderBook.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/MuesliSwapOrderBookAudit.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/MuesliSwapOrderBookFillDecoder.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/PoolState.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/Pools.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/SpectrumLegacyCfmm.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/SplashCfmmDatumDecoder.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/SplashCurrentCfmm.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/SplashSpectrumConsumedOrderAudit.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/SplashWeightedDatumDecoder.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/SplashWeightedV2.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/SundaeSwapV3.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/SundaeSwapV3ContextTradeDecoder.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/SundaeSwapV3PoolAudit.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/SundaeSwapV3PoolSpendAudit.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/SundaeSwapV3TradeDecoder.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/WingRidersV2.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/WingRidersV2ImmutableDbProbeMain.java");

  @Test
  void authoritativeLaneNamesNoPrivateLedgerAssetOrMultiAsset() throws IOException {
    Path root = repositoryRoot();
    for (String relative : PRODUCTION_PATHS) {
      Path source = root.resolve(relative);
      String content = Files.readString(source);
      assertFalse(
          content.contains("com.zw3rk.bean.ledger.conway.AssetId"),
          () -> source + " names private ledger AssetId");
      assertFalse(
          content.contains("com.zw3rk.bean.ledger.conway.MultiAsset"),
          () -> source + " names private ledger MultiAsset");
      assertFalse(
          content.contains(".multiAsset()"),
          () -> source + " invokes the private ledger MultiAsset accessor");
    }
  }

  @Test
  void dexOutputConsumersUseOnlyTheOwnerNeutralProjection() throws IOException {
    Path root = repositoryRoot();
    for (String relative : PROJECTED_OUTPUT_PATHS) {
      Path source = root.resolve(relative);
      String content = Files.readString(source);
      assertFalse(
          content.contains("Transaction.Output"),
          () -> source + " names the private ledger Transaction.Output");
      assertFalse(
          content.contains("Transaction.Value"),
          () -> source + " names the private ledger Transaction.Value");
    }
  }

  private static Path repositoryRoot() {
    Path current = Path.of("").toAbsolutePath();
    while (current != null && !Files.isDirectory(current.resolve("bean-index"))) {
      current = current.getParent();
    }
    if (current == null) {
      throw new IllegalStateException("cannot locate repository root");
    }
    return current;
  }
}
