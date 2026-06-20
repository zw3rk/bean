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

import org.junit.jupiter.api.Test;

/**
 * #71 spin-to-boundary: how long the producer sleeps before busy-spinning the last stretch to the
 * slot boundary. Pure (no clock), so the policy is unit-testable; the busy-spin itself is wall-clock
 * and validated by the live {@code forge-metrics} wake_ms.
 */
final class ProducerServiceTest {

  @Test
  void sleepsUntilThePreBoundaryWindow() {
    // now=0, boundary=1000ms, pre-boundary=15ms ⇒ sleep 985ms, then spin the last 15ms.
    assertEquals(985, ProducerService.sleepBeforeSpinMillis(0, 1000, 15));
  }

  @Test
  void sleepsZeroWhenAlreadyInsideTheSpinWindow() {
    // Within pre-boundary of the boundary ⇒ no sleep, spin straight away (never a negative sleep).
    assertEquals(0, ProducerService.sleepBeforeSpinMillis(990, 1000, 15));
    assertEquals(0, ProducerService.sleepBeforeSpinMillis(985, 1000, 15), "exactly at the window");
  }

  @Test
  void sleepsZeroWhenAlreadyPastTheBoundary() {
    // A slot we woke late for (produce overran) ⇒ no sleep, forge immediately.
    assertEquals(0, ProducerService.sleepBeforeSpinMillis(1005, 1000, 15));
  }

  @Test
  void largerPreBoundaryStartsTheSpinEarlier() {
    assertEquals(950, ProducerService.sleepBeforeSpinMillis(0, 1000, 50), "more spin margin");
  }
}
