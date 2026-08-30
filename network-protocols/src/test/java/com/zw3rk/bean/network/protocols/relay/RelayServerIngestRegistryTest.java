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
package com.zw3rk.bean.network.protocols.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A2.2 of the de-static plan: {@link RelayServer#ingestActivity(TxIngestActivity)} must route a
 * served {@code TxSubmission2Server}'s session through the caller's registry instead of the
 * process-wide {@link TxIngestActivity#shared()} singleton — mirroring {@link
 * RelayServer#violationLog}, which already does this for protocol violations.
 */
final class RelayServerIngestRegistryTest {

  private static final long MAGIC = 42L;

  /** A dormant chain reader — this test never completes a ChainSync exchange. */
  private enum StubReader implements ChainReader {
    INSTANCE;

    @Override
    public Tip tip() {
      return new Tip(Point.ORIGIN, 0);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      return Optional.empty();
    }

    @Override
    public Optional<ChainReader.ServedHeader> nextHeader(Point cursor) {
      return Optional.empty();
    }

    @Override
    public Optional<byte[]> block(Point point) {
      return Optional.empty();
    }
  }

  /**
   * A tx sink that is never actually reached — this test only exercises MsgInit ⇒ MsgRequestTxIds.
   */
  private enum NoopConsumer implements TxConsumer {
    INSTANCE;

    @Override
    public boolean hasTx(byte[] txId) {
      return false;
    }

    @Override
    public void receive(byte[] tx) {}
  }

  @Test
  @Timeout(15)
  void ingestActivitySetterRoutesTheServedSessionAwayFromShared() throws IOException {
    TxIngestActivity privateRegistry = new TxIngestActivity(System::nanoTime);
    try (RelayServer relay =
        new RelayServer(0, MAGIC, StubReader.INSTANCE, NoopConsumer.INSTANCE)) {
      relay.ingestActivity(privateRegistry);
      relay.start();
      long sharedLiveBefore = TxIngestActivity.shared().totals().liveSessions();

      try (Socket socket = new Socket()) {
        socket.connect(new InetSocketAddress("localhost", relay.port()), 5000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        assertInstanceOf(
            HandshakeResult.Accepted.class,
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC));

        mux.channel(MiniProtocolId.TX_SUBMISSION2)
            .send(TxSubmission2.encode(new TxSubmission2Message.Init()));
        // The served TxSubmission2Server's very first move after MsgInit is a blocking
        // MsgRequestTxIds (TxSubmission2Server.pullSerial). Reading it back is the synchronization
        // point that proves the responder thread has already run activity.open() — which happens
        // at the top of TxSubmission2Server.run, strictly before MsgInit is even awaited.
        assertInstanceOf(
            TxSubmission2Message.RequestTxIds.class,
            mux.channel(MiniProtocolId.TX_SUBMISSION2).receive(TxSubmission2::decode));

        assertEquals(
            1,
            privateRegistry.totals().liveSessions(),
            "the session must register with the wired PRIVATE registry");
        assertEquals(
            sharedLiveBefore,
            TxIngestActivity.shared().totals().liveSessions(),
            "wiring a private registry must not leak the session into shared()");
      }
    }
  }
}
