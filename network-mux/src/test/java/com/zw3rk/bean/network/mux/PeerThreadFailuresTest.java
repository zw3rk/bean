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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** WS78: the per-connection thread policy — the connection ends, the rest of the node does not. */
final class PeerThreadFailuresTest {

  /** A bearer that parks every read until it is closed: a live, idle connection. */
  static final class IdleBearer implements MuxBearer {
    private final java.util.concurrent.CountDownLatch closed =
        new java.util.concurrent.CountDownLatch(1);

    @Override
    public void readFully(byte[] dst, int off, int len) {
      try {
        closed.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      throw new MuxException("idle bearer closed");
    }

    @Override
    public void writeFully(byte[] src, int off, int len) {}

    @Override
    public void close() {
      closed.countDown();
    }
  }

  private static void runOn(Thread.UncaughtExceptionHandler handler, Throwable thrown)
      throws InterruptedException {
    Thread t =
        Thread.ofVirtual()
            .uncaughtExceptionHandler(handler)
            .start(
                () -> {
                  if (thrown instanceof RuntimeException r) {
                    throw r;
                  }
                  throw (Error) thrown;
                });
    t.join(TimeUnit.SECONDS.toMillis(5));
  }

  @Test
  @Timeout(10)
  void anyThrowableClosesTheConnectionAndIsCounted() throws Exception {
    for (Throwable thrown :
        new Throwable[] {new StackOverflowError("injected"), new IllegalStateException("x")}) {
      Mux mux = new Mux(new IdleBearer()).peerLabel("ws78-peer");
      mux.start();
      long before = PeerThreadFailures.shared().failures("ws78-role");
      runOn(PeerThreadFailures.endsConnection("ws78-role", mux), thrown);
      assertTrue(mux.isClosed(), "the connection is closed: " + thrown);
      assertEquals(before + 1, PeerThreadFailures.shared().failures("ws78-role"));
    }
  }

  @Test
  @Timeout(10)
  void aNonEssentialResponderKeepsTheBearerOnAnExceptionButNotOnAnError() throws Exception {
    Mux mux = new Mux(new IdleBearer()).peerLabel("ws78-peer");
    mux.start();
    long before = PeerThreadFailures.shared().failures("ws78-txsub");
    runOn(PeerThreadFailures.endsConnectionOnError("ws78-txsub", mux), new IllegalStateException());
    assertFalse(mux.isClosed(), "a RuntimeException ends only this mini-protocol");
    runOn(PeerThreadFailures.endsConnectionOnError("ws78-txsub", mux), new StackOverflowError());
    assertTrue(mux.isClosed(), "an Error ends the connection");
    assertEquals(before + 2, PeerThreadFailures.shared().failures("ws78-txsub"));
  }

  @Test
  @Timeout(10)
  void aConnectionWithoutAMuxIsClosedThroughItsCloseable() throws Exception {
    AtomicInteger closes = new AtomicInteger();
    runOn(
        PeerThreadFailures.endsConnection(
            "ws78-socket", "inbound:/1.2.3.4:5", closes::incrementAndGet),
        new OutOfMemoryError("injected"));
    assertEquals(1, closes.get());
  }

  @Test
  void aFailingCloseIsStillCounted() {
    PeerThreadFailures registry = new PeerThreadFailures();
    registry.recordConnectionFailure(
        "r",
        "p",
        new Error("x"),
        () -> {
          throw new IllegalStateException("close failed");
        });
    assertEquals(1, registry.failures("r"));
    assertEquals(java.util.Map.of("r", 1L), registry.counts());
  }
}
