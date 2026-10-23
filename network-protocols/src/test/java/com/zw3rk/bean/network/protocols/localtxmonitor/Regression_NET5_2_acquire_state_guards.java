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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * NET5-2: the {@code LocalTxMonitor} responder enforces the StIdle/StAcquired agency
 * (ouroboros-network {@code LocalTxMonitor/Type.hs}): {@code MsgDone} is valid only in StIdle,
 * {@code MsgRelease} and every query only in StAcquired. Without the guard the server accepted
 * {@code MsgRelease} while idle and {@code MsgDone} while a snapshot was acquired.
 */
final class Regression_NET5_2_acquire_state_guards {

  private static final int LOCAL_TX_MONITOR = 9; // N2C mini-protocol id

  private Mux clientMux;
  private Mux serverMux;
  private SocketChannel clientChannel;
  private SocketChannel serverChannel;

  @AfterEach
  void tearDown() throws IOException {
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
    if (clientChannel != null) {
      clientChannel.close();
    }
    if (serverChannel != null) {
      serverChannel.close();
    }
  }

  private void connect() throws IOException {
    try (ServerSocketChannel listener = ServerSocketChannel.open()) {
      listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
      clientChannel = SocketChannel.open(listener.getLocalAddress());
      serverChannel = listener.accept();
    }
    clientMux =
        new Mux(
            new StreamBearer(
                Channels.newInputStream(clientChannel), Channels.newOutputStream(clientChannel)));
    serverMux =
        new Mux(
            new StreamBearer(
                Channels.newInputStream(serverChannel), Channels.newOutputStream(serverChannel)));
    clientMux.start();
    serverMux.start();
  }

  private static LocalTxMonitorHandler fixedHandler() {
    byte[] tx = {0x01};
    byte[] id = {0x03};
    return () -> new LocalTxMonitorHandler.Snapshot(7, List.of(tx), List.of(id), 1 << 20, 64);
  }

  @Test
  void queriesAndReleaseRequireAcquire() {
    assertThrows(
        ProtocolException.class,
        () -> LocalTxMonitorServer.requireAcquired(false),
        "a StIdle query must raise ProtocolException");
    assertDoesNotThrow(
        () -> LocalTxMonitorServer.requireAcquired(true), "a StAcquired query must pass");
  }

  @Test
  void doneRequiresIdle() {
    assertThrows(
        ProtocolException.class,
        () -> LocalTxMonitorServer.requireIdle(true),
        "MsgDone while acquired must raise ProtocolException");
    assertDoesNotThrow(() -> LocalTxMonitorServer.requireIdle(false), "MsgDone while idle passes");
  }

  @Test
  @Timeout(30)
  void releaseWhileIdleEndsTheProtocol() throws Exception {
    connect();
    Thread server =
        Thread.ofVirtual()
            .start(
                new LocalTxMonitorServer(
                        serverMux.responderChannel(LOCAL_TX_MONITOR), fixedHandler())
                    ::run);
    MuxChannel ch = clientMux.channel(LOCAL_TX_MONITOR);

    // No Acquire: StIdle. MsgRelease here is out of agency and must end the protocol.
    ch.send(LocalTxMonitor.release());
    server.join(5_000);
    assertFalse(
        server.isAlive(), "MsgRelease in StIdle must end the responder with ProtocolException");
  }

  @Test
  @Timeout(30)
  void validAcquireReleaseDoneFlowStillWorks() throws Exception {
    connect();
    Thread server =
        Thread.ofVirtual()
            .start(
                new LocalTxMonitorServer(
                        serverMux.responderChannel(LOCAL_TX_MONITOR), fixedHandler())
                    ::run);
    MuxChannel ch = clientMux.channel(LOCAL_TX_MONITOR);

    ch.send(LocalTxMonitor.acquire());
    assertEquals(7, ((LocalTxMonitorMessage.Acquired) ch.receive(LocalTxMonitor::decode)).slotNo());
    ch.send(LocalTxMonitor.getSizes());
    LocalTxMonitorMessage.ReplyGetSizes sizes =
        (LocalTxMonitorMessage.ReplyGetSizes) ch.receive(LocalTxMonitor::decode);
    assertEquals(1, sizes.numberOfTxs());
    ch.send(LocalTxMonitor.release());
    ch.send(LocalTxMonitor.done());
    server.join(5_000);
    assertFalse(server.isAlive(), "a valid Acquire/Release/Done flow still terminates cleanly");
  }
}
