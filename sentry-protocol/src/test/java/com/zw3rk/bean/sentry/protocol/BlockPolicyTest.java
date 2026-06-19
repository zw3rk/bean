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
package com.zw3rk.bean.sentry.protocol;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

final class BlockPolicyTest {

  private static byte[] hash(int v) {
    byte[] out = new byte[32];
    Arrays.fill(out, (byte) v);
    return out;
  }

  @Test
  void headersOnlyNeverFetches() {
    assertFalse(BlockPolicy.headersOnly().fetchBody(hash(1), new SeenCache(10)));
  }

  @Test
  void firstPeerFetchesEachBlockOnce() {
    SeenCache seen = new SeenCache(10);
    BlockPolicy p = BlockPolicy.bodyFirstPeer();
    assertTrue(p.fetchBody(hash(1), seen), "first announcer fetches the body");
    assertFalse(p.fetchBody(hash(1), seen), "a second announcer does not refetch");
    assertTrue(p.fetchBody(hash(2), seen), "a different block fetches");
  }

  @Test
  void aggressiveAlwaysFetches() {
    SeenCache seen = new SeenCache(10);
    BlockPolicy p = BlockPolicy.bodyAggressive();
    assertTrue(p.fetchBody(hash(1), seen));
    assertTrue(p.fetchBody(hash(1), seen), "aggressive refetches the same block from every peer");
  }
}
