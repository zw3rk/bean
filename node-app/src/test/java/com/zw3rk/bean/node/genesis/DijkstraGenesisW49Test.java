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
package com.zw3rk.bean.node.genesis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * The rc-2026w49 generation is picked from the dijkstra-genesis content: the Musashi respin renamed
 * {@code refInputsCostPerMultiAssetPolicy} to {@code refInputsCostPerMultiAssetByte}
 * (cardano-ledger #6290, cardano-cli #1490; ouroboros-leios {@code b7e5a9447}), and only the key
 * name (and the PlutusV4 cost model length, 369 since the re-tag) differs — a 24-key document
 * carrying the {@code Byte} key declares {@link LeiosPrototype#W49}, carrying the {@code Policy}
 * key declares {@link LeiosPrototype#W42}. Carrying both, or neither of the w41 group, is refused.
 */
final class DijkstraGenesisW49Test {

  @Test
  void theByteKeyDeclaresW49() throws IOException {
    DijkstraGenesis genesis = DijkstraGenesis.parse(w49Json());
    assertTrue(genesis.multiAssetByteKey());
    assertEquals(LeiosPrototype.W49, genesis.prototype());
  }

  @Test
  void thePolicyKeyStillDeclaresW42() throws IOException {
    DijkstraGenesis genesis =
        DijkstraGenesis.parse(resource("/genesis/synthetic-dijkstra-genesis-w41.json"));
    assertTrue(!genesis.multiAssetByteKey());
    assertEquals(LeiosPrototype.W42, genesis.prototype());
  }

  @Test
  void bothMultiAssetKeysAreRefused() throws IOException {
    String both =
        resource("/genesis/synthetic-dijkstra-genesis-w41.json")
            .replace(
                "\"refInputsCostPerMultiAssetPolicy\": 0,",
                "\"refInputsCostPerMultiAssetPolicy\": 0,\n"
                    + "  \"refInputsCostPerMultiAssetByte\": 0,");
    assertThrows(IllegalArgumentException.class, () -> DijkstraGenesis.parse(both));
  }

  @Test
  void neitherMultiAssetKeyIsRefused() throws IOException {
    String neither =
        resource("/genesis/synthetic-dijkstra-genesis-w41.json")
            .replace(",\n  \"refInputsCostPerMultiAssetPolicy\": 0", "");
    assertThrows(IllegalArgumentException.class, () -> DijkstraGenesis.parse(neither));
  }

  @Test
  void w49GenesisServesTheSameParameterEntries() throws IOException {
    DijkstraGenesis genesis = DijkstraGenesis.parse(w49Json());
    // The rename changed only the genesis key: entries 46-53 are identical to the W42 line.
    assertEquals(
        DijkstraGenesis.parse(resource("/genesis/synthetic-dijkstra-genesis-w41.json"))
            .w42ParameterEntries(),
        genesis.parameterEntries());
  }

  @Test
  void theOverrideNamesW49() {
    assertEquals(LeiosPrototype.W49, LeiosPrototype.resolveOverride("w49").orElseThrow());
    assertEquals(LeiosPrototype.W49, LeiosPrototype.resolveOverride("2026w49").orElseThrow());
    assertEquals(LeiosPrototype.W49, LeiosPrototype.resolveOverride("rc-2026w49").orElseThrow());
    assertEquals(LeiosPrototype.W42, LeiosPrototype.resolveOverride("w42").orElseThrow());
  }

  @Test
  void forDijkstraKeysDisambiguatesThe24KeyDocument() {
    assertEquals(LeiosPrototype.W49, LeiosPrototype.forDijkstraKeys(24, true));
    assertEquals(LeiosPrototype.W42, LeiosPrototype.forDijkstraKeys(24, false));
    assertThrows(IllegalArgumentException.class, () -> LeiosPrototype.forDijkstraKeys(23, true));
    // The count-only form predates the rename and keeps its W42 answer.
    assertEquals(LeiosPrototype.W42, LeiosPrototype.forDijkstraKeyCount(24));
  }

  /** The w41 fixture with the multi-asset key renamed and the 369-value PlutusV4 cost model. */
  private static String w49Json() throws IOException {
    return W49GenesisFixtures.fromW42Synthetic(
        resource("/genesis/synthetic-dijkstra-genesis-w41.json"));
  }

  private static String resource(String name) throws IOException {
    try (InputStream in = DijkstraGenesisW49Test.class.getResourceAsStream(name)) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
