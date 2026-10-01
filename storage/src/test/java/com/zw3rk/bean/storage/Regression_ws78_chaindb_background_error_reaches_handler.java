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
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS78: the two {@link ChainDb} background threads are node-wide. Each retries a {@link
 * RuntimeException} itself (LOWLVL-3, ADR-0034); an {@link Error} ends the thread and must reach
 * the handler the node passes (its halt-the-node handler). Before WS78 the threads had no handler
 * of their own: a dead settler wedged the node with one stderr line (the fragment grows until every
 * {@code addBlock} parks), and a dead syncer stopped forcing the settled appends.
 */
final class Regression_ws78_chaindb_background_error_reaches_handler {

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

  private static void await(BooleanSupplier cond, String what) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("not within 10 s: " + what);
      }
      Thread.sleep(10);
    }
  }

  private record Death(String thread, Throwable cause) {}

  @Test
  @Timeout(30)
  void anErrorInTheSettlerReachesTheBackgroundFailureHandler(@TempDir Path dir) throws Exception {
    List<Death> deaths = new CopyOnWriteArrayList<>();
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    ChainDb db =
        new ChainDb(
            immutable,
            2,
            (bn, sl, h, hd, bd) -> {
              throw new StackOverflowError("injected in the settle append");
            },
            immutable::sync,
            60_000,
            (t, e) -> deaths.add(new Death(t.getName(), e)));
    try {
      db.addBlock(block(0));
      db.addBlock(block(1));
      db.addBlock(block(2)); // k=2: block 0 now settles, and the appender throws
      await(() -> !deaths.isEmpty(), "the settler's Error reaches the handler");
      assertEquals("chaindb-settler", deaths.get(0).thread());
      assertTrue(deaths.get(0).cause() instanceof StackOverflowError);
    } finally {
      closeQuietly(db);
    }
  }

  private static void closeQuietly(ChainDb db) {
    try {
      db.close();
    } catch (RuntimeException ignored) {
      // the store's background thread is dead by design here
    }
  }

  @Test
  @Timeout(30)
  void anErrorInTheSyncerReachesTheBackgroundFailureHandler(@TempDir Path dir) throws Exception {
    List<Death> deaths = new CopyOnWriteArrayList<>();
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    ChainDb db =
        new ChainDb(
            immutable,
            2,
            (bn, sl, h, hd, bd) -> immutable.append(bn, sl, h, hd, bd, false),
            () -> {
              throw new OutOfMemoryError("injected in the durability force");
            },
            10,
            (t, e) -> deaths.add(new Death(t.getName(), e)));
    try {
      db.addBlock(block(0));
      db.addBlock(block(1));
      db.addBlock(block(2)); // block 0 settles, so a force is owed
      await(() -> !deaths.isEmpty(), "the syncer's Error reaches the handler");
      assertEquals("chaindb-syncer", deaths.get(0).thread());
      assertTrue(deaths.get(0).cause() instanceof OutOfMemoryError);
    } finally {
      closeQuietly(db);
    }
  }
}
