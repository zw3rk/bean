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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.relay.WindowedChainReader;
import com.zw3rk.bean.storage.ChainDb;
import org.junit.jupiter.api.Test;

/**
 * Regression for the light relay (#58): the recent-body cache must evict <b>consistently with the
 * header window</b>, so a serving thread's read can never leave an in-window block with no body.
 *
 * <p><b>The bug.</b> The body cache was an <em>access-order</em> {@code LinkedHashMap} ({@code
 * accessOrder=true}), while the header window evicts in insertion order. A {@code block()} read
 * calls {@code bodyCache.get()}, which (access-order) moves that body to MRU. The next {@code
 * addBlock}'s {@code put} then fires {@code removeEldestEntry} and evicts the
 * least-recently-<em>read</em> body — which can be a block that is still in the header window, NOT
 * the oldest block the window itself evicts. The result is a header in the window with its body
 * gone from the cache; with no refetch wired (the default relay config), {@code block()} returns
 * empty and {@code BlockFetchServer} serves that advertised block as missing (a short/gapped batch
 * to the downstream peer).
 *
 * <p><b>The fix.</b> The cache uses <em>insertion-order</em> eviction ({@code accessOrder=false}),
 * so its eldest is always the oldest-inserted block — exactly what the window evicts — and a read
 * can never change the eviction victim. This test reads an old body, then grows the chain, and
 * asserts every block still in the window still has its body. Under the buggy access-order cache,
 * the middle block's body was evicted and this failed.
 */
final class Regression_58_relay_body_cache_consistent_with_window {

  private static byte[] hash(int i) {
    byte[] h = new byte[32];
    h[0] = (byte) i;
    return h;
  }

  private static Point point(int i) {
    return Point.at(100L * i, hash(i));
  }

  private static ChainDb.Block block(int i) {
    byte[] prev = i == 0 ? new byte[0] : hash(i - 1);
    return new ChainDb.Block(
        i, 100L * i, hash(i), prev, ("h" + i).getBytes(), ("b" + i).getBytes());
  }

  @Test
  void aServingReadNeverEvictsAnInWindowBlocksBody() {
    // maxHeaders == maxBodies: the body cache is meant to mirror the header window exactly.
    WindowedChainReader reader = new WindowedChainReader(3, 3);
    for (int i = 0; i <= 2; i++) {
      reader.addBlock(block(i)); // window [0,1,2], bodies {0,1,2}
    }

    // A serving peer reads an OLD block's body. Under an access-order cache this moves block 0 to
    // MRU, making block 1 the eviction victim on the next put.
    assertTrue(reader.block(point(0)).isPresent());

    // The relay follows a new block: window becomes [1,2,3].
    reader.addBlock(block(3));

    // Every block still in the window MUST still have a cached body (the bug dropped block 1's).
    assertTrue(reader.block(point(1)).isPresent(), "in-window block 1 keeps its body");
    assertTrue(reader.block(point(2)).isPresent(), "in-window block 2 keeps its body");
    assertTrue(reader.block(point(3)).isPresent(), "in-window block 3 keeps its body");
    assertTrue(reader.block(point(0)).isEmpty(), "the evicted (oldest) block 0 is correctly gone");
  }
}
