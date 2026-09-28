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
package com.zw3rk.bean.network.mux;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * N-PROMO. {@code firstIngressOutside} and {@code close} used to publish two different volatiles
 * ({@code ingressWatch}, then {@code closed}) with no common lock. That is Dekker's algorithm, which
 * a pair of volatiles does not implement: each thread can miss the other's write and leave the
 * future pending. A latch cannot show that failure — the latch itself would publish both writes —
 * so this pins the invariant the lock provides: whatever the interleaving, close completes the
 * watch.
 */
final class Regression_n_promo_ingress_watch_lock {

  private static final Set<Integer> PRE_AUTH = Set.of(MiniProtocolId.HANDSHAKE.number());

  @Test
  @Timeout(30)
  void closeNeverLeavesTheWatchPending() throws Exception {
    for (int i = 0; i < 200; i++) {
      PipedInputStream nearIn = new PipedInputStream(1 << 12);
      PipedOutputStream farOut = new PipedOutputStream(nearIn);
      PipedOutputStream nearOut = new PipedOutputStream(new PipedInputStream(1 << 12));
      Mux near = new Mux(new StreamBearer(nearIn, nearOut));
      near.start();
      CountDownLatch ready = new CountDownLatch(2);
      CountDownLatch go = new CountDownLatch(1);
      AtomicReference<Throwable> failed = new AtomicReference<>();
      AtomicReference<java.util.concurrent.CompletableFuture<Integer>> watch =
          new AtomicReference<>();
      Thread registrar =
          Thread.ofPlatform()
              .start(
                  () -> {
                    ready.countDown();
                    await(go);
                    try {
                      watch.set(near.firstIngressOutside(PRE_AUTH));
                    } catch (Throwable t) {
                      failed.set(t);
                    }
                  });
      Thread closer =
          Thread.ofPlatform()
              .start(
                  () -> {
                    ready.countDown();
                    await(go);
                    near.close();
                  });
      ready.await();
      go.countDown();
      registrar.join();
      closer.join();
      if (failed.get() != null) {
        throw new AssertionError("register threw", failed.get());
      }
      ExecutionException closed =
          assertThrows(
              ExecutionException.class,
              () -> watch.get().get(2, TimeUnit.SECONDS),
              "iteration " + i + " left the watch pending");
      assertInstanceOf(MuxException.class, closed.getCause());
      farOut.close();
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }
}
