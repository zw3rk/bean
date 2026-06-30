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

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IndexQuery;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.MatchFilter;
import com.zw3rk.bean.index.Pattern;
import com.zw3rk.bean.index.QueryIndex;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.function.Supplier;

/**
 * A Kupo-compatible HTTP read API over the index (ADR-0011) — drop-in for tooling that already
 * speaks Kupo. Routes: {@code GET /matches[/{pattern}]} (with {@code spent}/{@code unspent}/{@code
 * order}/{@code created_*}/{@code spent_*} query params), {@code GET /datums/{hash}}, {@code GET
 * /scripts/{hash}}, {@code GET /metadata/{slot}}, {@code GET /checkpoints}, {@code GET /patterns},
 * {@code GET /health}.
 *
 * <p>The index is single-writer; every handler reads under the index read lock ({@code
 * index.read(...)}), so reads run concurrently and are excluded only while the ingest driver applies
 * a block. Backed by the JDK HTTP server with a virtual-thread executor — no third-party web
 * dependency (ADR-0011 dep policy).
 */
public final class KupoHttpServer implements AutoCloseable {

  private static final HexFormat HEX = HexFormat.of();

  private final QueryIndex index;
  private final IndexQuery query;
  private volatile boolean connected = true;
  private HttpServer server;
  private ExecutorService executor;

  public KupoHttpServer(QueryIndex index) {
    this.index = Objects.requireNonNull(index, "index");
    this.query = new IndexQuery(index);
  }

  /** Start on {@code port} (0 = ephemeral); returns the bound port. */
  public int start(int port) throws IOException {
    return start(port, null);
  }

  /** Start on {@code bindHost}:{@code port} (0 = ephemeral); returns the bound port. */
  public int start(int port, String bindHost) throws IOException {
    server = HttpServer.create(address(port, bindHost), 0);
    executor = HttpServerRuntime.newExecutor();
    server.setExecutor(executor);
    server.createContext("/", this::dispatch);
    server.start();
    return server.getAddress().getPort();
  }

  private static InetSocketAddress address(int port, String bindHost) {
    return bindHost == null || bindHost.isBlank()
        ? new InetSocketAddress(port)
        : new InetSocketAddress(bindHost, port);
  }

  public void setConnected(boolean connected) {
    this.connected = connected;
  }

  @Override
  public void close() {
    HttpServerRuntime.close(server, executor);
    server = null;
    executor = null;
  }

  private void dispatch(HttpExchange ex) throws IOException {
    try {
      if (!"GET".equals(ex.getRequestMethod())) {
        respond(ex, 405, Json.obj().str("error", "method not allowed").build());
        return;
      }
      String path = ex.getRequestURI().getPath();
      Map<String, String> q = queryParams(ex);
      route(ex, path, q);
    } catch (IllegalArgumentException bad) {
      respond(ex, 400, Json.obj().str("error", String.valueOf(bad.getMessage())).build());
    } catch (RuntimeException err) {
      respond(ex, 500, Json.obj().str("error", String.valueOf(err.getMessage())).build());
    }
  }

  private void route(HttpExchange ex, String path, Map<String, String> q) throws IOException {
    if (path.equals("/health")) {
      respond(ex, 200, readIndex(() -> KupoJson.health(index.tip().orElse(null), connected)));
    } else if (path.equals("/matches")) {
      Pattern pattern = Pattern.any();
      requireBoundedPattern(pattern, q);
      List<Match> matches = readIndex(() -> query.query(pattern, filterOf(q)));
      respond(ex, 200, KupoJson.matches(matches));
    } else if (path.startsWith("/matches/")) {
      Pattern pattern = KupoPattern.parse(segment(path, "/matches/"));
      requireBoundedPattern(pattern, q);
      List<Match> matches = readIndex(() -> query.query(pattern, filterOf(q)));
      respond(ex, 200, KupoJson.matches(matches));
    } else if (path.startsWith("/datums/")) {
      Optional<byte[]> d = readIndex(() -> index.datum(HEX.parseHex(segment(path, "/datums/"))));
      if (d.isPresent()) {
        respond(ex, 200, KupoJson.datum(d.get()));
      } else {
        respond(ex, 404, Json.obj().nul("datum").build());
      }
    } else if (path.startsWith("/scripts/")) {
      Optional<com.zw3rk.bean.index.ScriptEntry> s =
          readIndex(() -> index.script(HEX.parseHex(segment(path, "/scripts/"))));
      if (s.isPresent()) {
        respond(ex, 200, KupoJson.script(s.get()));
      } else {
        respond(ex, 404, Json.obj().nul("script").build());
      }
    } else if (path.startsWith("/metadata/")) {
      long slot = Long.parseLong(segment(path, "/metadata/"));
      Json.Arr arr = Json.arr();
      for (InMemoryIndex.MetadataEntry m : readIndex(() -> index.metadata(slot))) {
        arr.raw(
            Json.obj()
                .str("transaction_id", m.txId())
                .str("raw_metadata", HEX.formatHex(m.bytes()))
                .build());
      }
      respond(ex, 200, arr.build());
    } else if (path.equals("/checkpoints")) {
      Json.Arr arr = Json.arr();
      readIndex(index::tip)
          .ifPresent(
              t ->
                  arr.raw(
                      Json.obj().num("slot_no", t.slot()).str("header_hash", t.hashHex()).build()));
      respond(ex, 200, arr.build());
    } else if (path.equals("/patterns")) {
      respond(ex, 200, Json.arr().str("*").build());
    } else if (path.equals("/metrics")) {
      respondText(ex, 200, metrics());
    } else {
      respond(ex, 404, Json.obj().str("error", "not found").build());
    }
  }

  /** Prometheus exposition for {@code GET /metrics}. */
  private String metrics() {
    long tipSlot = readIndex(() -> index.tip().map(p -> p.slot()).orElse(-1L));
    int matches = readIndex(index::matchCount);
    return "# HELP bean_index_matches_total Indexed outputs (matches).\n"
        + "# TYPE bean_index_matches_total gauge\n"
        + "bean_index_matches_total "
        + matches
        + "\n"
        + "# HELP bean_index_tip_slot Current index tip slot (-1 at origin).\n"
        + "# TYPE bean_index_tip_slot gauge\n"
        + "bean_index_tip_slot "
        + tipSlot
        + "\n";
  }

  private <T> T readIndex(Supplier<T> read) {
    // Shared read lock: concurrent with other reads, excluded only by ingest/close (IndexLock).
    return index.read(read);
  }

  private static void respondText(HttpExchange ex, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().set("Content-Type", "text/plain; version=0.0.4");
    ex.sendResponseHeaders(status, bytes.length);
    try (OutputStream os = ex.getResponseBody()) {
      os.write(bytes);
    }
  }

  /** Build a {@link MatchFilter} from the Kupo query parameters. */
  private static MatchFilter filterOf(Map<String, String> q) {
    MatchFilter f = MatchFilter.ALL;
    if (q.containsKey("unspent")) {
      f = f.withSpentness(MatchFilter.Spentness.UNSPENT);
    } else if (q.containsKey("spent")) {
      f = f.withSpentness(MatchFilter.Spentness.SPENT);
    }
    if ("most_recent_first".equals(q.get("order"))) {
      f = f.withOrder(MatchFilter.Order.MOST_RECENT_FIRST);
    }
    if (q.containsKey("created_after")) {
      f = f.withCreatedAfter(slot(q.get("created_after")));
    }
    if (q.containsKey("created_before")) {
      f = f.withCreatedBefore(slot(q.get("created_before")));
    }
    if (q.containsKey("spent_after")) {
      f = f.withSpentAfter(slot(q.get("spent_after")));
    }
    if (q.containsKey("spent_before")) {
      f = f.withSpentBefore(slot(q.get("spent_before")));
    }
    return f;
  }

  private static void requireBoundedPattern(Pattern pattern, Map<String, String> q) {
    if (pattern instanceof Pattern.Any
        && !Boolean.parseBoolean(q.getOrDefault("allow_full_scan", "false"))) {
      throw new IllegalArgumentException(
          "wildcard matches require allow_full_scan=true; use an address, asset, policy, or output"
              + " pattern for low-latency queries");
    }
  }

  /** A Kupo slot bound is {@code slot_no} or {@code slot_no.header_hash}; take the slot. */
  private static long slot(String value) {
    int dot = value.indexOf('.');
    return Long.parseLong(dot < 0 ? value : value.substring(0, dot));
  }

  private static String segment(String path, String prefix) {
    return URLDecoder.decode(path.substring(prefix.length()), StandardCharsets.UTF_8);
  }

  private static Map<String, String> queryParams(HttpExchange ex) {
    Map<String, String> map = new java.util.HashMap<>();
    String raw = ex.getRequestURI().getRawQuery();
    if (raw == null || raw.isEmpty()) {
      return map;
    }
    for (String pair : raw.split("&")) {
      int eq = pair.indexOf('=');
      String key = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
      String val = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
      map.put(key, val);
    }
    return map;
  }

  private static void respond(HttpExchange ex, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().set("Content-Type", "application/json");
    ex.sendResponseHeaders(status, bytes.length);
    try (OutputStream os = ex.getResponseBody()) {
      os.write(bytes);
    }
  }

  /** Exposed for tests: the matches a pattern+params would return, as JSON. */
  List<Match> queryMatches(String pattern, Map<String, String> params) {
    Pattern parsed = KupoPattern.parse(pattern);
    requireBoundedPattern(parsed, params);
    return readIndex(() -> query.query(parsed, filterOf(params)));
  }
}
