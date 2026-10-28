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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The forge thread appends through {@link ChainDb#addBlock}. This pins the two disk seams ChainDb
 * writes through: the settle append ({@code SettleAppender}) and the coalesced durability force
 * ({@code DurabilitySync}) run on the dedicated {@code chaindb-settler} / syncer threads, never on
 * the {@code addBlock} caller. It does NOT prove the absence of every other write: {@link
 * ImmutableDb} is final and cannot be wrapped to record all file I/O, and the optional
 * volatile-fragment sidecar is not covered here.
 */
final class Regression_chaindb_settle_and_sync_run_off_caller_thread {

  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = (byte) (n >> 8);
    return h;
  }

  private static ChainDb.Block block(int n) {
    byte[] prev = n == 0 ? new byte[0] : hash(n - 1);
    return new ChainDb.Block(
        n, 100L * n, hash(n), prev, new byte[] {(byte) (n + 100)}, new byte[] {(byte) n});
  }

  @Test
  @Timeout(30)
  void settleAppendAndSyncRunOnTheBackgroundThreadsNotTheCaller(@TempDir Path dir)
      throws Exception {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    List<String> appendThreads = new CopyOnWriteArrayList<>();
    List<String> syncThreads = new CopyOnWriteArrayList<>();
    ChainDb.SettleAppender recording =
        (bn, sl, h, hd, bd) -> {
          appendThreads.add(Thread.currentThread().getName());
          immutable.append(bn, sl, h, hd, bd);
        };
    ChainDb db =
        new ChainDb(
            immutable,
            2,
            recording,
            () -> {
              syncThreads.add(Thread.currentThread().getName());
              immutable.sync();
            },
            5L,
            null);
    String caller = Thread.currentThread().getName();
    List<String> syncsWhileRunning;
    try {
      for (int i = 0; i < 20; i++) {
        assertTrue(db.addBlock(block(i)));
      }
      long deadline = System.nanoTime() + 5_000_000_000L;
      while (syncThreads.isEmpty() && System.nanoTime() < deadline) {
        Thread.sleep(5);
      }
      // Sampled before awaitSettled()/close(), which force on their own (calling) thread.
      syncsWhileRunning = List.copyOf(syncThreads);
      db.awaitSettled(); // a barrier for the caller; it may force on this thread, after the check
    } finally {
      db.close();
    }
    assertEquals(18, appendThreads.size(), "k=2: 18 of 20 blocks settle: " + appendThreads);
    for (String t : appendThreads) {
      assertEquals("chaindb-settler", t, "the settle append ran off the caller thread");
    }
    assertFalse(syncsWhileRunning.isEmpty(), "the coalesced force ran");
    for (String t : syncsWhileRunning) {
      assertFalse(t.equals(caller), "the durability force never runs on the caller: " + t);
    }
  }
}
