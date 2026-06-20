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

import com.zw3rk.bean.index.BlockStore;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.node.TxSubmitter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;

/**
 * An Ogmios-compatible WebSocket bridge (ADR-0011) — Ogmios' native transport. The JDK has no
 * WebSocket server, so this hand-rolls the RFC&nbsp;6455 upgrade + framing ({@link
 * WebSocketFraming}) over a plain {@link ServerSocket}, one virtual thread per connection. The
 * request/response query methods (and {@code submitTransaction}) are shared with the HTTP bridge
 * via {@link OgmiosRpc}; this server adds the WebSocket-only <b>chain-sync firehose</b> — {@code
 * findIntersection} + {@code nextBlock} streaming whole blocks (their raw era-tagged CBOR) from the
 * {@link BlockStore}, the Ogmios {@code includeCbor} shape.
 *
 * <p>The firehose is a per-connection forward cursor over block heights (no live tail-following yet
 * — it streams the retained history then reports the tip).
 */
public final class OgmiosWebSocketServer implements AutoCloseable {

  private static final HexFormat HEX = HexFormat.of();

  private final OgmiosRpc rpc;
  private final BlockStore blockStore; // nullable: the firehose needs whole blocks
  private ServerSocket serverSocket;
  private volatile boolean running;

  public OgmiosWebSocketServer(InMemoryIndex index) {
    this(index, null, null, null);
  }

  public OgmiosWebSocketServer(
      InMemoryIndex index,
      LedgerProjection projection,
      TxSubmitter submitter,
      BlockStore blockStore) {
    this.rpc = new OgmiosRpc(index, projection, submitter);
    this.blockStore = blockStore;
  }

  /** Bind + start accepting; returns the bound port. */
  public int start(int port) throws IOException {
    serverSocket = new ServerSocket();
    serverSocket.bind(new InetSocketAddress("127.0.0.1", port));
    running = true;
    Thread.ofVirtual().name("ogmios-ws-accept").start(this::acceptLoop);
    return serverSocket.getLocalPort();
  }

  @Override
  public void close() {
    running = false;
    if (serverSocket != null) {
      try {
        serverSocket.close();
      } catch (IOException ignored) {
        // shutting down
      }
    }
  }

  private void acceptLoop() {
    while (running) {
      try {
        Socket socket = serverSocket.accept();
        Thread.ofVirtual().name("ogmios-ws-conn").start(() -> handleConnection(socket));
      } catch (IOException e) {
        if (!running) {
          return; // closed during shutdown
        }
      }
    }
  }

  private void handleConnection(Socket socket) {
    try (socket;
        InputStream in = socket.getInputStream();
        OutputStream out = socket.getOutputStream()) {
      if (!upgrade(in, out)) {
        return;
      }
      long cursor = 0; // forward firehose read head (block height)
      while (running) {
        WebSocketFraming.Frame f = WebSocketFraming.readFrame(in);
        if (f == null || f.opcode() == WebSocketFraming.OP_CLOSE) {
          write(out, WebSocketFraming.closeFrame());
          return;
        }
        if (f.opcode() == WebSocketFraming.OP_PING) {
          write(out, WebSocketFraming.pongFrame(f.payload()));
          continue;
        }
        if (f.opcode() != WebSocketFraming.OP_TEXT) {
          continue;
        }
        String request = new String(f.payload(), StandardCharsets.UTF_8);
        cursor = respond(out, request, cursor);
      }
    } catch (IOException ignored) {
      // connection closed by peer / during shutdown
    }
  }

  /** Dispatch one request frame; returns the (possibly advanced) firehose cursor. */
  private long respond(OutputStream out, String request, long cursor) throws IOException {
    String method;
    Object id;
    try {
      @SuppressWarnings("unchecked")
      Map<String, Object> req = (Map<String, Object>) JsonParser.parse(request);
      method = (String) req.get("method");
      id = req.get("id");
    } catch (RuntimeException bad) {
      write(out, WebSocketFraming.textFrame(OgmiosRpc.error(null, null, -32700, "parse error")));
      return cursor;
    }
    return switch (method == null ? "" : method) {
      case "findIntersection" -> {
        write(out, WebSocketFraming.textFrame(findIntersection(id)));
        yield 0; // reset the read head to origin
      }
      case "nextBlock" -> {
        long[] next = {cursor};
        write(out, WebSocketFraming.textFrame(nextBlock(id, next)));
        yield next[0];
      }
      default -> {
        write(out, WebSocketFraming.textFrame(rpc.handleRequest(request)));
        yield cursor;
      }
    };
  }

  private String findIntersection(Object id) {
    String tip = rpc.tip();
    String result = Json.obj().raw("intersection", tip).raw("tip", tip).build();
    return ogmios("findIntersection", result, id);
  }

  /**
   * Stream the next stored block forward, advancing {@code cursor[0]}; report the tip when caught
   * up.
   */
  private String nextBlock(Object id, long[] cursor) {
    Optional<byte[]> block =
        blockStore == null ? Optional.empty() : blockStore.blockByHeight(cursor[0]);
    String result;
    if (block.isPresent()) {
      String blockJson = Json.obj().str("cbor", HEX.formatHex(block.get())).build();
      result =
          Json.obj()
              .str("direction", "forward")
              .raw("block", blockJson)
              .raw("tip", rpc.tip())
              .build();
      cursor[0]++;
    } else {
      // Caught up to the retained history: report the tip with no block (Ogmios "must wait").
      result = Json.obj().str("direction", "forward").raw("tip", rpc.tip()).build();
    }
    return ogmios("nextBlock", result, id);
  }

  private static String ogmios(String method, String result, Object id) {
    return Json.obj()
        .str("jsonrpc", "2.0")
        .str("method", method)
        .raw("result", result)
        .raw("id", OgmiosRpc.idJson(id))
        .build();
  }

  // ---- WebSocket upgrade ---------------------------------------------------

  private static boolean upgrade(InputStream in, OutputStream out) throws IOException {
    Map<String, String> headers = readHttpHeaders(in);
    String key = headers.get("sec-websocket-key");
    if (key == null) {
      write(out, "HTTP/1.1 400 Bad Request\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
      return false;
    }
    String response =
        "HTTP/1.1 101 Switching Protocols\r\n"
            + "Upgrade: websocket\r\n"
            + "Connection: Upgrade\r\n"
            + "Sec-WebSocket-Accept: "
            + WebSocketFraming.acceptKey(key)
            + "\r\n\r\n";
    write(out, response.getBytes(StandardCharsets.US_ASCII));
    return true;
  }

  /** Read the HTTP request line + headers (lowercased keys) up to the blank line. */
  private static Map<String, String> readHttpHeaders(InputStream in) throws IOException {
    Map<String, String> headers = new java.util.HashMap<>();
    String line;
    boolean first = true;
    while ((line = readLine(in)) != null && !line.isEmpty()) {
      if (first) {
        first = false; // the request line (GET / HTTP/1.1) — skip
        continue;
      }
      int colon = line.indexOf(':');
      if (colon > 0) {
        headers.put(
            line.substring(0, colon).trim().toLowerCase(java.util.Locale.ROOT),
            line.substring(colon + 1).trim());
      }
    }
    return headers;
  }

  private static String readLine(InputStream in) throws IOException {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    int b;
    while ((b = in.read()) >= 0) {
      if (b == '\n') {
        break;
      }
      if (b != '\r') {
        buf.write(b);
      }
    }
    if (b < 0 && buf.size() == 0) {
      return null;
    }
    return buf.toString(StandardCharsets.US_ASCII);
  }

  private static void write(OutputStream out, byte[] bytes) throws IOException {
    out.write(bytes);
    out.flush();
  }
}
