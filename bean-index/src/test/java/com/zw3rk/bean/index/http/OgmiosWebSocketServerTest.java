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

      // The cursor advanced past the only block → the next response carries the tip, no block.
      ws.sendText("{\"jsonrpc\":\"2.0\",\"method\":\"nextBlock\",\"id\":2}", true);
      String caughtUp = messages.poll(5, TimeUnit.SECONDS);
      assertNotNull(caughtUp);
      assertTrue(caughtUp.contains("\"id\":2") && !caughtUp.contains("\"block\""), caughtUp);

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
