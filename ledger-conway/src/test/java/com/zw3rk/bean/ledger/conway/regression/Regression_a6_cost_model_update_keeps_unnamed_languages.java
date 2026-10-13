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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Enact;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A6: an enacted Conway {@code ParameterChange} that names cost models (update key 18) changes the
 * languages it names and keeps every other language the parameters hold.
 *
 * <p>The rule is {@code conwayApplyPPUpdates}: every other field is replaced by the update's value,
 * {@code cppCostModels} is {@code updateCostModels old update} (cardano-ledger {@code a8202cd7f3}
 * {@code eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:1206-1210}; {@code
 * cardano-ledger-conway-1.22.1.0}, the relays' revision, {@code :1204-1208}). {@code
 * updateCostModels} is {@code Map.union} of the update over the old map, for the languages the node
 * knows and for the ones it does not ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:404-415} at the pin, {@code
 * :401-412} at the relays' revision). Dijkstra applies the same call ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:274-278}).
 *
 * <p>The Alonzo and Babbage update is the other rule: those eras do not override {@code
 * applyPPUpdates}, so the generic {@code applyUpdate} replaces the whole field ({@code SJust x ->
 * x}, {@code libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:345-348} at the pin,
 * {@code :311-314} at the relays' revision).
 */
final class Regression_a6_cost_model_update_keeps_unnamed_languages {

  private static final HexFormat HEX = HexFormat.of();

  /** The Conway array index of {@code costModels}. */
  private static final int CONWAY_COST_MODELS = 15;

  /**
   * {@code {0: [_ 1, 2], 1: [_ 3, 4, 5], 2: [_ 6]}}: the three languages, each vector an indefinite
   * list as the ledger state holds it.
   */
  private static final byte[] HELD_V1_V2_V3 = HEX.parseHex("a3009f0102ff019f030405ff029f06ff");

  /**
   * A positional array of {@code slots} fields: field {@code i} is the unsigned integer {@code i},
   * except {@code costModelsSlot}, which holds {@code costModels}.
   */
  private static byte[] array(int slots, int costModelsSlot, byte[] costModels) {
    CborWriter w = new CborWriter().writeArrayHeader(slots);
    for (int i = 0; i < slots; i++) {
      if (i == costModelsSlot) {
        w.writeEncoded(costModels);
      } else {
        w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  /** A {@code protocol_param_update} of the one entry {@code 18: costModels}. */
  private static byte[] costModelsUpdate(String costModelsHex) {
    return HEX.parseHex("a112" + costModelsHex);
  }

  /** The bytes of field {@code index} of a positional array. */
  private static byte[] field(byte[] array, int index) {
    CborReader r = new CborReader(MemorySegment.ofArray(array));
    r.readArrayHeader();
    for (int i = 0; i < index; i++) {
      r.skipValue();
    }
    return CborSegments.bytes(r.readRawItem());
  }

  private static CostModels costModelsAt(byte[] array, int index) {
    return CostModels.decode(new CborReader(MemorySegment.ofArray(field(array, index))));
  }

  /**
   * The defect: an update of PlutusV3 alone, {@code {18: {2: [7, 8]}}}, left the parameters with
   * PlutusV3 only. Upstream keeps PlutusV1 and PlutusV2 ({@code newValid = Map.union modValid
   * oldValid}, {@code Plutus/CostModels.hs:415}).
   */
  @Test
  void aPlutusV3OnlyUpdateKeepsPlutusV1AndPlutusV2() {
    byte[] base = array(31, CONWAY_COST_MODELS, HELD_V1_V2_V3);

    byte[] enacted = Enact.applyParameterChange(base, costModelsUpdate("a102820708"));

    assertEquals(
        new CostModels(
            Map.of(
                CostModels.PLUTUS_V1, new long[] {1, 2},
                CostModels.PLUTUS_V2, new long[] {3, 4, 5},
                CostModels.PLUTUS_V3, new long[] {7, 8})),
        costModelsAt(enacted, CONWAY_COST_MODELS),
        "PlutusV1 and PlutusV2 are kept, PlutusV3 is the update's");
    // A language keeps the bytes it arrived with: the held vectors and the update's.
    assertEquals(
        "a3009f0102ff019f030405ff02820708", HEX.formatHex(field(enacted, CONWAY_COST_MODELS)));
    assertArrayEquals(field(base, 14), field(enacted, 14), "the field before is untouched");
    assertArrayEquals(field(base, 16), field(enacted, 16), "the field after is untouched");
  }

  /**
   * A language the update adds joins the ones held, and the map is in ascending language order as a
   * stock node encodes {@code Map Word8 [Int64]}. Language 3 is one a Conway node does not know: it
   * is kept the same way ({@code Map.union modUnk oldUnk}, {@code Plutus/CostModels.hs:413}).
   */
  @Test
  void aLanguageTheUpdateAddsJoinsTheOnesHeld() {
    byte[] base = array(31, CONWAY_COST_MODELS, HEX.parseHex("a2008101038109"));

    byte[] enacted = Enact.applyParameterChange(base, costModelsUpdate("a1018102"));

    assertEquals("a3008101018102038109", HEX.formatHex(field(enacted, CONWAY_COST_MODELS)));
  }

  /** The valid neighbour: an update that names every language replaces each one. */
  @Test
  void anUpdateNamingEveryLanguageReplacesEachOne() {
    byte[] base = array(31, CONWAY_COST_MODELS, HELD_V1_V2_V3);

    byte[] enacted =
        Enact.applyParameterChange(base, costModelsUpdate("a3" + "008109" + "01820909" + "028109"));

    assertEquals(
        new CostModels(
            Map.of(
                CostModels.PLUTUS_V1, new long[] {9},
                CostModels.PLUTUS_V2, new long[] {9, 9},
                CostModels.PLUTUS_V3, new long[] {9})),
        costModelsAt(enacted, CONWAY_COST_MODELS));
  }

  /** The valid neighbour: an update without key 18 leaves the cost models byte-identical. */
  @Test
  void anUpdateWithoutCostModelsLeavesThemAsHeld() {
    byte[] base = array(31, CONWAY_COST_MODELS, HELD_V1_V2_V3);

    byte[] enacted = Enact.applyParameterChange(base, HEX.parseHex("a1001903e7"));

    assertArrayEquals(HELD_V1_V2_V3, field(enacted, CONWAY_COST_MODELS));
    assertEquals("1903e7", HEX.formatHex(field(enacted, 0)), "key 0 is replaced as before");
  }

  /**
   * The merge reads both maps, so cost models that are not a map keyed by a language do not enact.
   * Upstream does not decode such an update ({@code decodeCostModelsLenient} reads {@code Map Word8
   * [Int64]}, {@code Plutus/CostModels.hs:302-303}, the decoder from version 9, {@code :311-316}),
   * and the transaction gate refuses it ({@code PParamUpdateGrammar}). Before, the value was
   * written over the slot and the parameters no longer decoded.
   */
  @Test
  void costModelsThatAreNotAMapOfLanguagesDoNotEnact() {
    byte[] base = array(31, CONWAY_COST_MODELS, HELD_V1_V2_V3);

    // 18: 5, an unsigned integer where the map is read.
    assertThrows(
        CborException.class, () -> Enact.applyParameterChange(base, costModelsUpdate("05")));
    // 18: {256: []}, a language beyond Word8.
    assertThrows(
        CborException.class,
        () -> Enact.applyParameterChange(base, costModelsUpdate("a119010080")));
  }

  /**
   * The valid neighbour in the other eras: an Alonzo or Babbage update that names cost models
   * replaces the whole map, so a language it does not name is gone ({@code applyUpdate (K1 x') (K1
   * (SJust x)) = K1 x}, {@code Core/PParams.hs:345-348}; neither {@code EraPParams AlonzoEra},
   * {@code Alonzo/PParams.hs:314}, nor {@code EraPParams BabbageEra}, {@code
   * Babbage/PParams.hs:173}, defines {@code applyPPUpdates}). The Alonzo shape holds cost models at
   * slot 18 of 25, the Babbage shape at slot 16 of 23.
   */
  @Test
  void aPreConwayUpdateReplacesTheWholeCostModelMap() {
    byte[] heldV1V2 = HEX.parseHex("a2009f0102ff019f030405ff");
    Map<Integer, byte[]> plutusV2Only = Map.of(18, HEX.parseHex("a1018107"));

    byte[] alonzo =
        Enact.applyPreConwayUpdateInShape(array(25, 18, heldV1V2), plutusV2Only).pparamsArray();
    assertEquals("a1018107", HEX.formatHex(field(alonzo, 18)));

    byte[] babbage =
        Enact.applyPreConwayUpdateInShape(array(23, 16, heldV1V2), plutusV2Only).pparamsArray();
    assertEquals("a1018107", HEX.formatHex(field(babbage, 16)));

    byte[] conwayShape =
        Enact.applyPreConwayUpdate(array(31, CONWAY_COST_MODELS, heldV1V2), plutusV2Only)
            .pparamsArray();
    assertEquals("a1018107", HEX.formatHex(field(conwayShape, CONWAY_COST_MODELS)));
  }
}
