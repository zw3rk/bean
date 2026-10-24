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
package com.zw3rk.bean.network.protocols.keepalive;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The KeepAlive responder echoes a peer's probe cookies over the real mux, so an inbound peer's
 * liveness timer is satisfied (it would otherwise drop the relay after ~60s). Drives our {@link
 * KeepAliveServer} with the real {@link KeepAliveClient}.
 */
final class KeepAliveServerTest {

  private Mux clientMux;
  private Mux serverMux;

  @AfterEach
  void tearDown() {
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
  }

  @Test
  @Timeout(15)
  void responderEchoesProbeCookies() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    Thread.ofVirtual()
        .start(new KeepAliveServer(serverMux.responderChannel(MiniProtocolId.KEEP_ALIVE))::run);

    KeepAliveClient client = new KeepAliveClient(clientMux.channel(MiniProtocolId.KEEP_ALIVE));
    assertEquals(0x1234, client.probe(0x1234), "cookie echoed");
    assertEquals(0xabcd, client.probe(0xabcd), "a second probe is also echoed");
  }

  /**
   * NET26-1: {@code serve} answers exactly {@code maxRounds} probes and then ends the protocol with
   * a {@link ProtocolException} instead of serving an unbounded session.
   */
  @Test
  @Timeout(15)
  void serveEndsTheProtocolWithProtocolExceptionOnceMaxRoundsIsReached() throws Exception {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    KeepAliveServer server =
        new KeepAliveServer(
            serverMux.responderChannel(MiniProtocolId.KEEP_ALIVE),
            "?",
            ProtocolViolationLog.shared(),
            0,
            3);
    try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
      Future<?> served = exec.submit(server::serve);

      KeepAliveClient client = new KeepAliveClient(clientMux.channel(MiniProtocolId.KEEP_ALIVE));
      assertEquals(1, client.probe(1));
      assertEquals(2, client.probe(2));
      assertEquals(3, client.probe(3), "the bound-th probe is still answered");

      ExecutionException ended =
          assertThrows(ExecutionException.class, () -> served.get(10, TimeUnit.SECONDS));
      assertInstanceOf(
          ProtocolException.class, ended.getCause(), "the bound ends the protocol loudly");
    }
  }

  /**
   * NET26-1 (−): a peer that says {@code Done} before the bound is served cleanly — the bound
   * counts answered probes only.
   */
  @Test
  @Timeout(15)
  void serveReturnsCleanlyOnDoneBelowTheBound() throws Exception {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    KeepAliveServer server =
        new KeepAliveServer(
            serverMux.responderChannel(MiniProtocolId.KEEP_ALIVE),
            "?",
            ProtocolViolationLog.shared(),
            0,
            3);
    try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
      Future<?> served = exec.submit(server::serve);

      KeepAliveClient client = new KeepAliveClient(clientMux.channel(MiniProtocolId.KEEP_ALIVE));
      assertEquals(1, client.probe(1));
      clientMux.channel(MiniProtocolId.KEEP_ALIVE).send(KeepAlive.done());
      assertDoesNotThrow(
          () -> served.get(10, TimeUnit.SECONDS), "Done below the bound ends the session cleanly");
    }
  }
}
