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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Pins the K4 production cut to owner-neutral ledger transaction projections. */
final class NeutralBlockTransactionSourceClosureTest {

  private static final List<String> PRODUCTION_PATHS =
      List.of(
          "bean-index/src/main/java/com/zw3rk/bean/index/AssetMetadataProjection.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/BlockProjector.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/HandleIndex.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/IngestBlock.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/LedgerProjection.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/OutputRef.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/SundaeV3FastBackfill.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/TxMetadataProjection.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/DexBlockStep.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/DexTransactionContextOrderBookFillDecoder.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/DexTransactionContextTradeDecoder.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/DexTransactionProjection.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/GeniusYieldOrderBookFillDecoder.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/MuesliSwapOrderBookFillDecoder.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/Pools.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/SundaeSwapV3ContextTradeDecoder.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/SundaeSwapV3TradeDecoder.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/dex/WingRidersV2ImmutableDbProbeMain.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/http/CardanoscanHttpServer.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/http/scan/ScanTxApi.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/ingest/CardanoBlockDecode.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/ingest/MultiEraBlockDecoder.java",
          "bean-index/src/main/java/com/zw3rk/bean/index/utxorpc/WatchService.java");

  @Test
  void productionCutNamesNoPrivateLedgerTransactionFamily() throws IOException {
    Path root = repositoryRoot();
    for (String relative : PRODUCTION_PATHS) {
      String source = Files.readString(root.resolve(relative));
      for (String forbidden :
          List.of(
              "com.zw3rk.bean.ledger.conway.ConwayBlockBody",
              "com.zw3rk.bean.ledger.conway.ConwayTx",
              "com.zw3rk.bean.ledger.conway.ScriptContextBuilder",
              "com.zw3rk.bean.ledger.conway.Transaction",
              "com.zw3rk.bean.ledger.conway.WitnessSet")) {
        assertFalse(source.contains(forbidden), () -> relative + " names " + forbidden);
      }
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
