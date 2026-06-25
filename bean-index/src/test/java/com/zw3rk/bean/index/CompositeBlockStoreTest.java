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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

final class CompositeBlockStoreTest {

  @Test
  void servesSettledHistoryAndVolatileLiveTip() {
    InMemoryBlockStore settled = new InMemoryBlockStore(10);
    InMemoryBlockStore live = new InMemoryBlockStore(10);
    byte[] settledHash = Fixtures.hash32(0x11);
    byte[] liveHash = Fixtures.hash32(0x22);
    settled.put(1, settledHash, new byte[] {1});
    live.put(2, liveHash, new byte[] {2});

    CompositeBlockStore store = new CompositeBlockStore(settled, live);

    assertArrayEquals(new byte[] {1}, store.blockByHeight(1).orElseThrow());
    assertArrayEquals(new byte[] {2}, store.blockByHeight(2).orElseThrow());
    assertArrayEquals(new byte[] {1}, store.blockByHash(settledHash).orElseThrow());
    assertArrayEquals(new byte[] {2}, store.blockByHash(liveHash).orElseThrow());
    assertArrayEquals(new byte[] {2}, store.tipBlock().orElseThrow());
    assertEquals(1, store.lowestHeight().orElseThrow());
    assertEquals(List.of(List.of((byte) 1), List.of((byte) 2)), boxed(store.range(1, 2)));
  }

  @Test
  void volatileBlockWinsWhenStoresOverlap() {
    InMemoryBlockStore settled = new InMemoryBlockStore(10);
    InMemoryBlockStore live = new InMemoryBlockStore(10);
    byte[] hash = Fixtures.hash32(0x33);
    settled.put(7, hash, new byte[] {1});
    live.put(7, hash, new byte[] {9});

    CompositeBlockStore store = new CompositeBlockStore(settled, live);

    assertArrayEquals(new byte[] {9}, store.blockByHeight(7).orElseThrow());
    assertArrayEquals(new byte[] {9}, store.blockByHash(hash).orElseThrow());
  }

  private static List<List<Byte>> boxed(List<byte[]> blocks) {
    return blocks.stream()
        .map(
            bytes -> {
              java.util.ArrayList<Byte> out = new java.util.ArrayList<>(bytes.length);
              for (byte b : bytes) {
                out.add(b);
              }
              return List.copyOf(out);
            })
        .toList();
  }
}
