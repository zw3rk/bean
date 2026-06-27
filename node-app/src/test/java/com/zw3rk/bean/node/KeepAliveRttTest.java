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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.keepalive.RttTracker;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The prover glue: a probe records its RTT into the shared tracker, and the log line is formatted. */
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
  void probeAndRecordFeedsTheTracker() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    Thread.ofVirtual()
        .start(new KeepAliveServer(serverMux.responderChannel(MiniProtocolId.KEEP_ALIVE))::run);

    RttTracker tracker = new RttTracker(0.5);
    KeepAliveClient client = new KeepAliveClient(clientMux.channel(MiniProtocolId.KEEP_ALIVE));
    String peer = "1.2.3.4:3001";
    Duration rtt = KeepAliveRtt.probeAndRecord(client, tracker, peer, 0x1234);

    assertTrue(!rtt.isNegative(), "a real round-trip measures a non-negative RTT");
    assertEquals(
        tracker.last(peer).orElseThrow(),
        rtt,
        "the recorded latest sample is exactly the measured RTT");
    assertTrue(tracker.smoothed(peer).isPresent(), "the EWMA is seeded by the first probe");
  }

  @Test
  void logLineCarriesDirectionPeerAndBothRtts() {
    RttTracker tracker = new RttTracker(0.5);
    tracker.record("9.9.9.9:3001", Duration.ofMillis(12)); // seed
    tracker.record("9.9.9.9:3001", Duration.ofMillis(20)); // last=20, ewma=16

    String out = KeepAliveRtt.logLine(KeepAliveRtt.Direction.OUTBOUND, "9.9.9.9:3001", tracker);
    assertTrue(out.contains("out"), "outbound direction tagged: " + out);
    assertTrue(out.contains("9.9.9.9:3001"), "peer id present: " + out);
    assertTrue(out.contains("rtt=20.0ms"), "latest sample shown: " + out);
    assertTrue(out.contains("ewma 16.0ms"), "smoothed shown: " + out);

    String in = KeepAliveRtt.logLine(KeepAliveRtt.Direction.INBOUND, "9.9.9.9:3001", tracker);
    assertTrue(in.contains("in "), "inbound direction tagged: " + in);
  }

  @Test
  void logLineHandlesAnUnprobedPeerGracefully() {
    RttTracker tracker = new RttTracker(0.5);
    String line = KeepAliveRtt.logLine(KeepAliveRtt.Direction.OUTBOUND, "nobody:3001", tracker);
    assertTrue(line.contains("rtt=?"), "no sample yet renders as ?: " + line);
  }
}
