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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * HC14: the periodic prober reused one fixed cookie for every probe on a connection, so echoes a
 * peer queued up front (or a stale echo) satisfied later probes: a wedged peer looked alive until
 * the queue drained, and the RTT measured queue drain. Upstream draws a fresh random cookie per
 * probe and fails on a mismatch (ouroboros-network 1.2.0.0 {@code KeepAlive.hs:55-58,100-102},
 * {@code KeepAlive/Client.hs} {@code KeepAliveCookieMissmatch}).
 */
final class Regression_hc14_keepalive_cookie_rotates_per_probe {

  private static final int COOKIE = 0x1234;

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

  /**
   * (−) A peer pre-sends five echoes of the connection's initial cookie and then goes silent. The
   * prober must fail at once on the first periodic probe (its cookie differs), not stay "alive"
   * until the queued echoes run out and the 30 s response deadline expires.
   */
  @Test
  @Timeout(20)
  void preSentEchoesDoNotSatisfyLaterProbes() throws Exception {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    MuxChannel wedged = serverMux.responderChannel(MiniProtocolId.KEEP_ALIVE);
    for (int i = 0; i < 5; i++) {
      wedged.send(KeepAlive.response(COOKIE)); // canned echoes; the peer never answers again
    }

    KeepAliveClient client =
        new KeepAliveClient(clientMux.channel(MiniProtocolId.KEEP_ALIVE), Duration.ofSeconds(30));
    CountDownLatch closed = new CountDownLatch(1);
    AtomicBoolean running = new AtomicBoolean(true);
    Thread prober =
        Thread.ofVirtual()
            .start(
                () -> KeepAliveRunner.runPeriodic(client, COOKIE, 1, running::get, closed::countDown));
    try {
      assertTrue(
          closed.await(5, TimeUnit.SECONDS),
          "a stale echo must fail the probe it does not belong to, closing the link at once");
    } finally {
      running.set(false);
      clientMux.close();
      prober.join(5_000);
    }
  }

  /** (+) An honest responder still answers every rotating probe; the prober keeps running. */
  @Test
  @Timeout(20)
  void anHonestResponderSatisfiesRotatingProbes() throws Exception {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    Thread.ofVirtual()
        .start(new KeepAliveServer(serverMux.responderChannel(MiniProtocolId.KEEP_ALIVE))::run);

    KeepAliveClient client = new KeepAliveClient(clientMux.channel(MiniProtocolId.KEEP_ALIVE));
    CountDownLatch closed = new CountDownLatch(1);
    int[] probes = {0};
    KeepAliveRunner.runPeriodic(
        client, COOKIE, 1, () -> ++probes[0] <= 20, closed::countDown); // 20 rounds, then stop
    assertEquals(1, closed.getCount(), "no probe failed against an honest responder");
  }

  /** {@link KeepAlive#nextCookie} is a word16 and never repeats the previous cookie. */
  @Test
  void nextCookieIsAWord16DifferentFromThePrevious() {
    int cookie = COOKIE;
    for (int i = 0; i < 100_000; i++) {
      int next = KeepAlive.nextCookie(cookie);
      assertTrue(next >= 0 && next <= 0xFFFF, "word16: " + next);
      assertNotEquals(cookie, next);
      cookie = next;
    }
    assertNotEquals(0, KeepAlive.nextCookie(0));
    assertNotEquals(0xFFFF, KeepAlive.nextCookie(0xFFFF));
  }
}
