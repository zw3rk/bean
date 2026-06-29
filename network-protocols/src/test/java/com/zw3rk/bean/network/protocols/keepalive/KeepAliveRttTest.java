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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * RTT measurement on the KeepAlive initiator: {@link KeepAliveClient#probeRtt} times the round-trip
 * between sending a probe and validating its echoed cookie. The timing uses an injectable
 * nanosecond clock, so the "known delay" is asserted deterministically (no wall-clock sleep). A
 * real-mux round-trip then confirms a plausible, non-negative RTT end to end, and the
 * cookie-mismatch error behaviour is preserved.
 */
final class KeepAliveRttTest {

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
  void probeRttMeasuresTheKnownRoundTripDelay() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    Thread.ofVirtual()
        .start(new KeepAliveServer(serverMux.responderChannel(MiniProtocolId.KEEP_ALIVE))::run);

    // A deterministic clock that advances by exactly 7 ms between the send-stamp and the
    // response-stamp — every getAsLong() returns the next scripted value, so the measured RTT is
    // independent of the real (negligible, in-process) round-trip.
    long sevenMillisNanos = Duration.ofMillis(7).toNanos();
    AtomicLong tick = new AtomicLong();
    long[] readings = {0L, sevenMillisNanos};
    KeepAliveClient client =
        new KeepAliveClient(
            clientMux.channel(MiniProtocolId.KEEP_ALIVE),
            KeepAliveClient.DEFAULT_RESPONSE_TIMEOUT,
            () -> readings[(int) Math.min(tick.getAndIncrement(), readings.length - 1)]);

    Duration rtt = client.probeRtt(0x1234);
    assertEquals(Duration.ofMillis(7), rtt, "measured RTT is the scripted send→response delay");
  }

  @Test
  @Timeout(15)
  void probeRttOverRealMuxIsNonNegativeAndEchoesCookie() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    Thread.ofVirtual()
        .start(new KeepAliveServer(serverMux.responderChannel(MiniProtocolId.KEEP_ALIVE))::run);

    // Real System.nanoTime clock: a real (tiny) in-process round-trip must yield a non-negative
    // RTT.
    KeepAliveClient client = new KeepAliveClient(clientMux.channel(MiniProtocolId.KEEP_ALIVE));
    Duration rtt = client.probeRtt(0xabcd);
    assertTrue(!rtt.isNegative(), "a real round-trip never measures a negative RTT");
    // The liveness contract still holds: probe() returns the echoed cookie.
    assertEquals(0x1234, client.probe(0x1234), "probe still echoes the cookie");
  }

  @Test
  @Timeout(15)
  void probeRttStillRejectsACookieMismatch() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    // A misbehaving responder that always echoes the WRONG cookie.
    Thread.ofVirtual()
        .start(
            () -> {
              var ch = serverMux.responderChannel(MiniProtocolId.KEEP_ALIVE);
              KeepAlive.Request req = ch.receive(KeepAlive::decodeRequest);
              if (req instanceof KeepAlive.Request.Probe p) {
                ch.send(KeepAlive.response((p.cookie() + 1) & 0xFFFF));
              }
            });

    KeepAliveClient client = new KeepAliveClient(clientMux.channel(MiniProtocolId.KEEP_ALIVE));
    assertThrows(
        ProtocolException.class,
        () -> client.probeRtt(0x1234),
        "a mismatched echo is still a protocol violation, even while timing the round-trip");
  }
}
