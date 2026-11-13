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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * B1 T3: the translation rules of {@link GenesisPParams}, on small inputs, one rule at a time
 * (cardano-ledger {@code 505fa722}, see the class note).
 */
final class GenesisPParamsTest {

  private static long[] vec(int n, long first) {
    long[] v = new long[n];
    v[0] = first;
    return v;
  }

  private static GenesisPParams.Inputs inputs(long perWord, Map<Integer, long[]> extra) {
    GenesisPParams.Shelley s =
        new GenesisPParams.Shelley(
            44,
            155_381,
            90_112,
            16_384,
            1_100,
            2_000_000,
            500_000_000,
            18,
            150,
            Ratio.of(3, 10),
            Ratio.of(3, 1000),
            Ratio.of(1, 5),
            Ratio.ONE,
            12,
            0,
            1_000_000,
            170_000_000);
    HardForkPParams.AlonzoGenesisParams a =
        new HardForkPParams.AlonzoGenesisParams(
            perWord,
            new CostModels(Map.of(CostModels.PLUTUS_V1, vec(166, 1))).encodeCbor(),
            Ratio.of(577, 10_000),
            Ratio.of(721, 10_000_000),
            16_500_000,
            10_000_000_000L,
            72_000_000,
            20_000_000_000L,
            5_000,
            150,
            3);
    HardForkPParams.ConwayGenesisParams c =
        new HardForkPParams.ConwayGenesisParams(
            List.of(
                Ratio.of(51, 100),
                Ratio.of(51, 100),
                Ratio.of(51, 100),
                Ratio.of(51, 100),
                Ratio.of(51, 100)),
            List.of(
                Ratio.ONE, Ratio.ONE, Ratio.ONE, Ratio.ONE, Ratio.ONE, Ratio.ONE, Ratio.ONE,
                Ratio.ONE, Ratio.ONE, Ratio.ONE),
            3,
            293,
            120,
            100_000_000_000L,
            500_000_000,
            20);
    GenesisPParams.ConwayExtras ce = new GenesisPParams.ConwayExtras(Ratio.of(15, 1), vec(251, 3));
    GenesisPParams.Dijkstra d =
        new GenesisPParams.Dijkstra(
            1_048_576,
            204_800,
            25_600,
            Ratio.of(6, 5),
            Optional.empty(),
            Ratio.of(3, 200),
            new GenesisPParams.Leios(
                1_000,
                4_000,
                7_000,
                900,
                Ratio.of(3, 4),
                40_000,
                260_000,
                720_000_000,
                200_000_000_000L,
                1_048_576),
            vec(251, 4),
            new DijkstraW41Parameters.Values(
                0, Ratio.ONE, 0, 0, OptionalLong.empty(), Ratio.ZERO, 0, 0));
    return new GenesisPParams.Inputs(s, a, extra, c, ce, d);
  }

  private static long uint(byte[] item) {
    return new CborReader(MemorySegment.ofArray(item)).readUInt();
  }

  private static CostModels models(List<byte[]> entries) {
    return CostModels.decode(new CborReader(MemorySegment.ofArray(entries.get(15))));
  }

  @Test
  void coinsPerUtxoWordIsDividedByEightAndRoundedDown() {
    assertEquals(4_310, uint(GenesisPParams.build(inputs(34_482, Map.of())).get(14)));
    assertEquals(4_310, uint(GenesisPParams.build(inputs(34_483, Map.of())).get(14)));
    assertEquals(4_310, uint(GenesisPParams.build(inputs(34_487, Map.of())).get(14)));
    assertEquals(4_311, uint(GenesisPParams.build(inputs(34_488, Map.of())).get(14)));
  }

  @Test
  void withoutExtraConfigThereIsNoPlutusV2() {
    CostModels m = models(GenesisPParams.build(inputs(34_482, Map.of())));
    assertTrue(m.containsLanguage(0));
    assertFalse(m.containsLanguage(1), "Babbage adds no cost model");
    assertEquals(251, m.forLanguage(2).orElseThrow().length);
    assertEquals(251, m.forLanguage(3).orElseThrow().length);
    assertEquals(166, m.forLanguage(0).orElseThrow().length);
  }

  @Test
  void extraConfigReplacesPerLanguageAndKeepsTheRest() {
    Map<Integer, long[]> extra = Map.of(0, vec(332, 10), 1, vec(332, 11), 2, vec(350, 12));
    CostModels m = models(GenesisPParams.build(inputs(34_482, extra)));
    assertEquals(332, m.forLanguage(0).orElseThrow().length);
    assertEquals(10, m.forLanguage(0).orElseThrow()[0]);
    assertEquals(332, m.forLanguage(1).orElseThrow().length);
    assertEquals(350, m.forLanguage(2).orElseThrow().length);
    assertEquals(12, m.forLanguage(2).orElseThrow()[0]);
    assertEquals(4, m.forLanguage(3).orElseThrow()[0], "V4 is not in the overlay: kept");
  }

  @Test
  void theProtocolVersionIsCarriedThroughEveryEra() {
    List<byte[]> e = GenesisPParams.build(inputs(34_482, Map.of()));
    assertArrayEquals(new byte[] {(byte) 0x82, 0x0c, 0x00}, e.get(12));
  }

  /** The generation armed before the test; restored after it (B1-F 5), not reset to default. */
  private LeiosPrototype priorPrototype;

  @BeforeEach
  void rememberPrototype() {
    priorPrototype = LeiosPrototype.active();
  }

  @AfterEach
  void restorePrototype() {
    LeiosPrototype.resetForTesting();
    if (priorPrototype != LeiosPrototype.NONE) {
      LeiosPrototype.arm(priorPrototype);
    }
  }

  @Test
  void keyAndIndexMapAgreeWithEnact() {
    LeiosPrototype.resetForTesting();
    for (int idx = 0; idx < GenesisPParams.WIDTH; idx++) {
      int key = GenesisPParams.updateKeyOfIndex(idx);
      if (key < 0) {
        assertEquals(12, idx);
        continue;
      }
      assertEquals(idx, GenesisPParams.indexOfUpdateKey(key));
      if (key <= 48) {
        assertEquals(idx, Enact.arrayIndexForUpdateKey(key));
      }
    }
    assertEquals(-1, GenesisPParams.indexOfUpdateKey(14));
    assertEquals(-1, GenesisPParams.indexOfUpdateKey(57));
  }
}
