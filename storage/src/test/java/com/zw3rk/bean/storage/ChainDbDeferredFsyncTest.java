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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Coalesced settlement fsync (ADR-0034). Master already moves the settlement <em>append</em> off
 * the forge thread via the async settler ({@link ChainDb#settleOldestBeyondK}); this pins the next
 * step — the settler appends with {@code fsync=false} and a background daemon coalesces the
 * durability fsync on a cadence, so the settler drains a burst without an fsync per block (one
 * force flushes the whole file's pending appends).
 *
 * <p>The settling block is {@code k}-deep (final) and already on the network, so a crash losing the
 * un-synced tail is recoverable — {@link Segment#scan()} drops the torn tail on reopen (covered by
 * {@code ImmutableDbTest}) and {@link ChainDb#close()} force-syncs as the backstop.
 *
 * <p>NB — unlike the inline-settle predecessor, master settles asynchronously, so the test crosses
 * the settle barrier with {@link ChainDb#awaitSettled()} before observing the immutable store.
 */
final class ChainDbDeferredFsyncTest {

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    return h;
  }

  private static ChainDb.Block block(int n) {
    byte[] prev = n == 0 ? new byte[0] : hash(n - 1);
    return new ChainDb.Block(
        n, 100L * n, hash(n), prev, new byte[] {(byte) (n + 100)}, new byte[] {(byte) n});
  }

  private static ChainDb open(Path dir, int k) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), k);
  }

  @Test
  void settlementDefersTheFsync_thenSyncPersists_andSurvivesReopen(@TempDir Path dir) {
    try (ChainDb db = open(dir, 2)) {
      db.addBlock(block(0));
      db.addBlock(block(1));
      db.addBlock(
          block(2)); // volatile window shrinks to {1,2}; block 0 settles into the ImmutableDb
      db.awaitSettled(); // master settles asynchronously — cross the barrier before observing disk

      assertEquals(1, db.immutable().size(), "block 0 settled out of the k=2 volatile window");
      assertEquals(
          0,
          db.immutable().fsyncCount(),
          "settlement must append fsync=false — the settler can't block on a durability barrier per"
              + " block");

      db.sync(); // the coalesced durability fsync, driven explicitly here for determinism
      assertEquals(1, db.immutable().fsyncCount(), "sync() issues the one deferred fsync");
    }
    // Durable across a clean reopen (we synced before close; close() also force-syncs as backstop).
    try (ChainDb db = open(dir, 2)) {
      assertTrue(db.immutable().atNumber(0).isPresent(), "settled block is durable after reopen");
    }
  }
}
