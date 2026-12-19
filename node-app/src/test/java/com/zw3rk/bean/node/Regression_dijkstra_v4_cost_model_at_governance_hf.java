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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.GenesisPParams;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.ScriptIntegrity;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.node.genesis.DijkstraGenesis;
import com.zw3rk.bean.node.genesis.GenesisParamInputs;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Magic 164 is Conway-born and entered Dijkstra by a governance {@code HardForkInitiation}.
 * Upstream's era translation ({@code upgradeDijkstraPParams}) puts the dijkstra genesis's PlutusV4
 * cost model into the parameters; bean had no such translation, so its from-genesis parameters
 * carried no language 3. The first PlutusV4 guard on the chain (tx 5713fb5e, block 6558a240 at
 * slot 1295588, 2026-12-17T23:53Z) then failed collection ({@code NO_COST_MODEL GUARD#0}) and
 * script integrity, and the producer refused the block the network adopted.
 */
final class Regression_dijkstra_v4_cost_model_at_governance_hf {

  private static final HexFormat HEX = HexFormat.of();

  /** The script_data_hash tx 5713fb5e declares, which the Haskell node accepted. */
  private static final String DECLARED =
      "9a10fb747d67d9f272e4b20b30bd6e97ecae02c5a083503f8e5e37e693189ea9";

  private static String text(String resource) throws Exception {
    try (var in =
        Regression_dijkstra_v4_cost_model_at_governance_hf.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture " + resource);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  /** The live W49 dijkstra genesis (its PlutusV4 vector is the live one). */
  private static DijkstraGenesis.W41GenesisParams w49() throws Exception {
    return DijkstraGenesis.parse(text("/genesis/musashi-w49/dijkstra-genesis.json"))
        .w41()
        .orElseThrow();
  }

  private static long[] genesisV4() throws Exception {
    return w49().plutusV4CostModel().stream().mapToLong(Long::longValue).toArray();
  }

  private static UnaryOperator<byte[]> translation() throws Exception {
    DijkstraGenesis.W41GenesisParams w41 = w49();
    return w41::costModelsAtTranslation;
  }

  /** A real Conway-born base: the WB-11 genesis files (ledger version 8). */
  private static List<byte[]> conwayBase() throws Exception {
    String dir = "/genesis/wb11-major8/";
    return GenesisPParams.buildConway(
        GenesisParamInputs.parseConway(
            ShelleyGenesis.parse(text(dir + "genesis.shelley.json")),
            text(dir + "genesis.alonzo.json"),
            text(dir + "genesis.conway.json")));
  }

  private static CostModels costModels(byte[] array) {
    byte[] entry = GenesisPParams.slots(array).get(GenesisPParams.COST_MODELS_INDEX);
    return CostModels.decode(new CborReader(MemorySegment.ofArray(entry)));
  }

  private static byte[] costModelUpdate(int language, long... vector) {
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(18).writeMapHeader(1);
    w.writeUInt(language).writeArrayHeader(vector.length);
    for (long v : vector) {
      w.writeUInt(v);
    }
    return w.toByteArray();
  }

  @Test
  void aGovernanceForkIntoDijkstraAddsTheGenesisV4ModelAndKeepsTheOthers() throws Exception {
    GenesisParamState s = new GenesisParamState(conwayBase(), translation());
    CostModels conway = costModels(s.enactedArrayFor(0));
    assertFalse(conway.containsLanguage(CostModels.PLUTUS_V4));

    assertFalse(s.enactVersion(5, 10, 0), "a Conway-internal fork does not translate");
    assertTrue(s.enactVersion(9, 12, 0), "the fork into Dijkstra moves the translation");

    for (byte[] array : List.of(s.enactedArrayFor(8), s.servedArrayFor(8))) {
      assertFalse(costModels(array).containsLanguage(CostModels.PLUTUS_V4), "before the fork");
    }
    for (long epoch : new long[] {9, 10, 59}) {
      for (byte[] array : List.of(s.enactedArrayFor(epoch), s.servedArrayFor(epoch))) {
        CostModels dijkstra = costModels(array);
        assertArrayEquals(genesisV4(), dijkstra.forLanguage(CostModels.PLUTUS_V4).orElseThrow());
        for (int lang : conway.byLanguage().keySet()) {
          assertArrayEquals(
              conway.forLanguage(lang).orElseThrow(),
              dijkstra.forLanguage(lang).orElseThrow(),
              "language " + lang + " is kept");
        }
      }
    }
    // Phase 2's collection check reads the decoded parameters.
    ProtocolParams pp = SnapshotLoader.protocolParamsFromArray(s.enactedArrayFor(59));
    assertTrue(Phase2Validator.hasCostModel(WitnessSet.PlutusScript.Language.V4, pp));
    assertFalse(
        Phase2Validator.hasCostModel(
            WitnessSet.PlutusScript.Language.V4,
            SnapshotLoader.protocolParamsFromArray(s.enactedArrayFor(8))));
  }

  @Test
  void aHeldLanguageThreeIsReplacedAndALaterUpdateStillApplies() throws Exception {
    GenesisParamState s = new GenesisParamState(conwayBase(), translation());
    s.enact(4, List.of(costModelUpdate(3, 9, 9)));
    s.enact(9, List.of(costModelUpdate(3, 8, 8))); // the fork's own boundary: genesis wins
    s.enactVersion(9, 12, 0);
    assertArrayEquals(
        new long[] {9, 9}, costModels(s.enactedArrayFor(8)).forLanguage(3).orElseThrow());
    assertArrayEquals(genesisV4(), costModels(s.enactedArrayFor(9)).forLanguage(3).orElseThrow());
    s.enact(11, List.of(costModelUpdate(3, 7, 7))); // after the fork: an ordinary union update
    assertArrayEquals(genesisV4(), costModels(s.enactedArrayFor(10)).forLanguage(3).orElseThrow());
    assertArrayEquals(
        new long[] {7, 7}, costModels(s.enactedArrayFor(11)).forLanguage(3).orElseThrow());
  }

  @Test
  void aRollbackBehindTheForkUndoesTheTranslation() throws Exception {
    GenesisParamState s = new GenesisParamState(conwayBase(), translation());
    s.enactVersion(9, 12, 0);
    s.discardAfter(8);
    assertFalse(costModels(s.enactedArrayFor(20)).containsLanguage(CostModels.PLUTUS_V4));
    assertTrue(s.enactVersion(9, 12, 0), "the re-crossing translates again");
    assertTrue(costModels(s.enactedArrayFor(20)).containsLanguage(CostModels.PLUTUS_V4));
  }

  @Test
  void theBoundaryAheadOfTheTipIsJudgedTranslatedWhenItForksIntoDijkstra() throws Exception {
    GenesisParamState s = new GenesisParamState(conwayBase(), translation());
    assertTrue(
        costModels(s.previewEnactedArray(9, List.of(), OptionalLong.of(12)))
            .containsLanguage(CostModels.PLUTUS_V4));
    assertFalse(
        costModels(s.previewEnactedArray(9, List.of(), OptionalLong.empty()))
            .containsLanguage(CostModels.PLUTUS_V4));
    assertFalse(
        costModels(s.previewEnactedArray(9, List.of(), OptionalLong.of(11)))
            .containsLanguage(CostModels.PLUTUS_V4));
  }

  @Test
  void noTranslationWithoutADijkstraGenesisOrOnADijkstraBornBase() throws Exception {
    GenesisParamState none = new GenesisParamState(conwayBase());
    assertFalse(none.enactVersion(9, 12, 0));
    assertFalse(costModels(none.enactedArrayFor(9)).containsLanguage(CostModels.PLUTUS_V4));

    List<byte[]> dijkstraBorn = new ArrayList<>();
    for (int i = 0; i < GenesisPParams.WIDTH; i++) {
      dijkstraBorn.add(new CborWriter().writeUInt(1000 + i).toByteArray());
    }
    dijkstraBorn.set(
        GenesisPParams.PROTOCOL_VERSION_INDEX,
        new CborWriter().writeArrayHeader(2).writeUInt(12).writeUInt(0).toByteArray());
    byte[] held = new CostModels(Map.of(0, new long[] {1, 2})).encodeCbor();
    dijkstraBorn.set(GenesisPParams.COST_MODELS_INDEX, held);
    GenesisParamState born = new GenesisParamState(dijkstraBorn, translation());
    assertFalse(born.enactVersion(3, 12, 1));
    assertFalse(costModels(born.enactedArrayFor(3)).containsLanguage(CostModels.PLUTUS_V4));
  }

  @Test
  void theBootReadsTheTranslationFromTheStagedDijkstraGenesis(@TempDir Path dir) throws Exception {
    Path shelley = dir.resolve("shelley-genesis.json");
    Files.writeString(shelley, "{}");
    assertNull(FromGenesisParamFollower.dijkstraCostModels(shelley, null), "none staged");
    Files.writeString(
        dir.resolve(DijkstraGenesis.FILE_NAME), text("/genesis/musashi-w49/dijkstra-genesis.json"));
    UnaryOperator<byte[]> t = FromGenesisParamFollower.dijkstraCostModels(shelley, null);
    assertNotNull(t);
    byte[] out = t.apply(new CostModels(Map.of(0, new long[] {1})).encodeCbor());
    assertArrayEquals(
        genesisV4(),
        CostModels.decode(new CborReader(MemorySegment.ofArray(out)))
            .forLanguage(CostModels.PLUTUS_V4)
            .orElseThrow());
  }

  /**
   * The real transaction: its declared script_data_hash is the hash under the translated
   * parameters (language view {3: genesis PlutusV4}), and not under the untranslated ones.
   */
  @Test
  void theFirstLivePlutusV4GuardHashesUnderTheTranslatedModels() throws Exception {
    byte[] tx;
    try (var in =
        getClass().getResourceAsStream("/leios/tx-5713fb5e-plutusv4-guard.cbor")) {
      tx = in.readAllBytes();
    }
    CborReader r = new CborReader(MemorySegment.ofArray(tx));
    r.readArrayHeader();
    r.skipValue(); // body
    long start = r.position();
    r.skipValue();
    byte[] witnessSet = java.util.Arrays.copyOfRange(tx, (int) start, (int) r.position());

    GenesisParamState s = new GenesisParamState(conwayBase(), translation());
    s.enactVersion(9, 12, 0);
    Set<WitnessSet.PlutusScript.Language> v4 = Set.of(WitnessSet.PlutusScript.Language.V4);
    byte[] translated =
        ScriptIntegrity.scriptDataHash(witnessSet, v4, costModels(s.enactedArrayFor(59)), 12)
            .orElseThrow();
    assertArrayEquals(HEX.parseHex(DECLARED), translated);

    GenesisParamState before = new GenesisParamState(conwayBase());
    before.enactVersion(9, 12, 0);
    byte[] untranslated =
        ScriptIntegrity.scriptDataHash(witnessSet, v4, costModels(before.enactedArrayFor(59)), 12)
            .orElseThrow();
    assertFalse(java.util.Arrays.equals(HEX.parseHex(DECLARED), untranslated));
  }
}
