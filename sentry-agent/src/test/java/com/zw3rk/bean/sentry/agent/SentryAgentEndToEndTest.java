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
package com.zw3rk.bean.sentry.agent;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Client;
import com.zw3rk.bean.sentry.protocol.Network;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The whole agent, end-to-end over a real localhost socket: a fake peer dials the agent's inbound
 * listener and pushes a transaction; the agent captures it, spools it, and the periodic uploader
 * writes it to {@code events.jsonl}. Proves config → inbound capture → spool → upload as one wired
 * pipeline while the retained provider-backed outbound is enabled unconditionally.
 */
final class SentryAgentEndToEndTest {

  @Test
  @Timeout(40)
  void agentCapturesTxAndWritesJsonl(@TempDir Path dir) throws Exception {
    long magic = Network.PREVIEW.magic();
    byte[] tx = "conway-tx".getBytes();
    byte[] txId = new byte[32];
    txId[31] = 5;
    List<TxProvider.Entry> offered =
        List.of(new TxProvider.Entry(txId, TxSubmission2.txWireSize(tx.length), tx));
    TxProvider provider = (from, max) -> from == 0 ? offered : List.of();

    int inboundPort;
    try (ServerSocket reservation = new ServerSocket(0)) {
      inboundPort = reservation.getLocalPort();
    }

    Properties p = new Properties();
    p.setProperty("sensor.id", "e2e");
    p.setProperty("network", "preview");
    p.setProperty("peers", "127.0.0.1:1"); // outbound may retry; tx capture is correctly inbound
    p.setProperty("inbound.port", Integer.toString(inboundPort));
    p.setProperty("outbound.peerselection", "false"); // retired spelling remains a no-op
    p.setProperty("spool.dir", dir.resolve("spool").toString());
    p.setProperty("out.dir", dir.resolve("out").toString());
    p.setProperty("upload.interval.millis", "200");
    SentryConfig config = SentryConfig.fromProperties(p);

    SentryAgent agent = new SentryAgent(config, new LocalDirUploader(config.outDir()));
    agent.start();
    try {
      try (Socket socket = new Socket()) {
        socket.connect(new InetSocketAddress("localhost", inboundPort), 5_000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        HandshakeResult handshake =
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), magic);
        assertInstanceOf(HandshakeResult.Accepted.class, handshake);
        Thread.ofVirtual()
            .start(
                new TxSubmission2Client(mux.channel(MiniProtocolId.TX_SUBMISSION2), provider)::run);

        Path events = dir.resolve("out").resolve("events.jsonl");
        boolean captured = false;
        for (int i = 0; i < 400 && !captured; i++) {
          captured =
              Files.exists(events)
                  && Files.readString(events).contains("\"event_kind\":\"tx_id_seen\"");
          Thread.sleep(50);
        }
        assertTrue(captured, "the agent should capture a tx and write it to events.jsonl");
        assertTrue(Files.readString(events).contains("tx_body_seen"), "the body is captured too");
        mux.close();
      }
    } finally {
      agent.stop();
    }
  }
}
