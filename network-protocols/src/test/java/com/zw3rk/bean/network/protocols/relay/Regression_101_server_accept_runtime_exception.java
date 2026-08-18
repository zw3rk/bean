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
package com.zw3rk.bean.network.protocols.relay;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (#101 A3): {@link RelayServer}'s public fan-out {@code acceptLoop} must survive a
 * {@link RuntimeException} thrown in the per-iteration cap bookkeeping — not only an {@code
 * IOException} from {@code accept()}. Pre-fix the loop's {@code try} wrapped ONLY {@code accept()}
 * and caught only {@code IOException}; a RuntimeException from the cap path (here {@code
 * tryAcquireIp(socket.getInetAddress())}) propagated out of {@code acceptLoop} and killed the accept
 * thread. In the unified preview+preprod+leios JVM that would drop one net's peers entirely.
 *
 * <p>The fix wraps the whole per-iteration body (accept + cap bookkeeping + serve spawn) in one
 * {@code try} and widens the catch to {@code IOException | RuntimeException}, logging + backing off
 * + continuing while the close flag is unset.
 *
 * <p>Seam: a {@link ServerSocket} whose first {@code accept()} returns a socket whose {@code
 * getInetAddress()} throws (exactly the cap-path call), then delegates to the real accept. Survival
 * is proven by the loop reaching {@code accept()} a SECOND time (RED pre-fix: it dies after the
 * first throw and never re-accepts), then genuinely serving a subsequent dial-in.
 */
final class Regression_101_server_accept_runtime_exception {

  private static ChainReader emptyReader() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }

  private static void await(BooleanSupplier cond, long timeoutMillis) throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not met within " + timeoutMillis + " ms");
      }
      Thread.sleep(20);
    }
  }

  /** A ServerSocket whose first accept() yields a socket whose getInetAddress() throws. */
  private static final class CapPathThrowingServerSocket extends ServerSocket {
    private final AtomicInteger accepts = new AtomicInteger();
    private final CountDownLatch secondAcceptReached = new CountDownLatch(1);

    CapPathThrowingServerSocket() throws IOException {
      super(0); // bind an ephemeral port
    }

    @Override
    public Socket accept() throws IOException {
      int n = accepts.incrementAndGet();
      if (n == 1) {
        // A per-iteration cap-path RuntimeException: acceptLoop calls
        // tryAcquireIp(socket.getInetAddress()), so a throwing getInetAddress() reproduces the
        // exact class of failure (NOT an IOException, NOT a close).
        return new Socket() {
          @Override
          public InetAddress getInetAddress() {
            throw new RuntimeException("injected cap-path failure");
          }
        };
      }
      if (n == 2) {
        secondAcceptReached.countDown();
      }
      return super.accept();
    }
  }

  @Test
  @Timeout(20)
  void aRuntimeExceptionInTheCapPathDoesNotKillTheAcceptLoop() throws Exception {
    CapPathThrowingServerSocket socket = new CapPathThrowingServerSocket();
    try (RelayServer relay =
        new RelayServer(
            socket,
            2L,
            emptyReader(),
            /* txConsumer= */ null,
            /* perPeerReader= */ (base, peer) -> base,
            /* onPeerConnected= */ peer -> {},
            /* onPeerDisconnected= */ peer -> {},
            /* maxConnections= */ 256,
            /* forwardedInbound= */ false,
            /* expectProxyHeader= */ false)) {
      relay.start();

      // Survival proof: after the injected cap-path RuntimeException the loop must reach accept()
      // AGAIN. Pre-fix it dies after the first throw, so this latch never fires (RED).
      assertTrue(
          socket.secondAcceptReached.await(30, TimeUnit.SECONDS),
          "acceptLoop must survive a cap-path RuntimeException and re-accept, not die");

      // End-to-end proof: a subsequent dial-in is genuinely admitted and served — activeConnections
      // rises above its post-injection baseline (relative, so the one permit the injected iteration
      // leaked before throwing does not matter).
      int baseline = relay.activeConnections();
      try (Socket dialIn = new Socket()) {
        dialIn.connect(new InetSocketAddress("127.0.0.1", relay.port()), 2_000);
        // 30 s, not 5 s. The property under test is SURVIVAL — that the accept loop admits a
        // later connection at all — not that it does so within a wall-clock budget. Five seconds is
        // ample on an idle machine and not always ample under a fully parallel `make check`, where
        // this failed once with "condition not met within 5000 ms" while passing 3/3 in isolation.
        // A liveness test that fails on scheduling luck teaches people to ignore red, which costs
        // more than it catches; the assertion itself is unchanged and still fails if the loop dies.
        await(() -> relay.activeConnections() > baseline, 30_000);
      }
    }
  }
}
