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
package com.zw3rk.bean.node.mithril.history;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * ZD94 body-idle guard: it aborts a read that has been BLOCKED for longer than the budget, not a
 * prompt body whose consumer paused between reads. The tar extractor writes each entry to disk
 * between reads; on a loaded host that pause outlasted the 400 ms budget of {@code
 * Regression_zd92_zd207_history.zd94_aPromptBodyStillSucceeds}, the guard closed a healthy body
 * ("IOException: closed" under "body stalled"), and the fetch failed as a stall.
 */
final class Regression_zd94_idle_guard_times_blocked_reads_only {

  private static final Duration IDLE = Duration.ofMillis(50);

  /** (+) A consumer pause between reads is not a stall: the body stays open and reads on. */
  @Test
  @Timeout(30)
  void aConsumerPauseBetweenReadsIsNotAStall() throws Exception {
    byte[] body = {1, 2, 3, 4};
    var guard = new MithrilCdnClient.IdleGuardInputStream(new ByteArrayInputStream(body), IDLE);
    assertEquals(1, guard.read());
    Thread.sleep(4 * IDLE.toMillis()); // the consumer is busy (e.g. writing an entry to disk)
    guard.check(); // the watchdog tick that lands in the pause
    assertFalse(guard.timedOut, "no read was blocked: the pause is the consumer's, not the body's");
    byte[] rest = new byte[3];
    assertEquals(3, guard.read(rest, 0, 3));
    assertArrayEquals(new byte[] {2, 3, 4}, rest);
  }

  /** (-) A read that blocks past the budget is still aborted. */
  @Test
  @Timeout(30)
  void aReadBlockedPastTheBudgetIsAborted() throws Exception {
    var guard = new MithrilCdnClient.IdleGuardInputStream(new SilentBody(), IDLE);
    CompletableFuture<Integer> read =
        CompletableFuture.supplyAsync(
            () -> {
              try {
                return guard.read();
              } catch (IOException e) {
                throw new UncheckedIOException(e);
              }
            },
            task -> Thread.ofVirtual().start(task)); // not the 1-worker common pool of 2 vCPUs
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (!guard.timedOut && System.nanoTime() < deadline) {
      Thread.sleep(IDLE.toMillis());
      guard.check();
    }
    assertTrue(guard.timedOut, "a read blocked past the budget is a stall");
    var failure = assertThrows(ExecutionException.class, () -> read.get(20, TimeUnit.SECONDS));
    assertTrue(failure.getCause() instanceof UncheckedIOException, failure.toString());
  }

  /** A body that never delivers: a read blocks until the guard closes it, like an HTTP body. */
  private static final class SilentBody extends InputStream {
    private final CountDownLatch closed = new CountDownLatch(1);

    @Override
    public int read() throws IOException {
      try {
        closed.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      throw new IOException("closed");
    }

    @Override
    public void close() {
      closed.countDown();
    }
  }
}
