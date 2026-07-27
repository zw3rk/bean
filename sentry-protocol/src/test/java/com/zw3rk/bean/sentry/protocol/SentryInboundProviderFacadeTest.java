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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Client;
import com.zw3rk.bean.sentry.event.BloomFilter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

final class SentryInboundProviderFacadeTest {

  @Test
  void productionInboundOwnsOnlyTheProviderFacade() {
    assertTrue(
        Arrays.stream(SentryInbound.class.getDeclaredFields())
            .map(field -> field.getType().getName())
            .noneMatch(
                name ->
                    name.startsWith("com.zw3rk.bean.network.protocols.relay.")
                        || name.startsWith("com.zw3rk.bean.network.protocols.leios.demo.")),
        "SentryInbound must not retain RelayServer or pre-freeze Leios implementation objects");
    assertTrue(
        Arrays.stream(SentryInbound.class.getDeclaredFields())
            .map(field -> field.getType().getName())
            .anyMatch(
                name ->
                    name.equals("com.zw3rk.bean.network.protocols.api.N2nResponderSession")));
  }

  @Test
  @Timeout(30)
  void idsOnlyStillObservesIdsWithoutRequestingBodiesThroughProviderFacade() throws Exception {
    byte[] first = txId(1);
    byte[] second = txId(2);

    CollectingSentryEventSink sink =
        runInbound(
            CaptureConfig.lightId(),
            List.of(entry(first, txCbor()), entry(second, txCbor())),
            null);

    assertEquals(2, count(sink, "tx_id_seen"));
    assertEquals(0, count(sink, "tx_body_seen"));
  }

  @Test
  @Timeout(30)
  void newLocalStillFetchesOnlyTheFirstDuplicateBodyThroughProviderFacade() throws Exception {
    byte[] duplicate = txId(3);
    byte[] body = txCbor();

    CollectingSentryEventSink sink =
        runInbound(
            CaptureConfig.lightBody(),
            List.of(entry(duplicate, body), entry(duplicate, body)),
            null);

    assertEquals(2, count(sink, "tx_id_seen"));
    assertEquals(1, count(sink, "tx_body_seen"));
  }

  @Test
  @Timeout(30)
  void globalBloomHitStillSkipsBodyThroughProviderFacade() throws Exception {
    byte[] knownId = txId(4);
    KnownSet known = new KnownSet();
    known.update("preview", BloomFilter.builder(1 << 16, 7, 1L).add(knownId).build());
    assertTrue(
        !CapturePolicy.globalDedup().fetchBody("preview", knownId, new SeenCache(32), known),
        "chosen id must not be in the bounded bloom-hit bypass bucket");

    CollectingSentryEventSink sink =
        runInbound(CaptureConfig.globalDedup(), List.of(entry(knownId, txCbor())), known);

    assertEquals(1, count(sink, "tx_id_seen"));
    assertEquals(0, count(sink, "tx_body_seen"));
  }

  private static CollectingSentryEventSink runInbound(
      CaptureConfig config, List<TxProvider.Entry> mempool, KnownSet knownSet) throws Exception {
    CollectingSentryEventSink sink = new CollectingSentryEventSink();
    TxProvider provider =
        (fromIndex, max) ->
            fromIndex >= mempool.size()
                ? List.of()
                : List.copyOf(
                    mempool.subList(fromIndex, Math.min(fromIndex + max, mempool.size())));
    try (SentryInbound inbound =
        new SentryInbound(
            Network.PREVIEW,
            0,
            sink,
            new byte[] {7},
            "k",
            config,
            CaptureState.create(1_000, 1_000),
            knownSet,
            null)) {
      inbound.start();
      try (Socket socket = new Socket()) {
        socket.connect(new InetSocketAddress("localhost", inbound.port()), 5_000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        try {
          mux.start();
          assertInstanceOf(
              HandshakeResult.Accepted.class,
              HandshakeClient.negotiate(
                  mux.channel(MiniProtocolId.HANDSHAKE), Network.PREVIEW.magic()));
          Thread.ofVirtual()
              .start(
                  new TxSubmission2Client(mux.channel(MiniProtocolId.TX_SUBMISSION2), provider)
                      ::run);
          for (int attempt = 0;
              attempt < 400 && count(sink, "tx_id_seen") < mempool.size();
              attempt++) {
            Thread.sleep(25);
          }
        } finally {
          mux.close();
        }
      }
    }
    return sink;
  }

  private static TxProvider.Entry entry(byte[] txId, byte[] body) {
    return new TxProvider.Entry(txId, TxSubmission2.txWireSize(body.length), body);
  }

  private static byte[] txId(int value) {
    byte[] id = new byte[32];
    id[31] = (byte) value;
    return id;
  }

  private static byte[] txCbor() {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static long count(CollectingSentryEventSink sink, String kind) {
    return sink.payloads.stream().filter(payload -> payload.eventKind().equals(kind)).count();
  }
}
