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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.era.Era;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** Release gate for the deliberately deferred M-06/M-07 Dijkstra codec work. */
final class Regression_adversarial_m06_m07_dijkstra_codec_gate {

  private static final Path MEMPOOL =
      Path.of("../ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/Mempool.java");
  private static final Path BLOCK_BODY =
      Path.of(
          "../consensus/src/main/java/com/zw3rk/bean/consensus/runtime/ConwayShapedBody.java");
  private static final Path DIJKSTRA_TX =
      Path.of(
          "../ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraTx.java");
  private static final Path DIJKSTRA_GUARDS =
      Path.of(
          "../ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraGuards.java");

  @Test
  void hypotheticalCodecPromotionIsBlockedByTheCurrentRoutes() throws IOException {
    Sources current = sources();

    AssertionError blocked =
        assertThrows(AssertionError.class, () -> requirePromotionSafe(true, current));
    assertTrue(blocked.getMessage().contains("M-06/M-07 release gate"));
  }

  @Test
  void deferredDecodeCapabilityKeepsTheCurrentDijkstraForgePathLive() throws IOException {
    assertDoesNotThrow(() -> requirePromotionSafe(Era.DIJKSTRA.codecsImplemented(), sources()));
    assertFalse(Era.DIJKSTRA.codecsImplemented(), "native decode/validation remains deferred");
    assertTrue(Era.DIJKSTRA.forgeImplemented(), "the separately supported forge path stays live");
  }

  @Test
  void guardPinsBothDeferredReleaseBlockersToTheirCurrentConstructionSites() throws IOException {
    Sources current = sources();

    assertTrue(current.hasConwayAdmission(), "M-06 admission route moved: update this release gate");
    assertTrue(current.hasConwayBlockDecode(), "M-06 block route moved: update this release gate");
    assertTrue(current.hasOverwriteParser(), "M-07 body parser moved: update this release gate");
    assertTrue(current.hasLenientCredential(), "M-07 credential parser moved: update this gate");
  }

  private static Sources sources() throws IOException {
    return new Sources(
        Files.readString(MEMPOOL),
        Files.readString(BLOCK_BODY),
        Files.readString(DIJKSTRA_TX),
        Files.readString(DIJKSTRA_GUARDS));
  }

  private static void requirePromotionSafe(boolean codecsImplemented, Sources sources) {
    assertFalse(
        codecsImplemented
            && (sources.hasConwayAdmission()
                || sources.hasConwayBlockDecode()
                || sources.hasOverwriteParser()
                || sources.hasLenientCredential()),
        "M-06/M-07 release gate: Dijkstra codec support cannot be declared while normal paths "
            + "remain Conway-shaped or the original-body parser remains lenient");
  }

  private record Sources(
      String mempool, String blockBody, String dijkstraTx, String dijkstraGuards) {

    boolean hasConwayAdmission() {
      return mempool.contains("ConwayTx.decodeTransaction(txCbor)")
          && mempool.contains("tx = tx.asDijkstraShape()");
    }

    boolean hasConwayBlockDecode() {
      return blockBody.contains("ConwayBlockBody.decodeNonSegregated(segments.get(0))");
    }

    boolean hasOverwriteParser() {
      return dijkstraTx.contains("Optional<byte[]> guards = Optional.empty()")
          && dijkstraTx.contains("case KEY_GUARDS -> guards = Optional.of");
    }

    boolean hasLenientCredential() {
      return dijkstraGuards.contains("new Credential(type == 1, hash)");
    }
  }
}
