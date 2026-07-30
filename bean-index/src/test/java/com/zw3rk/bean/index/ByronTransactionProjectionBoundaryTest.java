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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Keeps the all-era index decoder on the owner-neutral Byron transaction projection. */
final class ByronTransactionProjectionBoundaryTest {

  @Test
  void multiEraDecoderPassesExactBlockBytesOnlyToTheSupportedByronFacade() throws IOException {
    String relative =
        "bean-index/src/main/java/com/zw3rk/bean/index/ingest/MultiEraBlockDecoder.java";
    String source = Files.readString(sourcePath(relative));
    int methodStart =
        source.indexOf(
            "private static List<LedgerIndexingProjection.IndexingView> byronTransactions("
                + "byte[] blockBytes)");
    assertTrue(methodStart >= 0, "the focused Byron mapping method must remain present");
    String byronMapping = source.substring(methodStart);

    assertTrue(
        source.contains("import com.zw3rk.bean.ledger.byron.api.ByronTransactionProjection;"),
        "the decoder must import the supported owner-neutral Byron facade");
    assertTrue(
        byronMapping.contains("ByronTransactionProjection.fromBlock(blockBytes)"),
        "the facade receives the exact raw or tag-24-wrapped era-tagged block bytes");
    assertFalse(
        source.contains("import com.zw3rk.bean.ledger.byron.ByronTx;"),
        "the decoder must not import the Byron implementation model");
    for (String forbidden :
        List.of("ByronTx.decodeBlockTxs(", "List<ByronTx>", "readCborInCbor()")) {
      assertFalse(
          byronMapping.contains(forbidden),
          () -> "decoder still reaches a Byron implementation detail: " + forbidden);
    }
  }

  private static Path sourcePath(String relative) {
    for (Path candidate : List.of(Path.of(relative), Path.of("..", relative))) {
      if (Files.isRegularFile(candidate)) {
        return candidate;
      }
    }
    throw new IllegalStateException("source not found from test cwd: " + relative);
  }
}
