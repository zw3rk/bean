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
package com.zw3rk.bean.network.protocols.localtxmonitor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * WS87(c) — {@code MsgGetMeasures}/{@code MsgReplyGetMeasures} (tags 11/12), missing from
 * {@code reports/WS82.md}'s inventory: bean's handshake negotiates up to NodeToClientV23, so a
 * modern client is entitled to send {@code MsgGetMeasures} (allowed from N2C ≥ v20), and before
 * this fix {@code LocalTxMonitor.decode} threw {@code ProtocolException("unknown LocalTxMonitor
 * message tag 11")} — the connection failed instead of answering.
 *
 * <p>Primary source: ouroboros-network 1.2.0.0 {@code
 * ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/LocalTxMonitor/Codec.hs:78-111}:
 *
 * <pre>
 *   MsgGetMeasures      -&gt; encodeListLen 1 &lt;&gt; encodeWord 11
 *   MsgReplyGetMeasures measures -&gt;
 *     encodeListLen 3 &lt;&gt; encodeWord 12 &lt;&gt; encodeWord32 (txCount measures)
 *       &lt;&gt; encodeMeasureMap (measuresMap measures)
 * </pre>
 *
 * and {@code :183-202} ({@code encodeMeasureMap}/{@code encodeSizeAndCapacity}): a plain
 * (unversioned, always-definite) {@code {name(text) => [size(int), capacity(int)]}} map. Measure
 * names from ouroboros-consensus {@code 0ce94ef21
 * ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/LocalTxMonitor/
 * Server.hs:145-155}: {@code "transaction_bytes"}, {@code "ex_units_steps"}, {@code
 * "ex_units_memory"}, {@code "reference_scripts_bytes"}.
 */
final class Regression_ws87_localtxmonitor_getmeasures {

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  private static LocalTxMonitorMessage decode(String h) {
    return LocalTxMonitor.decode(new CborReader(MemorySegment.ofArray(hex(h))));
  }

  @Test
  void getMeasuresIsTheOneByteMessage() {
    assertArrayEquals(hex("81 0b"), LocalTxMonitor.getMeasures());
    assertInstanceOf(LocalTxMonitorMessage.GetMeasures.class, decode("81 0b"));
  }

  @Test
  void replyGetMeasuresEncodesSortedByMeasureName() {
    // Measure names in ASCII/Ord order: ex_units_memory < ex_units_steps <
    // reference_scripts_bytes < transaction_bytes — regardless of the list's own order.
    byte[] out =
        LocalTxMonitor.replyGetMeasures(
            3,
            List.of(
                new LocalTxMonitorMessage.Measure("transaction_bytes", 100, 1000),
                new LocalTxMonitorMessage.Measure("ex_units_memory", 5, 50),
                new LocalTxMonitorMessage.Measure("ex_units_steps", 6, 60),
                new LocalTxMonitorMessage.Measure("reference_scripts_bytes", 7, 70)));
    // [12, 3, {4 entries, sorted}]
    String expected =
        "83" // [tag, txCount, map]
            + "0c"
            + "03"
            + "a4" // map(4)
            + "6f" + hexOf("ex_units_memory") + "82" + "05" + "1832"
            + "6e" + hexOf("ex_units_steps") + "82" + "06" + "183c"
            + "77" + hexOf("reference_scripts_bytes") + "82" + "07" + "1846"
            + "71" + hexOf("transaction_bytes") + "82" + "1864" + "1903e8";
    assertArrayEquals(hex(expected), out);
  }

  private static String hexOf(String s) {
    return java.util.HexFormat.of().formatHex(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }

  @Test
  void replyGetMeasuresDecodeRoundTrips() {
    byte[] encoded =
        LocalTxMonitor.replyGetMeasures(
            7, List.of(new LocalTxMonitorMessage.Measure("transaction_bytes", 100, 1000)));
    LocalTxMonitorMessage.ReplyGetMeasures decoded =
        (LocalTxMonitorMessage.ReplyGetMeasures)
            LocalTxMonitor.decode(new CborReader(MemorySegment.ofArray(encoded)));
    assertEquals(7, decoded.txCount());
    assertEquals(1, decoded.measures().size());
    assertEquals("transaction_bytes", decoded.measures().get(0).name());
    assertEquals(100, decoded.measures().get(0).size());
    assertEquals(1000, decoded.measures().get(0).capacity());
  }

  // ---- server dispatch, over a real loopback socket (mirrors LocalTxMonitorLoopbackTest) -------

  private static final int LOCAL_TX_MONITOR = 9; // N2C mini-protocol id

  private Mux clientMux;
  private Mux serverMux;
  private SocketChannel clientChannel;
  private SocketChannel serverChannel;

  @AfterEach
  void tearDown() throws IOException {
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
    if (clientChannel != null) {
      clientChannel.close();
    }
    if (serverChannel != null) {
      serverChannel.close();
    }
  }

  private void connect() throws IOException {
    try (ServerSocketChannel listener = ServerSocketChannel.open()) {
      listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
      clientChannel = SocketChannel.open(listener.getLocalAddress());
      serverChannel = listener.accept();
    }
    clientMux =
        new Mux(
            new StreamBearer(
                Channels.newInputStream(clientChannel), Channels.newOutputStream(clientChannel)));
    serverMux =
        new Mux(
            new StreamBearer(
                Channels.newInputStream(serverChannel), Channels.newOutputStream(serverChannel)));
    clientMux.start();
    serverMux.start();
  }

  @Test
  @Timeout(30)
  void serverAnswersGetMeasuresFromTheSnapshot() throws IOException {
    LocalTxMonitorHandler handler =
        () ->
            new LocalTxMonitorHandler.Snapshot(
                42,
                List.of(),
                List.of(),
                1 << 20,
                0,
                List.of(
                    new LocalTxMonitorMessage.Measure("transaction_bytes", 0, 1 << 20),
                    new LocalTxMonitorMessage.Measure("ex_units_memory", 0, 62_000_000),
                    new LocalTxMonitorMessage.Measure("ex_units_steps", 0, 20_000_000_000L),
                    new LocalTxMonitorMessage.Measure("reference_scripts_bytes", 0, 1 << 20)));
    connect();
    Thread server =
        Thread.ofVirtual()
            .start(
                new LocalTxMonitorServer(serverMux.responderChannel(LOCAL_TX_MONITOR), handler)
                    ::run);

    MuxChannel ch = clientMux.channel(LOCAL_TX_MONITOR);
    ch.send(LocalTxMonitor.acquire());
    ch.receive(LocalTxMonitor::decode); // Acquired

    ch.send(LocalTxMonitor.getMeasures());
    LocalTxMonitorMessage.ReplyGetMeasures reply =
        (LocalTxMonitorMessage.ReplyGetMeasures) ch.receive(LocalTxMonitor::decode);
    assertEquals(0, reply.txCount());
    assertEquals(4, reply.measures().size());
    Map<String, long[]> byName = new java.util.HashMap<>();
    reply.measures().forEach(m -> byName.put(m.name(), new long[] {m.size(), m.capacity()}));
    assertArrayEquals(new long[] {0, 1 << 20}, byName.get("transaction_bytes"));
    assertArrayEquals(new long[] {0, 62_000_000}, byName.get("ex_units_memory"));
    assertArrayEquals(new long[] {0, 20_000_000_000L}, byName.get("ex_units_steps"));
    assertArrayEquals(new long[] {0, 1 << 20}, byName.get("reference_scripts_bytes"));

    ch.send(LocalTxMonitor.release());
    ch.send(LocalTxMonitor.done());
    server.interrupt();
  }
}
