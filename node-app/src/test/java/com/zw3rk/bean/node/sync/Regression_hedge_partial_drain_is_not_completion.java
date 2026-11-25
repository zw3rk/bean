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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression: commit 53cf67cdd drained the ready prefix BEFORE the header-done/head-missing checks.
 * After a partial drain the head unit was no longer in {@code ready}, so the store loop mistook
 * progress for completion, dropped the batch and exited clean with stored=0. af75bd9be restored
 * check-then-drain; {@link FromGenesisSync#takeReadyPrefix} pins that order.
 */
final class Regression_hedge_partial_drain_is_not_completion {

  private static Map<Long, List<byte[]>> units(long... seqs) {
    Map<Long, List<byte[]>> ready = new HashMap<>();
    for (long s : seqs) {
      ready.put(s, new ArrayList<>(List.of(new byte[] {(byte) s})));
    }
    return ready;
  }

  /** Regression: a partial drain stores its blocks and does not stop; the next pass continues. */
  @Test
  void regression_partial_drain_is_not_completion() {
    Map<Long, List<byte[]>> ready = units(0, 1, 2, 3, 5); // 4 still in flight, 5 out of order
    List<byte[]> batch = new ArrayList<>();
    int taken = FromGenesisSync.takeReadyPrefix(false, ready, 0, batch, 2); // cap forces partial
    assertEquals(2, taken, "partial drain must report its units, not completion (-1)");
    assertEquals(2, batch.size(), "the drained blocks are stored, not dropped");
    assertTrue(!ready.containsKey(0L), "head left ready: the old order read this as done");

    int next = FromGenesisSync.takeReadyPrefix(false, ready, 2, batch, 2);
    assertEquals(2, next, "the loop keeps going after a partial drain");
    assertEquals(4, batch.size(), "every drained block reaches the batch");
    assertEquals(-1, FromGenesisSync.takeReadyPrefix(false, ready, 4, batch, 2), "gap at 4 waits");
  }

  /** Positive: everything fetched and drained, header done -> the loop stops after storing. */
  @Test
  void positive_all_drained_then_stops() {
    Map<Long, List<byte[]>> ready = units(0, 1, 2);
    List<byte[]> batch = new ArrayList<>();
    assertEquals(3, FromGenesisSync.takeReadyPrefix(false, ready, 0, batch, 16));
    assertEquals(3, batch.size());
    assertEquals(-1, FromGenesisSync.takeReadyPrefix(false, ready, 3, new ArrayList<>(), 16));
  }

  /** Negative: failure or a missing head stops without draining anything. */
  @Test
  void negative_failure_or_missing_head_does_not_drain() {
    Map<Long, List<byte[]>> ready = units(1, 2); // head 0 missing
    List<byte[]> batch = new ArrayList<>();
    assertEquals(-1, FromGenesisSync.takeReadyPrefix(false, ready, 0, batch, 16));
    assertTrue(batch.isEmpty());
    assertEquals(2, ready.size(), "nothing was drained");

    Map<Long, List<byte[]>> withHead = units(0, 1);
    assertEquals(-1, FromGenesisSync.takeReadyPrefix(true, withHead, 0, batch, 16));
    assertTrue(batch.isEmpty());
    assertEquals(2, withHead.size());
  }
}
