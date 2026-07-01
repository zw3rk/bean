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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/** Task #20 — the per-epoch decentralisation {@code d} schedule that feeds the reward calc. */
final class DecentralisationScheduleTest {

  @Test
  void constantReturnsTheSameDForEveryEpoch() {
    DecentralisationSchedule s = DecentralisationSchedule.constant(Ratio.ZERO);
    assertEquals(Ratio.ZERO, s.decentralisationForEpoch(0));
    assertEquals(Ratio.ZERO, s.decentralisationForEpoch(1_000));
  }

  @Test
  void stepScheduleIsLeftContinuousAndDefinedFromGenesis() {
    // A synthetic ramp: d = 1 up to epoch 208, then steps down each epoch, reaching 0 at 212.
    TreeMap<Long, Ratio> steps = new TreeMap<>();
    steps.put(0L, Ratio.ONE);
    steps.put(209L, Ratio.of(4, 5));
    steps.put(210L, Ratio.of(3, 5));
    steps.put(211L, Ratio.of(2, 5));
    steps.put(212L, Ratio.ZERO);
    DecentralisationSchedule s = DecentralisationSchedule.ofSteps(steps);

    assertEquals(Ratio.ONE, s.decentralisationForEpoch(0), "genesis d");
    assertEquals(Ratio.ONE, s.decentralisationForEpoch(208), "d holds until the first step");
    assertEquals(
        Ratio.of(4, 5), s.decentralisationForEpoch(209), "the step takes effect at its epoch");
    assertEquals(Ratio.of(3, 5), s.decentralisationForEpoch(210));
    assertEquals(Ratio.ZERO, s.decentralisationForEpoch(212));
    assertEquals(Ratio.ZERO, s.decentralisationForEpoch(500), "the last step persists");
  }

  @Test
  void anEpochBeforeTheFirstStepUsesTheFirstValue() {
    TreeMap<Long, Ratio> steps = new TreeMap<>();
    steps.put(100L, Ratio.of(3, 5)); // schedule defined from epoch 100 on
    DecentralisationSchedule s = DecentralisationSchedule.ofSteps(steps);
    assertEquals(
        Ratio.of(3, 5), s.decentralisationForEpoch(50), "before the first entry ⇒ first value");
  }

  @Test
  void anEmptyStepScheduleIsRejected() {
    assertThrows(
        IllegalArgumentException.class, () -> DecentralisationSchedule.ofSteps(new TreeMap<>()));
  }

  @Test
  void aLaterCallerMutationDoesNotChangeTheSchedule() {
    TreeMap<Long, Ratio> steps = new TreeMap<>();
    steps.put(0L, Ratio.ONE);
    DecentralisationSchedule s = DecentralisationSchedule.ofSteps(steps);
    steps.put(5L, Ratio.ZERO); // mutate the source map AFTER building the schedule
    assertEquals(Ratio.ONE, s.decentralisationForEpoch(10), "the schedule took a defensive copy");
  }
}
