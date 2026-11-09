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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * ZD99 / ZD100: an Error inside a deadline call or a fetch worker is terminal. It is neither
 * rewrapped into a retryable ProtocolException nor swallowed by a dead worker thread.
 */
final class Regression_zd99_zd100_terminal_errors_fail_the_run {

  @Test
  void anErrorInsideTheDeadlineCallIsRethrownAsTheError() {
    ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    try {
      AssertionError boom = new AssertionError("boom");
      AssertionError got =
          assertThrows(
              AssertionError.class,
              () ->
                  FromGenesisSync.withDeadline(
                      pool,
                      () -> {
                        throw boom;
                      },
                      5_000,
                      "test"));
      assertSame(boom, got);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void aRuntimeExceptionInsideTheDeadlineCallStillTakesTheRetryPath() {
    ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    try {
      IllegalStateException conn = new IllegalStateException("conn reset");
      assertSame(
          conn,
          assertThrows(
              IllegalStateException.class,
              () ->
                  FromGenesisSync.withDeadline(
                      pool,
                      () -> {
                        throw conn;
                      },
                      5_000,
                      "test")));
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void aWorkerThatDiesOfAnErrorFailsTheRunAndStopsIt() {
    AtomicReference<Throwable> failure = new AtomicReference<>();
    AtomicBoolean stop = new AtomicBoolean();
    OutOfMemoryError oom = new OutOfMemoryError("heap");
    FromGenesisSync.failOnThrowable(
        () -> {
          throw oom;
        },
        failure,
        stop);
    assertSame(oom, failure.get());
    assertTrue(stop.get(), "the other stages are told to stop");
  }

  @Test
  void aWorkerThatFinishesCleanlyLeavesTheRunAlone() {
    AtomicReference<Throwable> failure = new AtomicReference<>();
    AtomicBoolean stop = new AtomicBoolean();
    FromGenesisSync.failOnThrowable(() -> {}, failure, stop);
    assertNull(failure.get());
    assertFalse(stop.get());
  }

  /** The thread the fetch stage really starts must route an Error into the run's failure. */
  @Test
  void aStartedWorkerThreadThatDiesOfAnErrorFailsTheRunAndStopsIt() throws Exception {
    AtomicReference<Throwable> failure = new AtomicReference<>();
    AtomicBoolean stop = new AtomicBoolean();
    OutOfMemoryError oom = new OutOfMemoryError("heap");
    Thread t =
        FromGenesisSync.startWorker(
            "test-worker",
            () -> {
              throw oom;
            },
            failure,
            stop);
    t.join(5_000);
    assertSame(oom, failure.get());
    assertTrue(stop.get());
  }
}
