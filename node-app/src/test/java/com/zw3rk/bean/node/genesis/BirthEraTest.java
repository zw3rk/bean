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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.era.Era;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WB-11: the birth-era rule — a major-8 genesis with an all-zero Shelley..Conway schedule is
 * Conway-born (the workbench plutus / ci-test-hydra / ci-bench-plutus* shape); anything else that
 * bean cannot model refuses. Mirrors the {@code cardano-node.sh} selftest section 25 matrix, so the
 * wrapper and the JVM fail closed on the same inputs.
 */
class BirthEraTest {

  private static Map<String, Object> schedule(Object... triggers) {
    Map<String, Object> keys = new HashMap<>();
    String[] eras = {"Shelley", "Allegra", "Mary", "Alonzo", "Babbage", "Conway", "Dijkstra"};
    for (int i = 0; i < triggers.length; i++) {
      if (triggers[i] != null) {
        keys.put("Test" + eras[i] + "HardForkAtEpoch", triggers[i]);
      }
    }
    return keys;
  }

  private static Map<String, Object> conwayBorn() {
    return schedule(0, 0, 0, 0, 0, 0);
  }

  @Test
  void major8WithAllZeroScheduleIsConwayBorn() {
    BirthEra.Verdict v = BirthEra.infer(conwayBorn(), 8);
    assertEquals(Era.CONWAY, v.birth().orElseThrow(() -> new AssertionError(v.refusal())));
  }

  @Test
  void major10WithAllZeroScheduleIsConwayBorn() {
    BirthEra.Verdict v = BirthEra.infer(conwayBorn(), 10);
    assertEquals(Era.CONWAY, v.birth().orElseThrow(() -> new AssertionError(v.refusal())));
  }

  @Test
  void dijkstraScheduleIsDijkstraBorn() {
    BirthEra.Verdict v = BirthEra.infer(schedule(0, 0, 0, 0, 0, 0, 0), 12);
    assertEquals(Era.DIJKSTRA, v.birth().orElseThrow(() -> new AssertionError(v.refusal())));
  }

  @Test
  void gapInScheduleStopsTheWalk() {
    Map<String, Object> keys = conwayBorn();
    keys.remove("TestMaryHardForkAtEpoch");
    BirthEra.Verdict v = BirthEra.infer(keys, 8);
    assertTrue(v.birth().isEmpty(), "a gapped schedule must refuse");
    assertTrue(v.refusal().contains("Allegra"), "refusal names the birth era: " + v.refusal());
  }

  @Test
  void coherentEarlierBornScheduleProceedsDegraded() {
    // Preview shape: an epoch-0 prefix ending at Alonzo with the later triggers absent, on
    // the Alonzo-ledger major. The wrapper proceeds degraded on this shape, so the JVM must
    // too (Fable B1).
    BirthEra.Verdict v = BirthEra.infer(schedule(0, 0, 0, 0), 6);
    assertTrue(v.birth().isEmpty(), "no birth state is built for an earlier-born chain");
    assertTrue(!v.malformed(), "a coherent earlier-born schedule proceeds degraded");
  }

  @Test
  void zeroDijkstraTriggerMakesADijkstraBirthThatNeedsADijkstraLedger() {
    // All-zero through Dijkstra is Dijkstra-born (not gapped): on the Babbage ledger the
    // Dijkstra-birth rule refuses, mirroring the wrapper (FORK_BORN Dijkstra, GEN_ERA Babbage).
    Map<String, Object> keys = conwayBorn();
    keys.put("TestDijkstraHardForkAtEpoch", 0);
    BirthEra.Verdict v = BirthEra.infer(keys, 8);
    assertTrue(v.malformed(), "a Dijkstra birth needs the Dijkstra ledger");
    assertTrue(v.refusal().contains("Dijkstra"), v.refusal());
  }

  @Test
  void nonzeroTriggerRefuses() {
    Map<String, Object> keys = conwayBorn();
    keys.put("TestConwayHardForkAtEpoch", 5);
    BirthEra.Verdict v = BirthEra.infer(keys, 10);
    assertTrue(v.birth().isEmpty(), "a post-epoch-0 fork must refuse");
  }

  @Test
  void laterNonzeroTriggerRefuses() {
    Map<String, Object> keys = conwayBorn();
    keys.put("TestDijkstraHardForkAtEpoch", 5);
    BirthEra.Verdict v = BirthEra.infer(keys, 8);
    assertTrue(v.birth().isEmpty(), "a post-birth Dijkstra fork must refuse");
    assertTrue(v.refusal().contains("Dijkstra"), v.refusal());
  }

  @Test
  void lagBelowTheBabbageWindowRefuses() {
    // Major 6 (Alonzo) on a Conway-born chain: upstream would carry it, but the translation
    // path is untested in bean — fail closed.
    BirthEra.Verdict v = BirthEra.infer(conwayBorn(), 6);
    assertTrue(v.birth().isEmpty(), "a lagging major below 7 must refuse");
    assertTrue(v.refusal().contains("Babbage window"), v.refusal());
  }

  @Test
  void lagAtTheBabbageFloorIsConwayBorn() {
    BirthEra.Verdict v = BirthEra.infer(conwayBorn(), 7);
    assertEquals(Era.CONWAY, v.birth().orElseThrow(() -> new AssertionError(v.refusal())));
  }

  @Test
  void shelleyTriggerMissingRefusesPastByron() {
    Map<String, Object> keys = conwayBorn();
    keys.remove("TestShelleyHardForkAtEpoch");
    BirthEra.Verdict v = BirthEra.infer(keys, 8);
    assertTrue(v.birth().isEmpty(), "a chain replaying Byron must refuse");
  }

  @Test
  void unknownMajorRefusesFailClosed() {
    BirthEra.Verdict v = BirthEra.infer(conwayBorn(), 13);
    assertTrue(v.birth().isEmpty(), "an unknown major must refuse");
    assertTrue(v.refusal().contains("no known era"), v.refusal());
  }

  @Test
  void dijkstraMajorOnConwayBirthRefuses() {
    BirthEra.Verdict v = BirthEra.infer(conwayBorn(), 12);
    assertTrue(v.birth().isEmpty(), "a Dijkstra ledger on a Conway-born chain must refuse");
  }

  @Test
  void major12OnDijkstraBirthNeedsDijkstraLedger() {
    BirthEra.Verdict v = BirthEra.infer(schedule(0, 0, 0, 0, 0, 0, 0), 10);
    assertTrue(v.birth().isEmpty(), "a Conway ledger on a Dijkstra-born chain must refuse");
  }

  @Test
  void legacyConwayMajorWithoutScheduleBoots() {
    BirthEra.Verdict v = BirthEra.infer(Map.of(), 10);
    assertEquals(Era.CONWAY, v.birth().orElseThrow(() -> new AssertionError(v.refusal())));
  }

  @Test
  void legacyBabbageMajorWithoutScheduleRefuses() {
    BirthEra.Verdict v = BirthEra.infer(Map.of(), 8);
    assertTrue(v.birth().isEmpty(), "a schedule-less major-8 genesis replays Babbage");
  }

  @Test
  void legacyUnknownMajorRefuses() {
    BirthEra.Verdict v = BirthEra.infer(null, 13);
    assertTrue(v.birth().isEmpty());
  }

  @Test
  void isScheduledDetectsTriggerKeys() {
    assertTrue(BirthEra.isScheduled(conwayBorn()));
    assertTrue(!BirthEra.isScheduled(Map.of()));
    assertTrue(!BirthEra.isScheduled(null));
  }
}
