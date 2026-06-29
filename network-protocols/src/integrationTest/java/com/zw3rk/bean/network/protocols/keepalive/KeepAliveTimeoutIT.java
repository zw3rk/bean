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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Gap #103 — KeepAlive (mini-protocol 8) peer-hang / response-timeout integration test.
 *
 * <p>KeepAlive keeps a bearer warm and is the node's liveness probe: the initiator sends {@code
 * MsgKeepAlive(cookie)} and the peer must reply {@code MsgKeepAliveResponse(cookie)}. When the peer
 * has agency (it owes us a response) ouroboros-network bounds the wait — {@code
 * timeLimitsKeepAlive}'s {@code ServerAgency TokServer = Just 60} (KeepAlive/Codec.hs) — so a
 * hung/unresponsive peer that accepts the probe but never answers is detected and the connection is
 * torn down rather than the prover thread blocking forever.
 *
 * <p>This drives the real {@link KeepAliveClient} over the real mux against three loopback peers:
 *
 * <ol>
 *   <li><b>healthy</b> — our {@link KeepAliveServer} echoes the cookie; the RTT round-trip works
 *       and the cookie is matched (positive case);
 *   <li><b>cookie-liar</b> — a peer that echoes the <em>wrong</em> cookie; the client rejects the
 *       mismatched round-trip with a {@link ProtocolException} (negative case);
 *   <li><b>hung</b> — a peer that accepts {@code MsgKeepAlive} but never replies; the client must
 *       time out and signal the peer as dead ({@link MuxException}) within the configured deadline,
 *       without hanging the test.
 * </ol>
 *
 * <p>Entirely in-process over an {@code PipedInputStream}/{@code PipedOutputStream} loopback bearer
 * (no live network), so it is deterministic and bounded by {@link Timeout} + {@link
 * org.junit.jupiter.api.Assertions#assertTimeoutPreemptively}.
 */
final class KeepAliveTimeoutIT {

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

  /** Wire a fresh in-process duplex mux pair over a piped-stream loopback bearer. */
  private void connectLoopback() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
  }

  // ---- 1. healthy peer: RTT + cookie round-trip works -----------------------------------------

  @Test
  @Timeout(15)
  void healthyPeerRoundTripIsMatchedWithinDeadline() throws IOException {
    connectLoopback();
    Thread.ofVirtual()
        .start(new KeepAliveServer(serverMux.responderChannel(MiniProtocolId.KEEP_ALIVE))::run);

    // A short, finite response deadline is configured: a responsive peer must answer well inside
    // it.
    KeepAliveClient client =
        new KeepAliveClient(clientMux.channel(MiniProtocolId.KEEP_ALIVE), Duration.ofSeconds(5));

    assertEquals(0x1234, client.probe(0x1234), "healthy peer echoes the cookie");
    Duration rtt = client.probeRtt(0xabcd);
    assertTrue(!rtt.isNegative(), "a real in-process round-trip never measures a negative RTT");
  }

  // ---- 2. cookie-liar peer: a mismatched echo is rejected (negative) ---------------------------

  @Test
  @Timeout(15)
  void mismatchedCookieIsRejected() throws IOException {
    connectLoopback();
    // A responder that answers promptly but with the WRONG cookie.
    Thread.ofVirtual()
        .start(
            () -> {
              MuxChannel ch = serverMux.responderChannel(MiniProtocolId.KEEP_ALIVE);
              KeepAlive.Request req = ch.receive(KeepAlive::decodeRequest);
              if (req instanceof KeepAlive.Request.Probe p) {
                ch.send(KeepAlive.response((p.cookie() + 1) & 0xFFFF));
              }
            });

    KeepAliveClient client =
        new KeepAliveClient(clientMux.channel(MiniProtocolId.KEEP_ALIVE), Duration.ofSeconds(5));

    // A wrong echo arrives within the deadline — so this is a protocol violation, not a timeout.
    assertThrows(
        ProtocolException.class,
        () -> client.probe(0xbeef),
        "a peer that answers with the wrong cookie is a protocol violation");
  }

  // ---- 3. hung peer: accepts the probe, never replies → client times out the peer --------------

  @Test
  @Timeout(15)
  void hungPeerThatNeverRepliesIsTimedOutAndSignalledDead() throws IOException {
    connectLoopback();
    AtomicBoolean probeReceived = new AtomicBoolean(false);
    // A deliberately-hung responder: it accepts MsgKeepAlive but NEVER sends MsgKeepAliveResponse.
    Thread.ofVirtual()
        .start(
            () -> {
              MuxChannel ch = serverMux.responderChannel(MiniProtocolId.KEEP_ALIVE);
              ch.receive(KeepAlive::decodeRequest); // consume the probe...
              probeReceived.set(true);
              // ...and then go silent forever (the channel stays open; no response is written).
              try {
                Thread.sleep(Long.MAX_VALUE);
              } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
              }
            });

    // A short response deadline so the test is fast; production defaults to the spec's 60 s
    // (ServerAgency TokServer = Just 60). The probe must NOT block forever — it must throw a
    // transport failure (the peer is dead) shortly after the deadline elapses.
    KeepAliveClient client =
        new KeepAliveClient(clientMux.channel(MiniProtocolId.KEEP_ALIVE), Duration.ofMillis(500));

    // Bound the whole assertion well above the 500 ms deadline but far below the channel's blocking
    // wait — if the deadline were not enforced this would hit the preemptive bound and fail.
    assertTimeoutPreemptively(
        Duration.ofSeconds(5),
        () -> {
          MuxException dead =
              assertThrows(
                  MuxException.class,
                  () -> client.probe(0x4242),
                  "a peer that never answers must be timed out and signalled dead");
          assertTrue(
              dead.getMessage().toLowerCase().contains("timeout")
                  || dead.getMessage().toLowerCase().contains("timed out"),
              "the failure names a response timeout, not a generic close: " + dead.getMessage());
        });
    assertTrue(probeReceived.get(), "the hung peer did receive our probe (it just never replied)");
  }
}
