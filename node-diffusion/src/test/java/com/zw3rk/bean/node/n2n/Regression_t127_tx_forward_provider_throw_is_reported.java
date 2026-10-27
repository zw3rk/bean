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
package com.zw3rk.bean.node.n2n;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Server;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * T127: a {@code RuntimeException} out of the tx provider must be reported through {@link
 * PeerThreadFailures} (counted, logged, connection closed) instead of vanishing in the tx-forward
 * thread while the session keeps serving ChainSync/BlockFetch.
 */
final class Regression_t127_tx_forward_provider_throw_is_reported {

  private static final String ROLE = "n2n-follow-tx-forward";
  private static final long NETWORK_MAGIC = 42L;

  @Test
  @Timeout(90)
  void providerThrowEndsTheConnectionLoudly() throws Exception {
    long before = PeerThreadFailures.shared().failures(ROLE);
    List<byte[]> received = new CopyOnWriteArrayList<>();
    TxConsumer consumer =
        new TxConsumer() {
          @Override
          public boolean hasTx(byte[] txId) {
            return false;
          }

          @Override
          public void receive(byte[] tx) {
            received.add(tx);
          }
        };
    try (ServerSocket server = new ServerSocket(0)) {
      int port = server.getLocalPort();
      Thread responder =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try (Socket socket = server.accept()) {
                      Mux mux =
                          new Mux(
                              new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
                      mux.start();
                      try {
                        HandshakeServer.respond(
                            mux.responderChannel(MiniProtocolId.HANDSHAKE), NETWORK_MAGIC, 0);
                        Thread keepalive =
                            Thread.ofVirtual()
                                .start(
                                    () ->
                                        new KeepAliveServer(
                                                mux.responderChannel(MiniProtocolId.KEEP_ALIVE))
                                            .run());
                        try {
                          new TxSubmission2Server(
                                  mux.responderChannel(MiniProtocolId.TX_SUBMISSION2), consumer)
                              .run();
                        } finally {
                          mux.close();
                          keepalive.join(5_000);
                        }
                      } finally {
                        mux.close();
                      }
                    } catch (Throwable ignored) {
                      // Test responder: the client tear-down races these reads.
                    }
                  });
      TxProvider throwing =
          (fromIndex, max) -> {
            throw new RuntimeException("boom");
          };
      N2nFollowSessionFactory factory =
          N2nFollowSessions.configured(
              new N2nFollowSessions.Settings(NETWORK_MAGIC, 10_000, 60_000, 0x1234, false),
              throwing,
              () -> true);
      N2nFollowSession session = factory.connect(new PeerEndpoint("127.0.0.1", port));
      try {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (PeerThreadFailures.shared().failures(ROLE) == before
            && System.nanoTime() < deadline) {
          Thread.sleep(50);
        }
        assertEquals(
            before + 1,
            PeerThreadFailures.shared().failures(ROLE),
            "provider throw must be counted exactly once");
      } finally {
        session.close();
      }
      responder.join(10_000);
    }
  }
}
