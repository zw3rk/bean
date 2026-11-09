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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * ZD51: a RuntimeException in the accept loop's per-iteration bookkeeping, after the connection
 * permit was taken, used to leave the permit (and the socket) held forever: each fault shrank the
 * inbound surface by one slot.
 */
final class Regression_zd51_accept_fault_releases_the_slot {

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

  /** The first accept() yields a socket whose address getter throws, as in Regression_101. */
  private static final class FaultyThenReal extends ServerSocket {
    private final AtomicInteger accepts = new AtomicInteger();
    private final CountDownLatch secondAccept = new CountDownLatch(1);
    volatile Socket faulty;

    FaultyThenReal() throws IOException {
      super(0, 50, LoopbackBind.address());
    }

    @Override
    public Socket accept() throws IOException {
      int n = accepts.incrementAndGet();
      if (n == 1) {
        faulty =
            new Socket() {
              @Override
              public InetAddress getInetAddress() {
                throw new RuntimeException("injected cap-path failure");
              }
            };
        return faulty;
      }
      if (n == 2) {
        secondAccept.countDown();
      }
      return super.accept();
    }
  }

  @Test
  @Timeout(30)
  void aFaultAfterTheSlotWasTakenGivesTheSlotBack() throws Exception {
    FaultyThenReal socket = new FaultyThenReal();
    try (RelayServer relay =
        new RelayServer(
            socket,
            2L,
            emptyReader(),
            null,
            (base, peer) -> base,
            peer -> {},
            peer -> {},
            256,
            false,
            false)) {
      relay.start();
      assertTrue(socket.secondAccept.await(20, TimeUnit.SECONDS), "the loop must keep accepting");
      assertEquals(0, relay.activeConnections(), "the faulted iteration must not keep its permit");
      assertTrue(socket.faulty.isClosed(), "and must close its socket");
    }
  }
}
