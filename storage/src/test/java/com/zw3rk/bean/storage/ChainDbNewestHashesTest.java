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
package com.zw3rk.bean.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link ChainDb#newestHashes}: the newest blocks of the CURRENT chain, newest first, across the
 * volatile/immutable boundary and after a fork switch — the rc-2026w47 Leios vote window's source
 * ({@code take leiosVoteWindow . AF.toNewestFirst <$> getCurrentChain}).
 */
final class ChainDbNewestHashesTest {

  private static byte[] hashV(int n, int variant) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = (byte) variant;
    return h;
  }

  private static ChainDb.Block block(int n, int variant, byte[] prev) {
    return new ChainDb.Block(
        n, 100L * n, hashV(n, variant), prev, new byte[] {(byte) n}, new byte[] {(byte) n});
  }

  private static ChainDb.Block main(int n) {
    return block(n, 0, n == 0 ? new byte[0] : hashV(n - 1, 0));
  }

  @Test
  void emptyChainHasNoNewestHashes(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      assertTrue(db.newestHashes(8).isEmpty());
    }
  }

  @Test
  void newestFirstAndShortWhenTheChainIsShort(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      for (int i = 0; i <= 2; i++) {
        db.addBlock(main(i));
      }
      List<byte[]> newest = db.newestHashes(8);
      assertEquals(3, newest.size());
      for (int i = 0; i < 3; i++) {
        assertArrayEquals(hashV(2 - i, 0), newest.get(i));
      }
    }
  }

  @Test
  void spansTheImmutableBoundary(@TempDir Path dir) {
    // k = 3: most of the twelve blocks settle into the immutable store.
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 3)) {
      for (int i = 0; i <= 11; i++) {
        db.addBlock(main(i));
      }
      db.awaitSettled();
      List<byte[]> newest = db.newestHashes(8);
      assertEquals(8, newest.size());
      for (int i = 0; i < 8; i++) {
        assertArrayEquals(hashV(11 - i, 0), newest.get(i), "position " + i);
      }
    }
  }

  @Test
  void followsAForkSwitch(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      for (int i = 0; i <= 5; i++) {
        db.addBlock(main(i));
      }
      ChainDb.Block f4 = block(4, 1, hashV(3, 0));
      ChainDb.Block f5 = block(5, 1, hashV(4, 1));
      ChainDb.Block f6 = block(6, 1, hashV(5, 1));
      assertTrue(db.switchToFork(hashV(3, 0), List.of(f4, f5, f6)));
      List<byte[]> newest = db.newestHashes(4);
      assertArrayEquals(hashV(6, 1), newest.get(0));
      assertArrayEquals(hashV(5, 1), newest.get(1));
      assertArrayEquals(hashV(4, 1), newest.get(2));
      assertArrayEquals(hashV(3, 0), newest.get(3));
    }
  }
}
