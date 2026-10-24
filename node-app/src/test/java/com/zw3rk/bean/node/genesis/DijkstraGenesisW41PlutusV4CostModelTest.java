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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Plutus V4 step L1 (J4): under rc-2026w41 the {@code dijkstra-genesis.json} key {@code
 * plutusV4CostModel} is read as the w41 ledger reads it, and is converted to the cost models the
 * Conway to Dijkstra translation leaves, with the vector as cost model 3. No boot path applies that
 * map yet (bean has no Conway to Dijkstra parameter translation; see {@link
 * DijkstraGenesis.W41GenesisParams#costModelsAtTranslation}): a snapshot boot reads language 3 from
 * the served parameters, which {@link #servedParametersHoldingTheTranslatedMapCostLanguageThree}
 * pins.
 *
 * <p>The rule, cardano-ledger {@code 505fa72260632fca6df33e18e18719730bf9a460}:
 *
 * <ul>
 *   <li>{@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:450}: {@code
 *       udppPlutusV4CostModel <- parseCostModelAsArray False PlutusV4 =<< o .: "plutusV4CostModel"}
 *       — the key is required and is a JSON array;
 *   <li>{@code libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:188-203}: not
 *       lenient, so {@code guardNumberOfParameters} requires exactly {@code costModelInitParamCount
 *       PlutusV4} = 251 values ({@code :233-241}), each an {@code Int64};
 *   <li>{@code PParams.hs:616-626}: the translation inserts it into the Conway cost models under
 *       {@code PlutusV4} ({@code updateCostModels old (mkCostModels (Map.singleton PlutusV4
 *       new))}), language key 3 ({@code Language.hs:273-279}, the fourth constructor of a derived
 *       {@code Enum}).
 * </ul>
 *
 * The live w40a line {@code d93c6546} ({@code PParams.hs:369, :495-505}) and the pin {@code
 * a8202cd7f3} ({@code PParams.hs:369, :495-505}) carry the same lines; the relays' {@code
 * cardano-ledger-conway-1.22.1.0} has no {@code plutusV4CostModel} in its Dijkstra genesis. bean
 * models the key only under rc-2026w41 (a w36 genesis reads exactly as before).
 */
final class DijkstraGenesisW41PlutusV4CostModelTest {

  private static String w41() throws IOException {
    try (InputStream in =
        DijkstraGenesisW41PlutusV4CostModelTest.class.getResourceAsStream(
            "/genesis/synthetic-dijkstra-genesis-w41.json")) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  /**
   * {@code w41} with the {@code plutusV4CostModel} value replaced by the JSON text {@code value}.
   */
  private static String withV4CostModel(String value) throws IOException {
    String json = w41();
    String out = json.replaceFirst("(\"plutusV4CostModel\": )\\[[^\\]]*\\]", "$1" + value);
    assertTrue(!out.equals(json), "the fixture carries plutusV4CostModel");
    return out;
  }

  /** A JSON array of {@code n} integers. */
  private static String integers(int n) {
    StringBuilder sb = new StringBuilder("[");
    for (int i = 0; i < n; i++) {
      sb.append(i == 0 ? "" : ", ").append(i);
    }
    return sb.append(']').toString();
  }

  /** (−) 250 or 252 values: not the 251 {@code guardNumberOfParameters} requires. */
  @Test
  void aW41PlutusV4CostModelOfAnotherLengthIsRefused() throws IOException {
    for (int n : new int[] {0, 3, 250, 252}) {
      String json = withV4CostModel(integers(n));
      IllegalArgumentException e =
          assertThrows(
              IllegalArgumentException.class, () -> DijkstraGenesis.parse(json), "length " + n);
      assertTrue(e.getMessage().contains("plutusV4CostModel"), e.getMessage());
    }
  }

  /** (−) A fractional value or one past {@code Int64}: not an {@code Int64}. */
  @Test
  void aW41PlutusV4CostModelValueThatIsNotAnInt64IsRefused() throws IOException {
    String[] bad = {"1.5", "9223372036854775808", "\"7\"", "null"};
    for (String value : bad) {
      String json = withV4CostModel(integers(250).replace("[", "[" + value + ", "));
      assertThrows(
          IllegalArgumentException.class, () -> DijkstraGenesis.parse(json), "value " + value);
    }
  }

  /**
   * (+) The proto-devnet vector (the fixture carries it): 251 values in order. The seven positions
   * where it differs from that devnet's {@code conway-genesis.json} {@code plutusV3CostModel} are
   * plutus's variant-E defaults ({@code builtinCostModelE.json} at plutus {@code 261766ad}): 54,
   * 119, 135, 146 ({@code divideInteger}, {@code modInteger}, {@code quotientInteger}, {@code
   * remainderInteger} {@code c11}) and 64-66 ({@code equalsByteString}).
   */
  @Test
  void theProtoDevnetPlutusV4CostModelIsRead() throws IOException {
    List<Long> v4 = DijkstraGenesis.parse(w41()).w41().orElseThrow().plutusV4CostModel();
    assertEquals(251, v4.size());
    assertEquals(List.of(100788L, 420L, 1L, 1L, 1000L, 173L, 0L, 1L), v4.subList(0, 8));
    assertEquals(List.of(1006041L, 43623L, 251L, 0L, 1L), v4.subList(246, 251));
    assertEquals(960L, v4.get(54));
    assertEquals(List.of(30623L, 28755L, 75L), v4.subList(64, 67));
    assertEquals(960L, v4.get(119));
    assertEquals(960L, v4.get(135));
    assertEquals(960L, v4.get(146));
  }

  /** (+) Negative and {@code Int64}-bound values are {@code Int64} values. */
  @Test
  void int64BoundValuesAreRead() throws IOException {
    String json =
        withV4CostModel(integers(249).replace("[", "[-9223372036854775808, 9223372036854775807, "));
    List<Long> v4 = DijkstraGenesis.parse(json).w41().orElseThrow().plutusV4CostModel();
    assertEquals(Long.MIN_VALUE, v4.get(0));
    assertEquals(Long.MAX_VALUE, v4.get(1));
  }

  /** (+) A 16-key genesis parses as before, declares no generation, and models no V4 costs. */
  @Test
  void a16KeyGenesisHasNoModelledV4CostModel() throws IOException {
    String w36;
    try (InputStream in =
        DijkstraGenesisW41PlutusV4CostModelTest.class.getResourceAsStream(
            "/genesis/synthetic-dijkstra-genesis-w36.json")) {
      w36 = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    assertTrue(
        w36.contains("\"plutusV4CostModel\": [0, 0, 0]"), "the 16-key fixture keeps 3 values");
    DijkstraGenesis g = DijkstraGenesis.parse(w36);
    IllegalArgumentException e = assertThrows(IllegalArgumentException.class, g::prototype);
    assertTrue(e.getMessage().contains("24"), e.getMessage());
    assertTrue(g.w41().isEmpty());
  }

  /**
   * (+) The translation: the Conway cost models keep languages 0 to 2 byte for byte and gain
   * language 3 = the genesis vector ({@code PParams.hs:616-626}). The expected map is written by a
   * second route, a {@link CborWriter} map of the four vectors in ascending language order.
   */
  @Test
  void theTranslationSeedsCostModelThreeFromTheGenesis() throws IOException {
    DijkstraGenesis.W41GenesisParams p = DijkstraGenesis.parse(w41()).w41().orElseThrow();
    long[] v1 = {1, -2, 3};
    long[] v2 = {4, 5};
    long[] v3 = {6, 7, 8, 9};
    byte[] conway =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeEncoded(vector(v1))
            .writeUInt(1)
            .writeEncoded(vector(v2))
            .writeUInt(2)
            .writeEncoded(vector(v3))
            .toByteArray();
    long[] v4 = p.plutusV4CostModel().stream().mapToLong(Long::longValue).toArray();
    byte[] expected =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeEncoded(vector(v1))
            .writeUInt(1)
            .writeEncoded(vector(v2))
            .writeUInt(2)
            .writeEncoded(vector(v3))
            .writeUInt(3)
            .writeEncoded(vector(v4))
            .toByteArray();
    byte[] dijkstra = p.costModelsAtTranslation(conway);
    assertArrayEquals(expected, dijkstra);
    CostModels decoded = CostModels.decode(new CborReader(MemorySegment.ofArray(dijkstra)));
    assertEquals(251, decoded.forLanguage(CostModels.PLUTUS_V4).orElseThrow().length);
    assertArrayEquals(v3, decoded.forLanguage(CostModels.PLUTUS_V3).orElseThrow());
  }

  /**
   * (+) A language-3 vector the Conway map already holds is replaced ({@code updateCostModels}).
   */
  @Test
  void theTranslationReplacesAHeldLanguageThree() throws IOException {
    DijkstraGenesis.W41GenesisParams p = DijkstraGenesis.parse(w41()).w41().orElseThrow();
    byte[] held =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(2)
            .writeEncoded(vector(new long[] {1}))
            .writeUInt(3)
            .writeEncoded(vector(new long[] {2, 2}))
            .toByteArray();
    CostModels decoded =
        CostModels.decode(new CborReader(MemorySegment.ofArray(p.costModelsAtTranslation(held))));
    assertEquals(2, decoded.byLanguage().size());
    assertArrayEquals(
        p.plutusV4CostModel().stream().mapToLong(Long::longValue).toArray(),
        decoded.forLanguage(CostModels.PLUTUS_V4).orElseThrow());
  }

  /**
   * (+) The upstream proto-devnet {@code dijkstra-genesis.json}, read from its checkout where one
   * is present: cost model 3 after the translation carries its 251 values.
   */
  @Test
  void theUpstreamProtoDevnetGenesisSeedsTwoHundredFiftyOneValues() throws IOException {
    Path file =
        Path.of(
            System.getenv()
                .getOrDefault(
                    "BEAN_LEIOS_W41_UPSTREAM",
                    "/Users/angerman/Projects/iohk/bean-agent-work/leios-w41-upstream/_wt"),
            "ouroboros-leios-rc-2026w41/demo/proto-devnet/config/genesis/dijkstra-genesis.json");
    assumeTrue(Files.isReadable(file), "upstream checkout not present");
    DijkstraGenesis.W41GenesisParams p =
        DijkstraGenesis.parse(Files.readString(file)).w41().orElseThrow();
    byte[] dijkstra = p.costModelsAtTranslation(new CborWriter().writeMapHeader(0).toByteArray());
    CostModels decoded = CostModels.decode(new CborReader(MemorySegment.ofArray(dijkstra)));
    assertEquals(251, decoded.forLanguage(CostModels.PLUTUS_V4).orElseThrow().length);
  }

  /**
   * (+) The route a snapshot boot takes: parameters that hold the translated map (here bean's
   * deployed-Conway baseline array with the map enacted under update key 18) decode, through {@code
   * SnapshotLoader.protocolParamsFromArray}, to a {@link ProtocolParams} whose language 3 is the
   * genesis vector, and whose Conway language is kept. Phase 2 looks a cost model up there by
   * language id. The served array of a w41 node carries that map from the translation on ({@code
   * 505fa722} {@code Dijkstra/PParams.hs:616-626}).
   */
  @Test
  void servedParametersHoldingTheTranslatedMapCostLanguageThree() throws IOException {
    DijkstraGenesis.W41GenesisParams p = DijkstraGenesis.parse(w41()).w41().orElseThrow();
    long[] v3 = {7, 8, 9};
    byte[] conway =
        new CborWriter().writeMapHeader(1).writeUInt(2).writeEncoded(vector(v3)).toByteArray();
    byte[] update =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(Enact.COST_MODELS_UPDATE_KEY)
            .writeEncoded(p.costModelsAtTranslation(conway))
            .toByteArray();
    ProtocolParams served =
        SnapshotLoader.protocolParamsFromArray(
            Enact.applyParameterChange(ConwayProtocolParams.pparams(), update));
    assertArrayEquals(
        p.plutusV4CostModel().stream().mapToLong(Long::longValue).toArray(),
        served.costModels().forLanguage(CostModels.PLUTUS_V4).orElseThrow());
    assertArrayEquals(v3, served.costModels().forLanguage(CostModels.PLUTUS_V3).orElseThrow());
    assertEquals(2, served.costModels().byLanguage().size());
  }

  private static byte[] vector(long[] values) {
    CborWriter w = new CborWriter().writeArrayHeader(values.length);
    for (long v : values) {
      w.writeInt(v);
    }
    return w.toByteArray();
  }

  /** (−) The object form, or no key at all: the w41 parser takes only an array, and requires it. */
  @Test
  void aW41PlutusV4CostModelThatIsNotAnArrayOrIsAbsentIsRefused() throws IOException {
    String object = withV4CostModel("{\"addInteger-cpu-arguments-intercept\": 1}");
    assertThrows(IllegalArgumentException.class, () -> DijkstraGenesis.parse(object));
    String absent =
        String.join("\n", w41().lines().filter(l -> !l.contains("\"plutusV4CostModel\"")).toList());
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> DijkstraGenesis.parse(absent));
    assertTrue(e.getMessage().contains("plutusV4CostModel"), e.getMessage());
  }
}
