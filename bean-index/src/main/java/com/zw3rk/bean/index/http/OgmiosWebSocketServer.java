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
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.leios.LeiosIndex;
import com.zw3rk.bean.index.node.TxSubmitter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * An Ogmios-compatible WebSocket bridge (ADR-0011) — Ogmios' native transport. The JDK has no
 * WebSocket server, so this hand-rolls the RFC&nbsp;6455 upgrade + framing ({@link
 * WebSocketFraming}) over a plain {@link ServerSocket}, one virtual thread per connection. The
 * request/response query methods (and {@code submitTransaction}) are shared with the HTTP bridge
 * via {@link OgmiosRpc}; this server adds the WebSocket-only <b>chain-sync firehose</b> — {@code
 * findIntersection} + {@code nextBlock} streaming whole blocks from the {@link BlockStore}.
 *
 * <p>The firehose is a per-connection cursor: {@code findIntersection} resolves the client's points
 * against the retained chain (or {@code origin}), seeds the cursor, and arms a RollBackward to the
 * intersection (or returns {@code IntersectionNotFound}); {@code nextBlock} then rolls backward
 * once and afterwards forward, <b>awaiting</b> the next ingested block at the tip. A Conway block
 * is rendered to the Ogmios {@code Block<Praos>} JSON ({@link OgmiosBlock}, T1.10); a
 * not-yet-decodable era falls back to a cbor-only stand-in so streaming continues.
 */
public final class OgmiosWebSocketServer implements AutoCloseable {

  private static final HexFormat HEX = HexFormat.of();

  private final OgmiosRpc rpc;
  private final BlockStore blockStore; // nullable: the firehose needs whole blocks
  private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
  private ServerSocket serverSocket;
  private ExecutorService executor;
  private volatile boolean running;

  public OgmiosWebSocketServer(QueryIndex index) {
    this(index, null, null, null);
  }

  public OgmiosWebSocketServer(
      QueryIndex index, LedgerProjection projection, TxSubmitter submitter, BlockStore blockStore) {
    this(index, projection, submitter, blockStore, null);
  }

  public OgmiosWebSocketServer(
      QueryIndex index,
      LedgerProjection projection,
      TxSubmitter submitter,
      BlockStore blockStore,
      LeiosIndex leiosIndex) {
    this(index, projection, submitter, blockStore, leiosIndex, true);
  }

  public OgmiosWebSocketServer(
      QueryIndex index,
      LedgerProjection projection,
      TxSubmitter submitter,
      BlockStore blockStore,
      LeiosIndex leiosIndex,
      boolean projectionApisReady) {
    this(index, projection, submitter, blockStore, leiosIndex, () -> projectionApisReady);
  }

  public OgmiosWebSocketServer(
      QueryIndex index,
      LedgerProjection projection,
      TxSubmitter submitter,
      BlockStore blockStore,
      LeiosIndex leiosIndex,
      BooleanSupplier projectionApisReady) {
    this.rpc = new OgmiosRpc(index, projection, submitter, leiosIndex, projectionApisReady);
    this.blockStore = blockStore;
  }

  /** Bind + start accepting; returns the bound port. */
  public int start(int port) throws IOException {
    return start(port, "127.0.0.1");
  }

  /** Bind + start accepting; returns the bound port. */
  public int start(int port, String bindHost) throws IOException {
    serverSocket = new ServerSocket();
    serverSocket.bind(new InetSocketAddress(bindHost, port));
    executor = Executors.newVirtualThreadPerTaskExecutor();
    running = true;
    executor.submit(this::acceptLoop);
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
    for (Socket socket : sockets) {
      try {
        socket.close();
      } catch (IOException ignored) {
        // shutting down
      }
    }
    if (executor != null) {
      executor.shutdown();
      try {
        if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
          executor.shutdownNow();
        }
      } catch (InterruptedException e) {
        executor.shutdownNow();
        Thread.currentThread().interrupt();
      }
    }
    serverSocket = null;
    executor = null;
  }

  private void acceptLoop() {
    while (running) {
      try {
        Socket socket = serverSocket.accept();
        sockets.add(socket);
        try {
          executor.submit(
              () -> {
                try {
                  handleConnection(socket);
                } finally {
                  sockets.remove(socket);
                }
              });
        } catch (RejectedExecutionException closing) {
          sockets.remove(socket);
          socket.close();
          if (!running) {
            return;
          }
        }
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
      Firehose fh = new Firehose(); // per-connection chain-sync state
      while (running) {
        WebSocketFraming.Frame f;
        try {
          f = WebSocketFraming.readFrame(in);
        } catch (WebSocketFraming.ProtocolViolation pv) {
          write(out, WebSocketFraming.closeFrame(pv.closeCode)); // RFC 6455 §5.5.1 close with code
          return;
        }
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
        final String request;
        try {
          request =
              StandardCharsets.UTF_8
                  .newDecoder()
                  .onMalformedInput(CodingErrorAction.REPORT)
                  .onUnmappableCharacter(CodingErrorAction.REPORT)
                  .decode(ByteBuffer.wrap(f.payload()))
                  .toString();
        } catch (CharacterCodingException badUtf8) {
          write(out, WebSocketFraming.closeFrame(1007)); // invalid UTF-8 in a text frame (§8.1)
          return;
        }
        respond(out, request, fh);
      }
    } catch (IOException ignored) {
      // connection closed by peer / during shutdown
    }
  }

  /** Dispatch one request frame, mutating the per-connection firehose state. */
  @SuppressWarnings("unchecked")
  private void respond(OutputStream out, String request, Firehose fh) throws IOException {
    String method;
    Object id;
    Map<String, Object> req;
    try {
      req = (Map<String, Object>) JsonParser.parse(request);
      method = (String) req.get("method");
      id = req.get("id");
    } catch (RuntimeException bad) {
      write(out, WebSocketFraming.textFrame(OgmiosRpc.error(null, null, -32700, "parse error")));
      return;
    }
    switch (method == null ? "" : method) {
      case "findIntersection" ->
          write(out, WebSocketFraming.textFrame(findIntersection(id, req, fh)));
      case "nextBlock" -> write(out, WebSocketFraming.textFrame(nextBlock(id, fh)));
      default -> write(out, WebSocketFraming.textFrame(rpc.handleRequest(request)));
    }
  }

  /**
   * Resolve the client's {@code params.points} against the retained chain (W2): seed the firehose
   * at the highest point we hold (or origin), arming a RollBackward to it; otherwise an {@code
   * IntersectionNotFound} error. Never ignores the points (the old bug always returned the tip).
   */
  private String findIntersection(Object id, Map<String, Object> req, Firehose fh) {
    List<?> points =
        req.get("params") instanceof Map<?, ?> p && p.get("points") instanceof List<?> l
            ? l
            : List.of();
    String bestPoint = null;
    long bestSlot = -1;
    long seedHeight = 0;
    boolean origin = false;
    for (Object pt : points) {
      if (pt instanceof String s && s.equals("origin")) {
        origin = true;
      } else if (pt instanceof Map<?, ?> m
          && m.get("id") instanceof String idHex
          && m.get("slot") instanceof Number slot
          && blockStore != null) {
        OptionalLong h;
        try {
          h = blockStore.heightByHash(HEX.parseHex(idHex));
        } catch (RuntimeException badHex) {
          continue;
        }
        if (h.isPresent() && slot.longValue() > bestSlot) {
          bestSlot = slot.longValue();
          bestPoint = Json.obj().num("slot", slot.longValue()).str("id", idHex).build();
          seedHeight = h.getAsLong() + 1; // stream blocks AFTER the intersection
        }
      }
    }
    if (bestPoint != null) {
      fh.arm(bestPoint, seedHeight);
      return ogmios(
          "findIntersection",
          Json.obj().raw("intersection", bestPoint).raw("tip", rpc.tip()).build(),
          id);
    }
    if (origin) {
      long low = blockStore == null ? 0 : blockStore.lowestHeight().orElse(0);
      fh.arm(Json.string("origin"), low);
      return ogmios(
          "findIntersection",
          Json.obj().raw("intersection", Json.string("origin")).raw("tip", rpc.tip()).build(),
          id);
    }
    String error =
        Json.obj()
            .num("code", 1000)
            .str("message", "No intersection found.")
            .raw("data", Json.obj().raw("tip", rpc.tip()).build())
            .build();
    return Json.obj()
        .str("jsonrpc", "2.0")
        .str("method", "findIntersection")
        .raw("error", error)
        .raw("id", OgmiosRpc.idJson(id))
        .build();
  }

  /**
   * Stream chain-sync forward (W1/W3/W4): the first {@code nextBlock} after a {@code
   * findIntersection} rolls <b>backward</b> to the intersection; subsequent ones roll forward, each
   * carrying the whole block (raw CBOR). At the tip it <b>awaits</b> the next ingested block
   * (Ogmios blocks there) rather than emitting a block-less forward.
   */
  private String nextBlock(Object id, Firehose fh) {
    if (fh.rollbackPending) {
      fh.rollbackPending = false;
      return ogmios(
          "nextBlock",
          Json.obj()
              .str("direction", "backward")
              .raw("point", fh.rollbackPoint)
              .raw("tip", firehoseTip())
              .build(),
          id);
    }
    while (running && blockStore != null) {
      Optional<byte[]> block = blockStore.awaitBlockByHeight(fh.height, AWAIT_TIP_MILLIS);
      if (block.isPresent()) {
        // Render the decoded Ogmios Block (T1.10) — the conformant RollForward shape. A non-Conway
        // (e.g. future-era, not-yet-decodable) block can't be rendered to a schema Block; fall back
        // to a cbor-only stand-in so streaming continues (non-conformant, but functional).
        String rendered = OgmiosBlock.render(block.get());
        String blockJson =
            rendered != null
                ? rendered
                : Json.obj().str("cbor", HEX.formatHex(block.get())).build();
        String result =
            Json.obj()
                .str("direction", "forward")
                .raw("block", blockJson)
                .raw("tip", firehoseTip())
                .build();
        fh.height++;
        return ogmios("nextBlock", result, id);
      }
      // timed out at the tip with no new block — loop and keep awaiting (Ogmios blocks here).
    }
    // no block store, or the server is stopping.
    return ogmios(
        "nextBlock", Json.obj().str("direction", "forward").raw("tip", firehoseTip()).build(), id);
  }

  /**
   * The chain tip for a chain-sync message — a full Ogmios {@code Tip} ({@code {slot, id, height}})
   * derived from the highest retained block (the firehose's {@code tip} field requires {@code
   * height}, unlike {@code queryNetwork/tip}'s {@code PointOrOrigin}). Falls back to {@code
   * rpc.tip()} (origin / a point) when there is no decodable tip block.
   */
  private String firehoseTip() {
    if (blockStore != null) {
      Optional<byte[]> tipBlock = blockStore.tipBlock();
      if (tipBlock.isPresent()) {
        String tip = OgmiosBlock.tipOf(tipBlock.get());
        if (tip != null) {
          return tip;
        }
      }
    }
    return rpc.tip();
  }

  /** How long {@code nextBlock} waits for the next block at the tip before re-checking shutdown. */
  private static final long AWAIT_TIP_MILLIS = 1_000;

  /** Per-connection chain-sync state: the forward read head + a one-shot pending RollBackward. */
  private static final class Firehose {
    long height; // next block height to stream forward
    boolean rollbackPending; // the first nextBlock after findIntersection rolls back
    String rollbackPoint = Json.string("origin"); // the PointOrOrigin to roll back to

    void arm(String pointJson, long seedHeight) {
      this.rollbackPoint = pointJson;
      this.height = seedHeight;
      this.rollbackPending = true;
    }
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
