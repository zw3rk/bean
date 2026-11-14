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
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * HC13: the NET26-1 KeepAlive bound counted every probe a connection ever answered, so a conforming
 * peer on a long-lived link (1 s backhaul cadence: ~28 h; cardano-node's 10 s cadence: ~11.6 days)
 * reached it, was cut off, and was recorded as a protocol violator. Upstream answers every probe
 * ({@code keepAliveServer}, ouroboros-network 1.2.0.0 {@code KeepAlive.hs:106-112}). The bound is
 * now a rate: at most {@code maxRounds} probes per window.
 */
final class Regression_hc13_keepalive_round_cap_is_a_rate {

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

  private void connect() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
  }

  /**
   * (−) A peer probing at its interval — each probe a full window after the last — is answered
   * indefinitely: far more probes than the bound, no violation, and a clean {@code Done}.
   */
  @Test
  @Timeout(15)
  void probesAtAnHonestCadenceAreAnsweredPastTheBound() throws Exception {
    connect();
    AtomicLong clock = new AtomicLong();
    long window = 1_000L;
    KeepAliveServer server =
        new KeepAliveServer(
            serverMux.responderChannel(MiniProtocolId.KEEP_ALIVE),
            "peer",
            ProtocolViolationLog.shared(),
            0,
            3,
            window,
            () -> clock.addAndGet(window)); // every reading is one window after the previous
    try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
      Future<?> served = exec.submit(server::serve);
      KeepAliveClient client = new KeepAliveClient(clientMux.channel(MiniProtocolId.KEEP_ALIVE));
      for (int cookie = 1; cookie <= 10; cookie++) {
        assertEquals(cookie, client.probe(cookie), "probe " + cookie + " is answered");
      }
      clientMux.channel(MiniProtocolId.KEEP_ALIVE).send(KeepAlive.done());
      assertDoesNotThrow(
          () -> served.get(10, TimeUnit.SECONDS), "an honest long session ends cleanly on Done");
    }
  }

  /** (+) A flood — the bound reached inside one window — still ends the protocol loudly. */
  @Test
  @Timeout(15)
  void aFloodWithinOneWindowStillEndsTheProtocol() throws Exception {
    connect();
    KeepAliveServer server =
        new KeepAliveServer(
            serverMux.responderChannel(MiniProtocolId.KEEP_ALIVE),
            "peer",
            ProtocolViolationLog.shared(),
            0,
            3,
            1_000L,
            () -> 0L); // the clock never moves: every probe lands in the first window
    try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
      Future<?> served = exec.submit(server::serve);
      KeepAliveClient client = new KeepAliveClient(clientMux.channel(MiniProtocolId.KEEP_ALIVE));
      assertEquals(1, client.probe(1));
      assertEquals(2, client.probe(2));
      assertEquals(3, client.probe(3), "the bound-th probe is still answered");
      ExecutionException ended =
          assertThrows(ExecutionException.class, () -> served.get(10, TimeUnit.SECONDS));
      assertInstanceOf(ProtocolException.class, ended.getCause());
    }
  }
}
