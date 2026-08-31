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

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotifyServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosServable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * PLAN-RELAY-leios-carriage.md §7, A4.1 (task #26's characterization): a {@link
 * DemoLeiosNotifyServer} whose {@link DemoLeiosNotifyServer.Source} parks OFF the mux (e.g. a
 * monitor {@code wait()}, exactly the shape {@code LeiosVoteBuffer}'s exhausted-hold and {@code
 * LeiosRelayStore}'s subscription both use) survives a bare {@code mux.close()} — the whole reason
 * {@link com.zw3rk.bean.node.relay.N2nResponders#startLeios} returns an interrupt-and-join
 * handle instead of relying on the mux teardown alone.
 */
final class N2nRespondersLeiosCloseTest {

  private ServerSocket listener;
  private Socket clientSocket;
  private Socket serverSocket;
  private Mux clientMux;
  private Mux serverMux;

  @AfterEach
  void tearDown() throws IOException {
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
    if (listener != null) {
      listener.close();
    }
  }

  private void wire() throws IOException {
    listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
    clientSocket = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
    serverSocket = listener.accept();
    clientSocket.setTcpNoDelay(true);
    serverSocket.setTcpNoDelay(true);
    clientMux =
        new Mux(new StreamBearer(clientSocket.getInputStream(), clientSocket.getOutputStream()));
    serverMux =
        new Mux(new StreamBearer(serverSocket.getInputStream(), serverSocket.getOutputStream()));
    clientMux.start();
    serverMux.start();
  }

  /**
   * A layer whose notify Source parks on its own monitor — off the mux entirely, by design.
   * {@code entered} fires once {@code next()} is genuinely parked; {@code exited} fires once it has
   * left {@code next()} for any reason (interrupted, here).
   */
  private static final class ParkedOffMuxLayer implements LeiosServable {
    private final Object monitor = new Object();
    final CountDownLatch entered = new CountDownLatch(1);
    final CountDownLatch exited = new CountDownLatch(1);

    @Override
    public DemoLeiosNotifyServer.Source notificationSource() {
      return () -> {
        try {
          synchronized (monitor) {
            entered.countDown();
            monitor.wait(); // never notified — released only by an interrupt
          }
          throw new IllegalStateException("unreachable");
        } finally {
          exited.countDown();
        }
      };
    }

    @Override
    public Optional<DemoLeiosFetch.Block> block(DemoPoint point) {
      return Optional.empty();
    }

    @Override
    public List<byte[]> txs(DemoPoint point, List<DemoLeiosFetch.ChunkBitmap> bitmaps) {
      return List.of();
    }
  }

  @Test
  @Timeout(20)
  void aNotifyResponderParkedInSourceNextSurvivesBareMuxCloseAndDiesOnHandleClose()
      throws Exception {
    wire();
    ParkedOffMuxLayer layer = new ParkedOffMuxLayer();
    AutoCloseable handle = N2nResponders.startLeios(serverMux, layer, () -> true);
    // The responder only calls source.next() once it has read a RequestNext off the wire.
    clientMux
        .channel(DemoLeiosNotify.MINI_PROTOCOL_ID)
        .send(new DemoLeiosNotify.RequestNext().encode());

    assertTrue(
        layer.entered.await(5, TimeUnit.SECONDS), "the notify responder must reach its park");

    // Bare mux.close() must NOT release a responder parked off the mux.
    serverMux.close();
    assertTrue(
        !layer.exited.await(500, TimeUnit.MILLISECONDS),
        "a Source parked off the mux must survive a bare mux.close()");

    // The returned handle's close() interrupts + joins it — this is the fix.
    handle.close();

    assertTrue(
        layer.exited.await(2, TimeUnit.SECONDS),
        "closing the returned handle must release the parked responder");
  }
}
