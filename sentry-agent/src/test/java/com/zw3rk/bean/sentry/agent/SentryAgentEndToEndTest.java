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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Client;
import com.zw3rk.bean.sentry.protocol.Network;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The whole agent, end-to-end over a real localhost socket: a fake peer offers a transaction; the
 * agent connects, captures it, spools it, and the periodic uploader writes it to {@code
 * events.jsonl}. Proves config → follow → capture → spool → upload as one wired pipeline.
 */
final class SentryAgentEndToEndTest {

  @Test
  @Timeout(40)
  void agentCapturesTxAndWritesJsonl(@TempDir Path dir) throws Exception {
    long magic = Network.PREVIEW.magic();
    byte[] tx = "conway-tx".getBytes();
    byte[] txId = new byte[32];
    txId[31] = 5;
    List<TxProvider.Entry> offered = List.of(new TxProvider.Entry(txId, tx.length, tx));
    TxProvider provider = (from, max) -> from == 0 ? offered : List.of();

    ServerSocket server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
    AtomicBoolean serving = new AtomicBoolean(true);
    List<Mux> muxes = new CopyOnWriteArrayList<>();
    Thread.ofVirtual()
        .start(
            () -> {
              while (serving.get()) {
                try {
                  Socket s = server.accept();
                  Mux mux = new Mux(new StreamBearer(s.getInputStream(), s.getOutputStream()));
                  muxes.add(mux);
                  mux.start();
                  Thread.ofVirtual()
                      .start(
                          () -> {
                            try {
                              HandshakeServer.respond(
                                  mux.responderChannel(MiniProtocolId.HANDSHAKE), magic);
                            } catch (RuntimeException ignored) {
                              // torn down at end of test
                            }
                          });
                  Thread.ofVirtual()
                      .start(
                          new KeepAliveServer(mux.responderChannel(MiniProtocolId.KEEP_ALIVE))
                              ::run);
                  Thread.ofVirtual()
                      .start(
                          new TxSubmission2Client(
                                  mux.channel(MiniProtocolId.TX_SUBMISSION2), provider)
                              ::run);
                } catch (IOException closed) {
                  return;
                }
              }
            });

    Properties p = new Properties();
    p.setProperty("sensor.id", "e2e");
    p.setProperty("network", "preview");
    p.setProperty("peers", "127.0.0.1:" + server.getLocalPort());
    p.setProperty("spool.dir", dir.resolve("spool").toString());
    p.setProperty("out.dir", dir.resolve("out").toString());
    p.setProperty("upload.interval.millis", "200");
    SentryConfig config = SentryConfig.fromProperties(p);

    SentryAgent agent = new SentryAgent(config, new LocalDirUploader(config.outDir()));
    agent.start();
    try {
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
    } finally {
      agent.stop();
      serving.set(false);
      muxes.forEach(Mux::close);
      server.close();
    }
  }
}
