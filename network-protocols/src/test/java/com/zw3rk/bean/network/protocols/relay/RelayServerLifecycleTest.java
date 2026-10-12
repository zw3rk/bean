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
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

final class RelayServerLifecycleTest {

  @Test
  @Timeout(10)
  void closeRetainsCancelsAndJoinsTheAcceptTask() throws Exception {
    BlockingServerSocket socket = new BlockingServerSocket();
    RelayServer server =
        new RelayServer(
            socket,
            2,
            emptyChain(),
            null,
            (reader, peer) -> reader,
            peer -> {},
            peer -> {},
            1,
            false,
            false);
    server.start();
    assertTrue(socket.accepting.await(5, TimeUnit.SECONDS));

    server.close();

    assertEquals(0, server.ownedTaskCount());
  }

  @Test
  @Timeout(10)
  void closeRetainsCancelsAndJoinsAnAcceptedConnectionTask() throws Exception {
    RelayServer server = LoopbackBind.relay(2, emptyChain());
    server.start();
    try (Socket ignored = new Socket(LoopbackBind.host(), server.port())) {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (server.activeConnections() == 0 && System.nanoTime() < deadline) {
        Thread.sleep(10);
      }
      assertEquals(1, server.activeConnections());

      server.close();

      assertEquals(0, server.ownedTaskCount());
      assertEquals(0, server.activeConnections());
    }
  }

  private static ChainReader emptyChain() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.of(Point.ORIGIN);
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

  private static final class BlockingServerSocket extends ServerSocket {
    private final CountDownLatch accepting = new CountDownLatch(1);
    private final CountDownLatch closed = new CountDownLatch(1);

    private BlockingServerSocket() throws IOException {
      super();
    }

    @Override
    public Socket accept() throws IOException {
      accepting.countDown();
      try {
        closed.await();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
      throw new SocketException("closed");
    }

    @Override
    public void close() {
      closed.countDown();
    }

    @Override
    public boolean isClosed() {
      return closed.getCount() == 0;
    }
  }
}
