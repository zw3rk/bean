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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (#101 A1): {@link RelayUpstreamListener#acceptLoop} must survive a <b>transient</b>
 * {@code accept()} {@link IOException} and keep listening — it must NOT treat every accept error as
 * shutdown and return permanently.
 *
 * <p>Motivation (the cross-net take-down vector this closes): the unified relay JVM serves
 * preview + preprod + leios in one process. A transient accept error on ONE net's producer dial-in
 * port — most plausibly {@code EMFILE} (file-descriptor exhaustion) caused by a <em>sibling</em>
 * net's connection churn — is not a shutdown signal. The pre-fix loop caught {@code IOException} and
 * {@code return}ed, permanently killing that net's producer dial-in acceptor while the socket stayed
 * bound; only a process restart recovered it. The fix mirrors {@code RelayServer.acceptLoop}: on an
 * {@code IOException} while the listener is NOT closed, log, back off briefly (so a persistent
 * EMFILE cannot hot-spin the CPU on a 1-vCPU box), and continue; return only when {@code close()}
 * has flipped the accepting flag / closed the socket.
 *
 * <p>Test seam: a {@link ServerSocket} whose {@code accept()} throws one injected {@code IOException}
 * before delegating to the real accept. The proof of survival is that the loop calls {@code accept()}
 * a <em>second</em> time (RED: pre-fix it returns after the first throw and never re-accepts), and
 * then genuinely admits a subsequent producer dial-in.
 */
final class Regression_101_upstream_accept_transient_ioe {

  private static final long MAGIC = 2L; // Preview

  private static byte[] seed(int b) {
    byte[] s = new byte[Ed25519.SECRET_KEY_SIZE];
    Arrays.fill(s, (byte) b);
    return s;
  }

  private final byte[] coldVKey = Ed25519.derivePublicKey(seed(0x11));

  private static void await(BooleanSupplier cond, long timeoutMillis) throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not met within " + timeoutMillis + " ms");
      }
      Thread.sleep(20);
    }
  }

  /** A ServerSocket that fails its first {@code accept()} with a transient IOException. */
  private static final class TransientAcceptServerSocket extends ServerSocket {
    private final AtomicInteger acceptCalls = new AtomicInteger();
    private final CountDownLatch secondAcceptReached = new CountDownLatch(1);

    TransientAcceptServerSocket() throws IOException {
      super(0); // bind an ephemeral port
    }

    @Override
    public Socket accept() throws IOException {
      int n = acceptCalls.incrementAndGet();
      if (n == 1) {
        // Simulate a transient EMFILE — NOT a close(): the socket stays open and bound.
        throw new IOException("injected transient accept failure (EMFILE)");
      }
      if (n == 2) {
        secondAcceptReached.countDown();
      }
      return super.accept();
    }
  }

  @Test
  @Timeout(20)
  void aTransientAcceptIoExceptionDoesNotKillTheUpstreamAcceptor() throws Exception {
    WindowedChainReader window = new WindowedChainReader(1000, 1000);
    AtomicBoolean running = new AtomicBoolean(true);
    TransientAcceptServerSocket socket = new TransientAcceptServerSocket();
    try (RelayUpstreamListener listener =
        new RelayUpstreamListener(
            socket,
            MAGIC,
            coldVKey,
            window,
            null,
            running::get,
            1,
            RelayAuth.Policy.defaults(),
            1)) {
      listener.start();

      // Survival proof: after the injected first-accept IOException the loop must reach accept()
      // AGAIN. Pre-fix it returns after the first throw, so this latch never fires (RED).
      assertTrue(
          socket.secondAcceptReached.await(5, TimeUnit.SECONDS),
          "acceptLoop must survive a transient accept IOException and re-accept, not return");

      // End-to-end proof: a subsequent producer dial-in is genuinely admitted (the second,
      // now-blocking accept() returns it and serve() registers the connection).
      try (Socket dialIn = new Socket()) {
        dialIn.connect(new InetSocketAddress("127.0.0.1", listener.port()), 2_000);
        await(() -> listener.activeUpstreamConnections() >= 1, 5_000);
      }

      running.set(false);
    }
  }
}
