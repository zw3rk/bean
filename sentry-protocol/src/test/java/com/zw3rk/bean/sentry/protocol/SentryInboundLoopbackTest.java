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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Client;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Inbound capture end-to-end: a peer <b>dials</b> our {@link SentryInbound} and its tx-submission
 * provider pushes its mempool — through the real handshake, over a real socket — and our {@link
 * CapturingTxConsumer} captures every tx, including a malformed "adversarial" one. This is exactly
 * the path an <em>outbound-only</em> sentry cannot exercise: tx-submission is directional, so the
 * dialer pushes and the acceptor receives — and here the sentry is the acceptor.
 */
final class SentryInboundLoopbackTest {

  @Test
  @Timeout(30)
  void inboundPeerPushesItsMempoolAndWeCaptureIt() throws Exception {
    // The dialing peer's mempool: 4 well-formed tx-shaped CBOR items + one garbage ("adversarial").
    List<TxProvider.Entry> mempool = new ArrayList<>();
    int wellFormed = 4;
    for (int i = 0; i < wellFormed; i++) {
      byte[] txId = new byte[32];
      txId[31] = (byte) i;
      byte[] tx = txCbor();
      mempool.add(new TxProvider.Entry(txId, tx.length, tx));
    }
    byte[] garbageId = new byte[32];
    garbageId[0] = (byte) 0xFF;
    byte[] garbage = {0x00, 0x01, 0x02}; // not valid tx CBOR — captured raw, not dropped
    mempool.add(new TxProvider.Entry(garbageId, garbage.length, garbage));
    int total = wellFormed + 1;
    TxProvider provider =
        (fromIndex, max) ->
            fromIndex >= mempool.size()
                ? List.of()
                : List.copyOf(
                    mempool.subList(fromIndex, Math.min(fromIndex + max, mempool.size())));

    CollectingSentryEventSink sink = new CollectingSentryEventSink();
    try (SentryInbound inbound =
        new SentryInbound(
            Network.PREVIEW,
            0, // ephemeral port
            sink,
            new byte[] {7},
            "k",
            CaptureConfig.lightBody(),
            CaptureState.create(1000, 1000),
            /* knownSet= */ null,
            /* bodyCoordinator= */ null)) {
      inbound.start();

      try (Socket socket = new Socket()) {
        socket.connect(new InetSocketAddress("localhost", inbound.port()), 5000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        // We are the dialer: complete the N2N handshake, then run the tx-submission PROVIDER
        // (initiator) — pushing our mempool into the sentry's consumer (responder).
        HandshakeResult hs =
            HandshakeClient.negotiate(
                mux.channel(MiniProtocolId.HANDSHAKE), Network.PREVIEW.magic());
        assertInstanceOf(HandshakeResult.Accepted.class, hs);
        Thread.ofVirtual()
            .start(
                new TxSubmission2Client(mux.channel(MiniProtocolId.TX_SUBMISSION2), provider)::run);

        long bodies = 0;
        for (int i = 0; i < 400 && bodies < total; i++) {
          bodies = count(sink, "tx_body_seen");
          Thread.sleep(50);
        }
        mux.close();
      }
    }

    assertEquals(total, count(sink, "tx_id_seen"), "every pushed tx announced → tx_id_seen");
    assertEquals(
        total, count(sink, "tx_body_seen"), "every body captured, incl. the malformed one");
  }

  private static long count(CollectingSentryEventSink sink, String kind) {
    return sink.payloads.stream().filter(p -> p.eventKind().equals(kind)).count();
  }

  /** A minimal Conway-tx-shaped CBOR item: a 4-element array [body, wits, isValid, aux]. */
  private static byte[] txCbor() {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }
}
