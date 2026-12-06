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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Per-epoch caching of the σ gate: a refused gate must not re-sweep σ every 30 s tick. */
class SigmaGateTest {

  private static final String POOL = "aa";

  @Test
  void repeatedRefusalInTheSameEpochSweepsSigmaOnce() {
    SigmaGate gate = new SigmaGate(POOL);
    AtomicInteger sweeps = new AtomicInteger();
    for (int i = 0; i < 5; i++) {
      var r =
          gate.check(
              672,
              () -> 672,
              () -> {
                sweeps.incrementAndGet();
                return Map.of("bb", 10L);
              });
      assertTrue(r.isPresent());
    }
    assertEquals(1, sweeps.get());
  }

  @Test
  void positiveVerdictIsCachedToo() {
    SigmaGate gate = new SigmaGate(POOL);
    AtomicInteger sweeps = new AtomicInteger();
    for (int i = 0; i < 3; i++) {
      var r =
          gate.check(
              672,
              () -> 672,
              () -> {
                sweeps.incrementAndGet();
                return Map.of(POOL, 5L, "bb", 10L);
              });
      assertFalse(r.isPresent());
    }
    assertEquals(1, sweeps.get());
  }

  @Test
  void epochAdvanceInvalidatesTheCache() {
    SigmaGate gate = new SigmaGate(POOL);
    AtomicInteger sweeps = new AtomicInteger();
    var refused =
        gate.check(
            672,
            () -> 672,
            () -> {
              sweeps.incrementAndGet();
              return Map.of("bb", 10L);
            });
    assertTrue(refused.isPresent());
    var accepted =
        gate.check(
            673,
            () -> 673,
            () -> {
              sweeps.incrementAndGet();
              return Map.of(POOL, 5L, "bb", 10L);
            });
    assertFalse(accepted.isPresent());
    assertEquals(2, sweeps.get());
  }

  @Test
  void transientEmptySigmaIsNotCached() {
    SigmaGate gate = new SigmaGate(POOL);
    AtomicInteger sweeps = new AtomicInteger();
    gate.check(
        672,
        () -> 672,
        () -> {
          sweeps.incrementAndGet();
          return Map.of();
        });
    var r =
        gate.check(
            672,
            () -> 672,
            () -> {
              sweeps.incrementAndGet();
              return Map.of(POOL, 5L);
            });
    assertFalse(r.isPresent(), "the filled-in σ must be seen, not the stale empty verdict");
    assertEquals(2, sweeps.get());
  }

  @Test
  void ledgerBehindTheEpochIsNotCached() {
    SigmaGate gate = new SigmaGate(POOL);
    AtomicInteger sweeps = new AtomicInteger();
    for (int i = 0; i < 2; i++) {
      gate.check(
          672,
          () -> 671, // catching up: tip epoch below the asked epoch
          () -> {
            sweeps.incrementAndGet();
            return Map.of("bb", 10L);
          });
    }
    assertEquals(2, sweeps.get());
  }

  @Test
  void sigmaUnavailableIsNotCached() {
    SigmaGate gate = new SigmaGate(POOL);
    AtomicInteger sweeps = new AtomicInteger();
    for (int i = 0; i < 2; i++) {
      var r =
          gate.check(
              672,
              () -> 672,
              () -> {
                sweeps.incrementAndGet();
                throw new IllegalStateException("no snapshot");
              });
      assertTrue(r.get().contains("not available yet"));
    }
    assertEquals(2, sweeps.get());
  }
}
