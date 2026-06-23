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
package com.zw3rk.bean.index.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.InMemoryBlockStore;
import com.zw3rk.bean.index.InMemoryIndex;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.HexFormat;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Ogmios WebSocket bridge — RFC 6455 handshake + the chain-sync firehose ({@code nextBlock}) (rules
 * 4/8).
 */
final class OgmiosWebSocketServerTest {

  private static final HexFormat HEX = HexFormat.of();

  @Test
  void acceptKeyMatchesRfc6455Example() {
    // The worked example from RFC 6455 §1.3.
    assertEquals(
        "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", WebSocketFraming.acceptKey("dGhlIHNhbXBsZSBub25jZQ=="));
  }

  @Test
  void firehoseStreamsStoredBlocksOverWebSocket() throws Exception {
    InMemoryIndex index = new InMemoryIndex();
    InMemoryBlockStore store = new InMemoryBlockStore(16);
    byte[] block0 = HEX.parseHex("8207820080"); // arbitrary stand-in for an era-tagged block
    store.put(0, new byte[32], block0);

    try (OgmiosWebSocketServer server = new OgmiosWebSocketServer(index, null, null, store)) {
      int port = server.start(0);
      BlockingQueue<String> messages = new LinkedBlockingQueue<>();
      WebSocket ws =
          HttpClient.newHttpClient()
              .newWebSocketBuilder()
              .buildAsync(URI.create("ws://127.0.0.1:" + port + "/"), new Collector(messages))
              .get(5, TimeUnit.SECONDS);

      ws.sendText("{\"jsonrpc\":\"2.0\",\"method\":\"nextBlock\",\"id\":1}", true);
      String msg = messages.poll(5, TimeUnit.SECONDS);
      assertNotNull(msg, "received a firehose response");
      assertTrue(msg.contains("\"direction\":\"forward\""), msg);
      assertTrue(msg.contains(HEX.formatHex(block0)), "streams the block cbor: " + msg);
      assertTrue(msg.contains("\"id\":1"), "echoes the request id");

      // The cursor advanced past block0. At the tip nextBlock now AWAITS the next ingested block
      // (Ogmios blocks there) instead of a block-less forward — so streaming continues to block1.
      byte[] hash1 = new byte[32];
      hash1[0] = 0x01;
      byte[] block1 = HEX.parseHex("8207820081");
      store.put(1, hash1, block1);
      ws.sendText("{\"jsonrpc\":\"2.0\",\"method\":\"nextBlock\",\"id\":2}", true);
      String forward2 = messages.poll(5, TimeUnit.SECONDS);
      assertNotNull(forward2);
      assertTrue(
          forward2.contains("\"id\":2") && forward2.contains(HEX.formatHex(block1)),
          "streams the next block forward (never a block-less forward): " + forward2);

      ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye");
    }
  }

  @Test
  void firehoseHonorsPointsRollsBackwardAndRejectsUnknown() throws Exception {
    InMemoryIndex index = new InMemoryIndex();
    InMemoryBlockStore store = new InMemoryBlockStore(16);
    byte[] hash5 = new byte[32];
    hash5[0] = 0x05;
    store.put(5, hash5, HEX.parseHex("8207820080")); // a retained block at height 5
    String id5 = HEX.formatHex(hash5);

    try (OgmiosWebSocketServer server = new OgmiosWebSocketServer(index, null, null, store)) {
      int port = server.start(0);
      BlockingQueue<String> messages = new LinkedBlockingQueue<>();
      WebSocket ws =
          HttpClient.newHttpClient()
              .newWebSocketBuilder()
              .buildAsync(URI.create("ws://127.0.0.1:" + port + "/"), new Collector(messages))
              .get(5, TimeUnit.SECONDS);

      // W2: an unknown point → IntersectionNotFound (code 1000), NOT the tip.
      ws.sendText(
          "{\"jsonrpc\":\"2.0\",\"method\":\"findIntersection\",\"params\":{\"points\":[{\"slot\":1,\"id\":\"00000000000000000000000000000000000000000000000000000000deadbeef\"}]},\"id\":1}",
          true);
      String notFound = messages.poll(5, TimeUnit.SECONDS);
      assertNotNull(notFound);
      assertTrue(notFound.contains("1000") && notFound.contains("error"), notFound);

      // W2: a point we hold → it is echoed as the intersection (not the tip).
      ws.sendText(
          "{\"jsonrpc\":\"2.0\",\"method\":\"findIntersection\",\"params\":{\"points\":[{\"slot\":999,\"id\":\""
              + id5
              + "\"}]},\"id\":2}",
          true);
      String found = messages.poll(5, TimeUnit.SECONDS);
      assertNotNull(found);
      assertTrue(found.contains("\"intersection\"") && found.contains(id5), found);

      // W3: the first nextBlock after findIntersection rolls BACKWARD to that point.
      ws.sendText("{\"jsonrpc\":\"2.0\",\"method\":\"nextBlock\",\"id\":3}", true);
      String back = messages.poll(5, TimeUnit.SECONDS);
      assertNotNull(back);
      assertTrue(
          back.contains("\"direction\":\"backward\"") && back.contains(id5),
          "rolls backward to the intersection point: " + back);

      ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye");
    }
  }

  @Test
  void firehoseRollForwardRendersConformingOgmiosBlock() throws Exception {
    // A real Conway block streams as a schema-conformant Ogmios Block<Praos> (T1.10), not raw cbor.
    InMemoryIndex index = new InMemoryIndex();
    InMemoryBlockStore store = new InMemoryBlockStore(16);
    byte[] conway;
    try (var in = getClass().getResourceAsStream("/block/preview-conway-block.cbor")) {
      assertNotNull(in);
      conway = in.readAllBytes();
    }
    store.put(0, new byte[32], conway);

    try (OgmiosWebSocketServer server = new OgmiosWebSocketServer(index, null, null, store)) {
      int port = server.start(0);
      BlockingQueue<String> messages = new LinkedBlockingQueue<>();
      WebSocket ws =
          HttpClient.newHttpClient()
              .newWebSocketBuilder()
              .buildAsync(URI.create("ws://127.0.0.1:" + port + "/"), new Collector(messages))
              .get(5, TimeUnit.SECONDS);

      ws.sendText("{\"jsonrpc\":\"2.0\",\"method\":\"nextBlock\",\"id\":1}", true);
      String msg = messages.poll(5, TimeUnit.SECONDS);
      assertNotNull(msg, "received a RollForward");
      assertTrue(msg.contains("\"direction\":\"forward\""), msg);
      OgmiosSchema.assertConforms("NextBlockResponse", msg);
      assertTrue(msg.contains("\"era\":\"conway\"") && msg.contains("\"type\":\"praos\""), msg);

      ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye");
    }
  }

  /** Collects (possibly fragmented) text messages into a queue. */
  private static final class Collector implements WebSocket.Listener {
    private final BlockingQueue<String> out;
    private final StringBuilder partial = new StringBuilder();

    Collector(BlockingQueue<String> out) {
      this.out = out;
    }

    @Override
    public void onOpen(WebSocket ws) {
      ws.request(1);
    }

    @Override
    public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
      partial.append(data);
      if (last) {
        out.add(partial.toString());
        partial.setLength(0);
      }
      ws.request(1);
      return null;
    }
  }
}
