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
package com.zw3rk.bean.observability.trace;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.Writer;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

final class LocliTraceEmitterFlushCloseTest {

  @Test
  void concurrentFlushAndCloseAlwaysFinish() throws Exception {
    try (var workers = Executors.newFixedThreadPool(2)) {
      for (int i = 0; i < 30; i++) {
        var emitter = LocliTraceEmitter.async(new StringBuilder());
        emitter.emit("test", Map.of("kind", "event"));
        var start = new CountDownLatch(1);
        var flush =
            workers.submit(
                () -> {
                  start.await();
                  try {
                    emitter.flush();
                  } catch (IOException closed) {
                    assertTrue(closed.getMessage().contains("closed"));
                  }
                  return null;
                });
        var close =
            workers.submit(
                () -> {
                  start.await();
                  emitter.close();
                  return null;
                });
        start.countDown();
        flush.get(2, TimeUnit.SECONDS);
        close.get(2, TimeUnit.SECONDS);
        emitter.close();
      }
    }
  }

  @Test
  void writerFailureReleasesFlushWaitersAndRejectsLaterFlushes() throws Exception {
    var sink = new BlockingWriter(true);
    var emitter = LocliTraceEmitter.async(sink);
    try (var workers = Executors.newSingleThreadExecutor()) {
      try {
        emitter.emit("test", Map.of("kind", "event"));
        assertTrue(sink.entered.await(2, TimeUnit.SECONDS));
        var flushing = workers.submit(() -> assertThrows(IOException.class, emitter::flush));
        awaitPendingBarrier(emitter);
        sink.release.countDown();
        flushing.get(2, TimeUnit.SECONDS);
        assertThrows(IOException.class, emitter::flush);
        assertThrows(IOException.class, emitter::close);
      } finally {
        sink.release.countDown();
      }
    }
  }

  @Test
  void formattingFailureAlsoReleasesBarriersDrainedIntoTheBatch() throws Exception {
    var sink = new BlockingWriter(false);
    var emitter = LocliTraceEmitter.async(sink);
    try (var workers = Executors.newSingleThreadExecutor()) {
      try {
        emitter.emit("test", Map.of("kind", "event"));
        assertTrue(sink.entered.await(2, TimeUnit.SECONDS));
        emitter.emit("test", Map.of("kind", "invalid", "unsupported", new Object()));
        var flushing = workers.submit(() -> assertThrows(IOException.class, emitter::flush));
        awaitPendingBarrier(emitter);
        sink.release.countDown();
        flushing.get(2, TimeUnit.SECONDS);
        assertThrows(IOException.class, emitter::close);
      } finally {
        sink.release.countDown();
      }
    }
  }

  @Test
  void closeHasBoundedWaitEvenWhenSinkIgnoresInterrupts() throws Exception {
    var sink = new BlockingWriter(false);
    var emitter = LocliTraceEmitter.async(sink);
    try (var workers = Executors.newSingleThreadExecutor()) {
      try {
        emitter.emit("test", Map.of("kind", "event"));
        assertTrue(sink.entered.await(2, TimeUnit.SECONDS));
        var closing = workers.submit(() -> assertThrows(IOException.class, emitter::close));
        IOException failure =
            closing.get(LocliTraceEmitter.SHUTDOWN_TIMEOUT_MILLIS + 2_000, TimeUnit.MILLISECONDS);
        assertTrue(failure.getMessage().contains("timed out"));
        assertThrows(IOException.class, emitter::flush);
      } finally {
        sink.release.countDown();
      }
    }
  }

  private static void awaitPendingBarrier(LocliTraceEmitter emitter) throws Exception {
    var lifecycleField = LocliTraceEmitter.class.getDeclaredField("lifecycle");
    var pendingField = LocliTraceEmitter.class.getDeclaredField("pendingBarriers");
    lifecycleField.setAccessible(true);
    pendingField.setAccessible(true);
    Object lifecycle = lifecycleField.get(emitter);
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while (System.nanoTime() < deadline) {
      synchronized (lifecycle) {
        if (!((java.util.Set<?>) pendingField.get(emitter)).isEmpty()) {
          return;
        }
      }
      Thread.sleep(1);
    }
    throw new AssertionError("flush barrier was not admitted");
  }

  private static final class BlockingWriter extends Writer {
    final CountDownLatch entered = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    private final boolean fail;

    BlockingWriter(boolean fail) {
      this.fail = fail;
    }

    @Override
    public void write(char[] chars, int offset, int length) throws IOException {
      entered.countDown();
      boolean interrupted = false;
      while (true) {
        try {
          release.await();
          break;
        } catch (InterruptedException e) {
          interrupted = true;
        }
      }
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
      if (fail) {
        throw new IOException("broken sink");
      }
    }

    @Override
    public void flush() {}

    @Override
    public void close() {}
  }
}
