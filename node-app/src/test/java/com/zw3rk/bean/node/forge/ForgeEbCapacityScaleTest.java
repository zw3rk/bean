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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.EbForge;
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** {@code scaleDijkstraEbMeasure}: every component, {@code floor (toRational scale * n)}. */
final class ForgeEbCapacityScaleTest {

  @AfterEach
  void reset() {
    ForgeEbCapacityScale.install(null);
  }

  @Test
  void floorOfTheExactRational() {
    assertEquals(130_000L, ForgeEbCapacityScale.scale(0.5, 260_000L));
    assertEquals(1_200_000L, ForgeEbCapacityScale.scale(0.1, 12_000_000L));
    // 0.7 is 0.69999999999999995559… exactly, so 0.7 · 10 floors to 6 (toRational), where a
    // naive double product rounds to 7.0.
    assertEquals(7.0, 0.7 * 10, 0.0);
    assertEquals(6L, ForgeEbCapacityScale.scale(0.7, 10L));
    assertEquals(0L, ForgeEbCapacityScale.scale(0.1, 9L));
  }

  @Test
  void oneAndNoBudgetPassThrough() {
    assertEquals(260_000L, ForgeEbCapacityScale.scale(1.0, 260_000L));
    assertEquals(Long.MAX_VALUE, ForgeEbCapacityScale.scale(0.5, Long.MAX_VALUE));
    assertEquals(0L, ForgeEbCapacityScale.scale(0.5, 0L));
    assertEquals(-1L, ForgeEbCapacityScale.scale(0.5, -1L));
  }

  @Test
  void theReferencesCapacityIsScaledAfterTheFraming() {
    for (double f : new double[] {0.1, 0.5, 0.7, 0.999}) {
      for (long param : new long[] {0, 3, 5, 6, 40_000, 600_000, 1_000_000}) {
        long scaled = ForgeEbCapacityScale.scaleReferencesParameter(f, param);
        assertEquals(
            ForgeEbCapacityScale.scale(f, EbForge.w41ReferencesCapacity(param)),
            EbForge.w41ReferencesCapacity(scaled),
            "f=" + f + " param=" + param);
      }
    }
    // 40,000 − 5 framing = 39,995; half floors to 19,997; plus the 5 back
    assertEquals(20_002L, ForgeEbCapacityScale.scaleReferencesParameter(0.5, 40_000L));
    assertEquals(40_000L, ForgeEbCapacityScale.scaleReferencesParameter(1.0, 40_000L));
  }

  @Test
  void withNothingInstalledTheFactorIsExactlyOne() {
    assertFalse(ForgeEbCapacityScale.installed());
    assertEquals(1.0, ForgeEbCapacityScale.factor(), 0.0);
    assertEquals(1.0, ForgeEbCapacityScale.factorAt(7), 0.0);
    LongUnaryOperator src = slot -> 1000 + slot;
    assertEquals(1007L, ForgeEbCapacityScale.scaled(src).applyAsLong(7));
  }

  @Test
  void anInstalledScaleReachesEveryWrappedSource() {
    ForgeEbCapacityScale.install(() -> 0.25);
    assertTrue(ForgeEbCapacityScale.installed());
    assertEquals(0.25, ForgeEbCapacityScale.factor(), 0.0);
    assertEquals(250L, ForgeEbCapacityScale.scaled(slot -> 1000).applyAsLong(1));
    assertEquals(
        Long.MAX_VALUE,
        ForgeEbCapacityScale.scaled(slot -> Long.MAX_VALUE).applyAsLong(1),
        "an ungoverned cap stays uncapped");
  }

  @Test
  void anOutOfRangeFactorIsClamped() {
    ForgeEbCapacityScale.install(() -> Double.NaN);
    assertEquals(1.0, ForgeEbCapacityScale.factor(), 0.0);
    ForgeEbCapacityScale.install(() -> 1.5);
    assertEquals(1.0, ForgeEbCapacityScale.factor(), 0.0);
    ForgeEbCapacityScale.install(() -> -0.5);
    assertEquals(0.0, ForgeEbCapacityScale.factor(), 0.0);
  }

  @Test
  void theFactorIsReadOncePerForgeSlot() {
    double[] live = {0.8};
    ForgeEbCapacityScale.install(() -> live[0]);
    assertEquals(0.8, ForgeEbCapacityScale.factorAt(100), 0.0, "the pre-build reads it first");
    live[0] = 0.5; // a sample lands between the pre-build and the slot
    assertEquals(0.8, ForgeEbCapacityScale.factorAt(100), 0.0, "the forge of slot 100 agrees");
    assertEquals(800L, ForgeEbCapacityScale.scaled(slot -> 1000).applyAsLong(100));
    assertEquals(0.5, ForgeEbCapacityScale.factorAt(101), 0.0, "the next slot reads afresh");
    assertEquals(0.5, ForgeEbCapacityScale.factor(), 0.0, "the live factor");
    ForgeEbCapacityScale.install(() -> 0.3);
    assertEquals(0.3, ForgeEbCapacityScale.factorAt(100), 0.0, "a new source forgets the slots");
  }
}
