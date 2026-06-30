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

import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IndexQuery;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.MatchFilter;
import com.zw3rk.bean.index.Pattern;
import com.zw3rk.bean.index.QueryIndex;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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
 * a block. The routing is transport-agnostic ({@link HttpRoute}): served by Helidon (default,
 * HTTP/1.1 + h2c HTTP/2) or the legacy JDK server ({@code --legacy-http}) via {@link
 * QueryHttpTransport}. Step 3, lode/plan/bean-index-100k-scaling.md.
 */
public final class KupoHttpServer implements AutoCloseable {

  private static final HexFormat HEX = HexFormat.of();

  /** The Kupo filter/query params {@link #route} reads (probed off {@link HttpReq}). */
  private static final List<String> KUPO_PARAMS =
      List.of(
          "unspent",
          "spent",
          "order",
          "created_after",
          "created_before",
          "spent_after",
          "spent_before",
          "allow_full_scan");

  private final QueryIndex index;
  private final IndexQuery query;
  private volatile boolean connected = true;
  private QueryHttpTransport transport;

  public KupoHttpServer(QueryIndex index) {
    this.index = Objects.requireNonNull(index, "index");
    this.query = new IndexQuery(index);
  }

  /** Start on {@code port} (0 = ephemeral) on the default (Helidon) transport; returns the port. */
  public int start(int port) {
    return start(port, null);
  }

  /** Start on {@code bindHost}:{@code port} on the default (Helidon) transport. */
  public int start(int port, String bindHost) {
    return start(port, bindHost, false);
  }

  /** Start on {@code bindHost}:{@code port}; {@code legacy} selects the JDK fallback transport. */
  public int start(int port, String bindHost, boolean legacy) {
    transport = QueryHttpTransport.create(legacy);
    return transport.start(port, bindHost, this::handle, KupoHttpServer::error);
  }

  public void setConnected(boolean connected) {
    this.connected = connected;
  }

  @Override
  public void close() {
    if (transport != null) {
      transport.close();
      transport = null;
    }
  }

  /** Route a request to a reply; only GET is served. Bad input throws → mapped to 400 by {@link #error}. */
  private HttpReply handle(HttpReq req) {
    if (!"GET".equals(req.method())) {
      return HttpReply.json(405, Json.obj().str("error", "method not allowed").build());
    }
    return route(req.path(), req);
  }

  /** Uncaught route exception → 400 for bad input, else 500 (preserves the JDK-server contract). */
  private static HttpReply error(Throwable t) {
    int status = t instanceof IllegalArgumentException ? 400 : 500;
    return HttpReply.json(status, Json.obj().str("error", String.valueOf(t.getMessage())).build());
  }

  private HttpReply route(String path, HttpReq req) {
    if (path.equals("/health")) {
      return HttpReply.json(200, readIndex(() -> KupoJson.health(index.tip().orElse(null), connected)));
    } else if (path.equals("/matches")) {
      Pattern pattern = Pattern.any();
      Map<String, String> q = params(req);
      requireBoundedPattern(pattern, q);
      List<Match> matches = readIndex(() -> query.query(pattern, filterOf(q)));
      return HttpReply.json(200, KupoJson.matches(matches));
    } else if (path.startsWith("/matches/")) {
      Pattern pattern = KupoPattern.parse(segment(path, "/matches/"));
      Map<String, String> q = params(req);
      requireBoundedPattern(pattern, q);
      List<Match> matches = readIndex(() -> query.query(pattern, filterOf(q)));
      return HttpReply.json(200, KupoJson.matches(matches));
    } else if (path.startsWith("/datums/")) {
      Optional<byte[]> d = readIndex(() -> index.datum(HEX.parseHex(segment(path, "/datums/"))));
      return d.isPresent()
          ? HttpReply.json(200, KupoJson.datum(d.get()))
          : HttpReply.json(404, Json.obj().nul("datum").build());
    } else if (path.startsWith("/scripts/")) {
      Optional<com.zw3rk.bean.index.ScriptEntry> s =
          readIndex(() -> index.script(HEX.parseHex(segment(path, "/scripts/"))));
      return s.isPresent()
          ? HttpReply.json(200, KupoJson.script(s.get()))
          : HttpReply.json(404, Json.obj().nul("script").build());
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
      return HttpReply.json(200, arr.build());
    } else if (path.equals("/checkpoints")) {
      Json.Arr arr = Json.arr();
      readIndex(index::tip)
          .ifPresent(
              t ->
                  arr.raw(
                      Json.obj().num("slot_no", t.slot()).str("header_hash", t.hashHex()).build()));
      return HttpReply.json(200, arr.build());
    } else if (path.equals("/patterns")) {
      return HttpReply.json(200, Json.arr().str("*").build());
    } else if (path.equals("/metrics")) {
      return HttpReply.text(200, "text/plain; version=0.0.4", metrics());
    } else {
      return HttpReply.json(404, Json.obj().str("error", "not found").build());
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

  /** The Kupo query params present on the request, as a map (presence-keyed filters need this). */
  private static Map<String, String> params(HttpReq req) {
    Map<String, String> map = new HashMap<>();
    for (String key : KUPO_PARAMS) {
      req.q(key).ifPresent(v -> map.put(key, v));
    }
    return map;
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

  /** Exposed for tests: the matches a pattern+params would return, as JSON. */
  List<Match> queryMatches(String pattern, Map<String, String> params) {
    Pattern parsed = KupoPattern.parse(pattern);
    requireBoundedPattern(parsed, params);
    return readIndex(() -> query.query(parsed, filterOf(params)));
  }
}
