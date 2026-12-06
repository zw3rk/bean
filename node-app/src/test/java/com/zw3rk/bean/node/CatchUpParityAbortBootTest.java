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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/** AD6: a failed parity-harness boot unwinds everything it opened. */
final class CatchUpParityAbortBootTest {

  /** AD6 (+/regression): loops stopped, every closer runs, in order. */
  @Test
  void ad6_abortBootStopsLoopsAndClosesInOrder() {
    AtomicBoolean running = new AtomicBoolean(true);
    List<String> order = new ArrayList<>();
    Exception failed = new IllegalStateException("late stage failed");
    CatchUpParityComposition.abortBoot(
        failed, running, () -> order.add("client"), () -> order.add("chainDb"), () -> order.add("stores"));
    assertFalse(running.get());
    assertEquals(List.of("client", "chainDb", "stores"), order);
  }

  /** AD6 (-): a throwing closer neither stops later closers nor masks the original failure. */
  @Test
  void ad6_throwingCloserDoesNotLeakTheRest() {
    List<String> order = new ArrayList<>();
    Exception failed = new IllegalStateException("late stage failed");
    RuntimeException closeFailure = new RuntimeException("client close");
    CatchUpParityComposition.abortBoot(
        failed,
        null,
        () -> {
          throw closeFailure;
        },
        () -> order.add("chainDb"),
        () -> order.add("stores"));
    assertEquals(List.of("chainDb", "stores"), order);
    assertSame(closeFailure, failed.getSuppressed()[0]);
  }
}
