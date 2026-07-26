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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.storage.ChainDb;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * TW-1 (#173): {@link WindowedChainReader} emits ONE {@code [tip-arrival]} line per NEW block
 * adopted into the served window, via ALL ingest paths — the pull-follow {@code addBlock}, the SW-2
 * producer push {@code addBlock(…, "push")}, the header-only swarm gossip {@code addHeader}, and
 * the swarm {@code reanchorAhead}. Positive: each path emits one correctly-tagged arrival.
 * Negative: a non-linking block emits nothing, and a window with no sink wired never emits (and
 * never throws).
 */
final class WindowedChainReaderArrivalTest {

  private static byte[] hash(int i) {
    byte[] h = new byte[32];
    h[0] = (byte) i;
    h[1] = (byte) 0xBE;
    h[2] = (byte) 0xEF;
    return h;
  }

  private static ChainDb.Block block(int i) {
    byte[] prev = i == 0 ? new byte[0] : hash(i - 1);
    return new ChainDb.Block(
        i, 100L * i, hash(i), prev, ("h" + i).getBytes(), ("b" + i).getBytes());
  }

  private static WindowedChainReader windowWithSink(List<TipArrival> out) {
    return new WindowedChainReader(64, new InMemoryBodyStore(64), null, "preview", out::add);
  }

  @Test
  void pullAndPushFullBlocksBothEmitDistinctVia() {
    List<TipArrival> arrivals = new ArrayList<>();
    WindowedChainReader w = windowWithSink(arrivals);

    assertTrue(w.addBlock(block(0))); // pull-follow default
    assertTrue(w.addBlock(block(1), "push")); // SW-2 producer push

    assertEquals(2, arrivals.size());
    assertEquals("pull", arrivals.get(0).via());
    assertEquals("preview", arrivals.get(0).net());
    assertEquals(0, arrivals.get(0).blockNo());
    assertEquals("00beef00", arrivals.get(0).hash8()); // first 4 bytes of hash(0)

    assertEquals("push", arrivals.get(1).via());
    assertEquals(1, arrivals.get(1).blockNo());
    assertEquals("01beef00", arrivals.get(1).hash8());
  }

  @Test
  void headerGossipAndReanchorEmitTheirOwnVia() {
    List<TipArrival> arrivals = new ArrayList<>();
    WindowedChainReader w = windowWithSink(arrivals);

    assertTrue(w.addHeader(0, 0, hash(0), new byte[0], "h0".getBytes()));
    assertEquals("swarm-hdr", arrivals.get(arrivals.size() - 1).via());

    // reanchorAhead jumps strictly ahead of the current tip (blockNo 0 → 9).
    assertTrue(w.reanchorAhead(9, 900, hash(9), hash(8), "h9".getBytes()));
    assertEquals("reanchor", arrivals.get(arrivals.size() - 1).via());
    assertEquals(9, arrivals.get(arrivals.size() - 1).blockNo());
  }

  @Test
  void aNonLinkingBlockEmitsNothing() {
    List<TipArrival> arrivals = new ArrayList<>();
    WindowedChainReader w = windowWithSink(arrivals);
    assertTrue(w.addBlock(block(0)));
    arrivals.clear();
    // block(2) does not link the current tip (block 0) → refused, no arrival.
    assertFalse(w.addBlock(block(2)));
    assertTrue(arrivals.isEmpty());
  }

  @Test
  void aWindowWithoutASinkNeverEmitsAndNeverThrows() {
    WindowedChainReader w = new WindowedChainReader(64, 64); // no sink
    assertTrue(w.addBlock(block(0)));
    assertTrue(w.addBlock(block(1), "push"));
    assertTrue(w.addHeader(2, 200, hash(2), hash(1), "h2".getBytes()));
    // no exception, no observable emit — the arrival machinery is a no-op off the relay.
  }
}
