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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.Responders;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * ZD153: the N2C tx-monitor server logged every RuntimeException as "a bad client message", so the
 * node's own mempool-handler fault was reported as the client's. A handler fault now ends the
 * protocol with an "internal handler fault" line; a genuine client fault keeps the client wording.
 */
final class Regression_zd153_handler_fault_is_not_a_client_fault {

  private static final int PROTOCOL_ID = 9;

  @Test
  void classifierSeparatesClientFaultsFromHandlerFaults() {
    assertTrue(Responders.isPeerFault(new ProtocolException("x")));
    assertTrue(Responders.isPeerFault(new CborException("x")));
    assertFalse(Responders.isPeerFault(new NullPointerException("mempool")));
    assertFalse(Responders.isPeerFault(new IllegalStateException("mempool")));
  }

  /** Run the server against one client message; return what it logged to stderr. */
  private static String logFor(byte[] clientMessage, LocalTxMonitorHandler handler)
      throws Exception {
    PrintStream originalErr = System.err;
    ByteArrayOutputStream captured = new ByteArrayOutputStream();
    System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
    try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        Socket client = new Socket(listener.getInetAddress(), listener.getLocalPort());
        Socket server = listener.accept()) {
      Mux clientMux = new Mux(new StreamBearer(client.getInputStream(), client.getOutputStream()));
      Mux serverMux = new Mux(new StreamBearer(server.getInputStream(), server.getOutputStream()));
      clientMux.start();
      serverMux.start();
      try {
        LocalTxMonitorServer srv =
            new LocalTxMonitorServer(serverMux.responderChannel(PROTOCOL_ID), handler);
        Thread t = Thread.ofVirtual().start(srv::run);
        clientMux.channel(PROTOCOL_ID).send(clientMessage);
        t.join(5_000);
        assertFalse(t.isAlive(), "the protocol must end");
      } finally {
        clientMux.close();
        serverMux.close();
      }
    } finally {
      System.setErr(originalErr);
    }
    return captured.toString(StandardCharsets.UTF_8);
  }

  @Test
  @Timeout(30)
  void aHandlerFaultIsNotReportedAsABadClientMessage() throws Exception {
    LocalTxMonitorHandler faulty =
        () -> {
          throw new NullPointerException("mempool handler bug");
        };
    String log = logFor(LocalTxMonitor.acquire(), faulty);
    assertTrue(log.contains("internal handler fault"), log);
    assertFalse(log.contains("bad client message"), log);
  }

  @Test
  @Timeout(30)
  void aGenuineClientFaultKeepsTheClientWording() throws Exception {
    LocalTxMonitorHandler healthy =
        () -> new LocalTxMonitorHandler.Snapshot(1, List.of(), List.of(), 1, 0);
    // MsgRelease before MsgAcquire is out of agency: the client's fault.
    String log = logFor(LocalTxMonitor.release(), healthy);
    assertTrue(log.contains("bad client message"), log);
    assertFalse(log.contains("internal handler fault"), log);
  }
}
