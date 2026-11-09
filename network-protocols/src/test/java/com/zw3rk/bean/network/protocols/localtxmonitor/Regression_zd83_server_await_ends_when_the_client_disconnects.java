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
package com.zw3rk.bean.network.protocols.localtxmonitor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * ZD83: the LocalTxMonitor server hands {@code channel::isClosed} to the handler's await, so a
 * client that disconnects during a {@code MsgAwaitAcquire} ends the server thread instead of
 * leaving it polling an unchanged mempool for ever.
 */
final class Regression_zd83_server_await_ends_when_the_client_disconnects {

  private static final int LOCAL_TX_MONITOR = 9;

  @Test
  @Timeout(30)
  void aClientThatDisconnectsDuringAnAwaitEndsTheServerThread() throws Exception {
    LocalTxMonitorHandler.Snapshot fixed =
        new LocalTxMonitorHandler.Snapshot(
            100, List.of(new byte[] {1}), List.of(new byte[] {3}), 1 << 20, 64);
    LocalTxMonitorHandler handler = () -> fixed; // the mempool never changes

    SocketChannel clientChannel;
    SocketChannel serverChannel;
    try (ServerSocketChannel listener = ServerSocketChannel.open()) {
      listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
      clientChannel = SocketChannel.open(listener.getLocalAddress());
      serverChannel = listener.accept();
    }
    Mux clientMux =
        new Mux(
            new StreamBearer(
                Channels.newInputStream(clientChannel), Channels.newOutputStream(clientChannel)));
    Mux serverMux =
        new Mux(
            new StreamBearer(
                Channels.newInputStream(serverChannel), Channels.newOutputStream(serverChannel)));
    clientMux.start();
    serverMux.start();
    try {
      Thread server =
          Thread.ofVirtual()
              .start(
                  new LocalTxMonitorServer(serverMux.responderChannel(LOCAL_TX_MONITOR), handler)
                      ::run);
      MuxChannel ch = clientMux.channel(LOCAL_TX_MONITOR);
      ch.send(LocalTxMonitor.acquire());
      assertEquals(
          100, ((LocalTxMonitorMessage.Acquired) ch.receive(LocalTxMonitor::decode)).slotNo());
      ch.send(LocalTxMonitor.acquire()); // MsgAwaitAcquire: the server now waits for a change
      Thread.sleep(300);
      assertTrue(server.isAlive(), "the server is awaiting an unchanged mempool");

      clientMux.close();
      clientChannel.close(); // the client goes away mid-await
      server.join(10_000);
      assertFalse(server.isAlive(), "the await ended once the client was gone");
    } finally {
      clientMux.close();
      serverMux.close();
      clientChannel.close();
      serverChannel.close();
    }
  }
}
