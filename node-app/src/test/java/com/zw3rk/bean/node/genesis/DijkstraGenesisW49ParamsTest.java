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

import com.zw3rk.bean.ledger.conway.DijkstraW41Parameters;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * rc-2026w49: the generation a W49 {@code dijkstra-genesis.json} declares, and the eight initial
 * parameter entries it carries.
 *
 * <p>The rule is cardano-ledger {@code cf400247} {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs} (the #6263 rename): the W42 eight with
 * {@code refInputsCostPerMultiAssetPolicy} renamed to {@code refInputsCostPerMultiAssetByte} — same
 * position (update key 55, served index 52), same {@code Coin} type, new pricing basis. The fixture
 * is the new testnet's own file, vendored from {@code
 * leios-w49-upstream/config/dijkstra-genesis.json} (24 keys, both cost bases 0).
 */
final class DijkstraGenesisW49ParamsTest {

  private static String fixture(String name) throws Exception {
    try (InputStream in = DijkstraGenesisW49Test.class.getResourceAsStream("/genesis/" + name)) {
      if (in == null) {
        throw new IllegalStateException("fixture /genesis/" + name + " not found");
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  /** (+) The W49 fixture declares W49 and carries the per-multi-asset-byte basis. */
  @Test
  void w49FixtureDeclaresW49() throws Exception {
    DijkstraGenesis genesis = DijkstraGenesis.parse(fixture("musashi-w49/dijkstra-genesis.json"));
    assertEquals(LeiosPrototype.W49, genesis.prototype());
    assertTrue(genesis.multiAssetByteKey());
    assertTrue(genesis.w41().isPresent());
    assertEquals(0, genesis.w41().orElseThrow().refInputsCostPerMultiAssetByte());
    assertEquals(0, genesis.w41().orElseThrow().refInputsCostPerDatumByte());
    assertTrue(genesis.describe(1000, 90_112).contains("rc-2026w49"));

    DijkstraW41Parameters.Values entries = genesis.w49ParameterEntries();
    assertEquals(0, entries.refInputsCostPerMultiAssetByte());
    assertEquals(0, entries.refInputsCostPerDatumByte());
    assertEquals(8, DijkstraW41Parameters.arrayEntries(entries).size());
  }

  /** (+) From-genesis parameters build on a W49 document (B3: no W42-only gate). */
  @Test
  void fromGenesisParametersBuildOnW49() throws Exception {
    com.zw3rk.bean.ledger.conway.GenesisPParams.Dijkstra inputs =
        GenesisParamInputs.dijkstra(fixture("musashi-w49/dijkstra-genesis.json"));
    assertEquals(0, inputs.w41().refInputsCostPerMultiAssetByte());
    assertEquals(0, inputs.w41().refInputsCostPerDatumByte());
  }

  /** (+) recognisedPrototype answers W49 for the fixture and W42 for the live W42 genesis. */
  @Test
  void recognisedPrototypeDistinguishesW42FromW49() throws Exception {
    assertEquals(
        LeiosPrototype.W49,
        DijkstraGenesis.recognisedPrototype(fixture("musashi-w49/dijkstra-genesis.json"))
            .orElseThrow());
    assertEquals(
        LeiosPrototype.W42,
        DijkstraGenesis.recognisedPrototype(fixture("live-d68984be/dijkstra-genesis.json"))
            .orElseThrow());
  }

  /** (+) The W42 entries refuse a W49 genesis and vice versa — never a silent cross-read. */
  @Test
  void entriesRefuseTheOtherGeneration() throws Exception {
    DijkstraGenesis w49 = DijkstraGenesis.parse(fixture("musashi-w49/dijkstra-genesis.json"));
    assertThrows(IllegalStateException.class, w49::w42ParameterEntries);
    DijkstraGenesis w42 = DijkstraGenesis.parse(fixture("live-d68984be/dijkstra-genesis.json"));
    assertThrows(IllegalStateException.class, w42::w49ParameterEntries);
  }

  /** (−) A document with both cost-basis keys, or a partial group, is refused. */
  @Test
  void mixedOrPartialBasisIsRefused() throws Exception {
    String w49 = fixture("musashi-w49/dijkstra-genesis.json");
    // Both cost-basis keys, valid JSON: refused (exactly one spelling must be complete).
    String both =
        w49.replace(
            "\"refInputsCostPerMultiAssetByte\": 0",
            "\"refInputsCostPerMultiAssetByte\": 0, \"refInputsCostPerMultiAssetPolicy\": 0");
    assertThrows(IllegalArgumentException.class, () -> DijkstraGenesis.parse(both));
    // Removing the key entirely leaves 23 keys and a partial group: refused.
    String missing = w49.replace(",\n  \"refInputsCostPerMultiAssetByte\": 0", "");
    assertThrows(IllegalArgumentException.class, () -> DijkstraGenesis.parse(missing));
  }
}
