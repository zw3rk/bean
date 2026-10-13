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
    // The credential leniency is FIXED (A-MED-15): DijkstraGuards no longer builds a credential
    // from an unchecked type tag, it delegates to DijkstraCredentials.decode, which requires arity
    // exactly 2 and a type in {0,1}. So this pin is inverted — it now asserts the strict decoder is
    // still in place, and fails if anyone reintroduces a lenient parse. It is correspondingly no
    // longer one of the promotion blockers in requirePromotionSafe.
    assertTrue(
        current.hasStrictCredential(),
        "the Dijkstra credential decoder is no longer strict: a lenient parse would re-admit "
            + "[2, hash] as a key-hash guard, which the network rejects");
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
                || sources.hasOverwriteParser()),
        "M-06/M-07 release gate: Dijkstra codec support cannot be declared while normal paths "
            + "remain Conway-shaped or the original-body parser remains lenient");
  }

  private record Sources(
      String mempool, String blockBody, String dijkstraTx, String dijkstraGuards) {

    boolean hasConwayAdmission() {
      return mempool.contains("ConwayTx.decodeTransaction(txCbor, protocolMajor)")
          && mempool.contains("tx = tx.asDijkstraShape()");
    }

    boolean hasConwayBlockDecode() {
      // The call gained the Dijkstra era judge as a third argument (a transaction no era decoder
      // reads refuses the block); the body is still decoded by the Conway-shaped decoder.
      return blockBody.contains("ConwayBlockBody.decodeNonSegregated(")
          && blockBody.contains("segments.get(0), LeiosSpecPin.ERA_PROTOCOL_MAJOR, dijkstra)");
    }

    boolean hasOverwriteParser() {
      return dijkstraTx.contains("Optional<byte[]> guards = Optional.empty()")
          && dijkstraTx.contains("case KEY_GUARDS -> guards = Optional.of");
    }

    /**
     * The inverse of the former lenient-credential pin: the guards decoder must route every
     * {@code [type, hash]} element through the strict shared decoder rather than constructing a
     * credential from an unchecked tag.
     */
    boolean hasStrictCredential() {
      return dijkstraGuards.contains("DijkstraCredentials.decode(r)")
          && !dijkstraGuards.contains("new Credential(type == 1, hash)");
    }
  }
}
