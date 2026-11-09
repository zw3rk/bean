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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** ZD24: the header-peer walk stops on a stop request and gives up after its attempt cap. */
final class Regression_zd24_header_open_is_bounded {

  private static final List<Integer> POOL = List.of(1, 2, 3, 4, 5, 6, 7, 8);

  @Test
  void theFirstPeerThatOpensIsReturned() {
    AtomicInteger tries = new AtomicInteger();
    String got =
        FromGenesisSync.firstOpened(
            POOL,
            100,
            () -> false,
            p -> {
              tries.incrementAndGet();
              return p == 3 ? "peer-3" : null;
            });
    assertEquals("peer-3", got);
    assertEquals(3, tries.get());
  }

  @Test
  void aStopRequestEndsTheWalkBeforeAnotherDial() {
    AtomicInteger tries = new AtomicInteger();
    String got =
        FromGenesisSync.firstOpened(
            POOL,
            100,
            () -> tries.get() >= 2, // stop once two peers have been tried
            p -> {
              tries.incrementAndGet();
              return null;
            });
    assertNull(got);
    assertEquals(2, tries.get(), "no dial after the stop request");
  }

  @Test
  void theAttemptCapEndsTheWalk() {
    AtomicInteger tries = new AtomicInteger();
    assertNull(
        FromGenesisSync.firstOpened(
            POOL,
            3,
            () -> false,
            p -> {
              tries.incrementAndGet();
              return null;
            }));
    assertEquals(3, tries.get());
  }

  @Test
  void anExternalStopEndsTheInitialWalkThoughTheLocalFlagIsStillFalse() {
    AtomicBoolean local = new AtomicBoolean(false);
    AtomicBoolean external = new AtomicBoolean(false);
    AtomicInteger tries = new AtomicInteger();
    String got =
        FromGenesisSync.firstOpened(
            POOL,
            100,
            FromGenesisSync.stopOrRequested(local, external::get),
            p -> {
              if (tries.incrementAndGet() == 2) {
                external.set(true); // the operator asks to stop during the second dial
              }
              return null;
            });
    assertNull(got);
    assertEquals(2, tries.get(), "no dial after the external stop");
    assertFalse(local.get());
    local.set(true);
    assertTrue(FromGenesisSync.stopOrRequested(local, () -> false).getAsBoolean());
  }
}
