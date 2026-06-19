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
package com.zw3rk.bean.sentry.protocol;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Client;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Server;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The full S2 connection over a real localhost socket proves two properties at once: (1) the sentry
 * <b>captures</b> the peer's transactions (our consumer pulls the peer's provider), and (2)
 * <b>non-contamination</b> — the sentry runs no tx provider, so the peer's own consumer (which
 * would receive any tx we offered) gets nothing. The sentry never re-emits what it observes.
 */
final class SentryFollowerCaptureTest {

  @Test
  @Timeout(30)
  void capturesPeerTxsAndOffersNothingBack() throws InterruptedException {
    long magic = Network.PREVIEW.magic();
    byte[] tx = "conway-tx".getBytes();
    byte[] txId = new byte[32];
    txId[31] = 9;
    List<TxProvider.Entry> offered = List.of(new TxProvider.Entry(txId, tx.length, tx));
    TxProvider provider = (fromIndex, max) -> fromIndex == 0 ? offered : List.of();
    List<byte[]> peerReceived = new CopyOnWriteArrayList<>();

    // Fake peer: handshake, keepalive, a tx provider (offers us a tx) and a tx consumer (would
    // receive anything WE offer — which must stay empty: non-contamination).
    try (LoopbackServer peer =
        LoopbackServer.start(
            serverMux -> {
              Thread.ofVirtual()
                  .start(
                      () -> {
                        try {
                          HandshakeServer.respond(
                              serverMux.responderChannel(MiniProtocolId.HANDSHAKE), magic);
                        } catch (RuntimeException ignored) {
                          // torn down at end of test
                        }
                      });
              Thread.ofVirtual()
                  .start(
                      new KeepAliveServer(serverMux.responderChannel(MiniProtocolId.KEEP_ALIVE))
                          ::run);
              Thread.ofVirtual()
                  .start(
                      new TxSubmission2Client(
                              serverMux.channel(MiniProtocolId.TX_SUBMISSION2), provider)
                          ::run);
              Thread.ofVirtual()
                  .start(
                      new TxSubmission2Server(
                              serverMux.responderChannel(MiniProtocolId.TX_SUBMISSION2),
                              new TxConsumer() {
                                @Override
                                public boolean hasTx(byte[] id) {
                                  return false;
                                }

                                @Override
                                public void receive(byte[] t) {
                                  peerReceived.add(t);
                                }
                              })
                          ::run);
            })) {

      CollectingSentryEventSink sink = new CollectingSentryEventSink();
      AtomicBoolean running = new AtomicBoolean(true);
      SentryFollower follower =
          new SentryFollower(
              Network.PREVIEW,
              sink,
              new byte[] {1, 2, 3},
              "k",
              SentryConnector.tcp(5_000),
              CaptureState.create(1000, 1000),
              CaptureConfig.lightBody());
      Thread.ofVirtual().start(() -> follower.follow(peer.address(), running::get));

      try {
        boolean captured = false;
        for (int i = 0; i < 300 && !captured; i++) {
          captured = sink.payloads.stream().anyMatch(p -> p.eventKind().equals("tx_body_seen"));
          Thread.sleep(50);
        }
        assertTrue(captured, "the sentry must capture the peer's transaction");
        Thread.sleep(500); // give any (erroneous) outbound offer time to arrive — it must not
        assertTrue(
            peerReceived.isEmpty(), "non-contamination: the sentry offers nothing back to peers");
      } finally {
        running.set(false);
      }
    }
  }
}
