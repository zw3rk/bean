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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * WB-11 (Fable-B1-N3): the JVM-level schedule refusal. {@link
 * BootConfigStage#refuseMalformedSchedule} is the twin of the wrapper's exit-2 refusal: a
 * fork-scheduled boot whose schedule is malformed throws instead of starting, while an unscheduled
 * boot, an unloaded config, an empty genesis, a valid Conway birth, and a coherent earlier-born
 * schedule all pass through (the last proceeds degraded, mirroring the wrapper).
 */
final class BootScheduleRefusalTest {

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

  private static ShelleyGenesis shelley8() throws Exception {
    return ShelleyGenesis.parse(
        new String(
            BootScheduleRefusalTest.class
                .getResourceAsStream("/genesis/wb11-major8/genesis.shelley.json")
                .readAllBytes(),
            StandardCharsets.UTF_8));
  }

  @Test
  void postEpoch0TriggerRefusesToBoot() throws Exception {
    Map<String, Object> keys = schedule(0, 0, 0, 0, 0, 0);
    keys.put("TestConwayHardForkAtEpoch", 5);
    IllegalArgumentException refused =
        assertThrows(
            IllegalArgumentException.class,
            () -> BootConfigStage.refuseMalformedSchedule(keys, true, Optional.of(shelley8())),
            "a post-epoch-0 fork must refuse the boot");
    assertTrue(refused.getMessage().contains("refusing to boot"), refused.getMessage());
  }

  @Test
  void gappedScheduleRefusesToBoot() throws Exception {
    Map<String, Object> keys = schedule(0, 0, 0, 0, 0, 0);
    keys.remove("TestMaryHardForkAtEpoch");
    assertThrows(
        IllegalArgumentException.class,
        () -> BootConfigStage.refuseMalformedSchedule(keys, true, Optional.of(shelley8())),
        "a gapped schedule must refuse the boot");
  }

  @Test
  void validConwayBirthBoots() throws Exception {
    ShelleyGenesis shelley = shelley8();
    assertDoesNotThrow(
        () ->
            BootConfigStage.refuseMalformedSchedule(
                schedule(0, 0, 0, 0, 0, 0), true, Optional.of(shelley)),
        "a valid Conway-born schedule boots");
  }

  @Test
  void coherentEarlierBornScheduleProceedsDegraded() throws Exception {
    ShelleyGenesis shelley = shelley8();
    assertDoesNotThrow(
        () ->
            BootConfigStage.refuseMalformedSchedule(
                schedule(0, 0, 0, 0), true, Optional.of(shelley)),
        "a coherent earlier-born schedule proceeds degraded, mirroring the wrapper");
  }

  @Test
  void unscheduledUnloadedAndGenesisLessBootsPassThrough() throws Exception {
    ShelleyGenesis shelley = shelley8();
    Map<String, Object> malformed = schedule(0, 0, 0, 0, 0, 0);
    malformed.put("TestConwayHardForkAtEpoch", 5);
    assertDoesNotThrow(
        () -> BootConfigStage.refuseMalformedSchedule(Map.of(), true, Optional.of(shelley)),
        "unscheduled boots skip the schedule check");
    assertDoesNotThrow(
        () -> BootConfigStage.refuseMalformedSchedule(malformed, false, Optional.of(shelley)),
        "an unloaded config skips the schedule check");
    assertDoesNotThrow(
        () -> BootConfigStage.refuseMalformedSchedule(malformed, true, Optional.empty()),
        "no genesis skips the schedule check");
  }
}
