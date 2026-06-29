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
package com.zw3rk.bean.sentry.coordinator;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.sentry.event.BloomFilter;
import com.zw3rk.bean.sentry.event.ClaimCodec;
import com.zw3rk.bean.sentry.event.ClaimRequest;
import com.zw3rk.bean.sentry.event.ClaimResponse;
import com.zw3rk.bean.sentry.event.ClaimResponse.ClaimResult;
import com.zw3rk.bean.sentry.event.ClaimResponse.Decision;
import com.zw3rk.bean.sentry.event.RawObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The JDK body-dedup coordinator (lode/plan/bean-sentry-coordinator.md §3) — the CF Worker's
 * portable twin, serving the identical §1 wire over a {@link BodyStore}. Routes: {@code GET
 * /v1/known.bloom}, {@code GET /v1/bodies/<network>/<kind>/<idhex>}, {@code POST
 * /v1/bodies/claim}, {@code PUT /v1/bodies/put}, {@code GET /v1/health}. Bloom/claim take a bearer
 * token; the PUT URL is a short-lived HMAC capability so sentries hold no store creds. Pure JDK
 * ({@code HttpServer} + {@code javax.crypto} HMAC).
 */
public final class CoordinatorServer implements AutoCloseable {

  private static final String BODY_GET_PREFIX = "/v1/bodies/";

  private final CoordinatorConfig config;
  private final BodyStore store;
  private final KnownBloomCache blooms;
  private final PendingClaims pending = new PendingClaims();
  private HttpServer server;

  public CoordinatorServer(CoordinatorConfig config, BodyStore store, KnownBloomCache blooms) {
    this.config = config;
    this.store = store;
    this.blooms = blooms;
  }

  public void start() {
    // S2: refuse to expose an unauthenticated coordinator. A non-loopback bind with no token would
    // let anyone read the bloom, claim, and PUT bodies. Loopback (behind caddy/mTLS) stays open.
    if (exposed(config.host()) && config.authToken().isEmpty()) {
      throw new IllegalStateException(
          "refusing to start unauthenticated on non-loopback host "
              + config.host()
              + ": set coordinator.auth.token (or bind 127.0.0.1 for a proxy-fronted/local run)");
    }
    try {
      server = HttpServer.create(new InetSocketAddress(config.host(), config.port()), 0);
    } catch (IOException e) {
      throw new UncheckedIOException(
          "binding coordinator " + config.host() + ":" + config.port(), e);
    }
    server.createContext(
        "/v1/health",
        ex ->
            respond(
                ex,
                200,
                "application/json",
                "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8)));
    server.createContext("/v1/known.bloom", this::handleBloom);
    server.createContext("/v1/bodies/claim", this::handleClaim);
    server.createContext("/v1/bodies/put", this::handlePut);
    server.createContext(BODY_GET_PREFIX, this::handleGetBody);
    server.start();
  }

  public int port() {
    return server.getAddress().getPort();
  }

  private void handleBloom(HttpExchange ex) throws IOException {
    if (!ex.getRequestMethod().equals("GET") || !bearerOk(ex)) {
      respond(ex, bearerOk(ex) ? 405 : 401, "text/plain", new byte[0]);
      return;
    }
    Map<String, String> q = query(ex);
    String network = q.getOrDefault("network", "");
    long have = parseLong(q.get("have"), 0);
    Optional<BloomFilter> bloom = blooms.get(network);
    if (bloom.isEmpty() || bloom.get().generation() <= have) {
      respond(ex, 304, "application/octet-stream", new byte[0]);
      return;
    }
    respond(ex, 200, "application/octet-stream", bloom.get().toBytes());
  }

  private void handleClaim(HttpExchange ex) throws IOException {
    if (!ex.getRequestURI().getRawPath().equals("/v1/bodies/claim")) {
      handleGetBody(ex);
      return;
    }
    if (!ex.getRequestMethod().equals("POST") || !bearerOk(ex)) {
      respond(ex, bearerOk(ex) ? 405 : 401, "text/plain", new byte[0]);
      return;
    }
    Optional<byte[]> body = readBody(ex);
    if (body.isEmpty()) {
      respond(ex, 413, "text/plain", "body too large".getBytes(StandardCharsets.UTF_8));
      return;
    }
    ClaimRequest req = ClaimCodec.decodeRequest(body.get());
    long exp = System.currentTimeMillis() / 1000 + config.putTtlSeconds();
    List<ClaimResult> results = new ArrayList<>(req.items().size());
    for (ClaimRequest.ClaimItem item : req.items()) {
      String key =
          "raw/"
              + req.network()
              + "/"
              + item.kind().name().toLowerCase()
              + "/"
              + HexFormat.of().formatHex(item.id());
      if (store.has(key) || !pending.tryClaim(key, config.putTtlSeconds() * 1000)) {
        // already stored, OR another sentry holds a live pending claim → don't upload it twice
        results.add(new ClaimResult(item.id(), Decision.SKIP, "", 0));
      } else {
        String base =
            config.publicUrl().isEmpty()
                ? "http://" + ex.getRequestHeaders().getFirst("Host")
                : config.publicUrl();
        String url =
            base
                + "/v1/bodies/put?key="
                + URLEncoder.encode(key, StandardCharsets.UTF_8)
                + "&exp="
                + exp
                + "&sig="
                + sign(key, exp);
        results.add(new ClaimResult(item.id(), Decision.UPLOAD, url, exp));
      }
    }
    respond(ex, 200, "application/cbor", ClaimCodec.encodeResponse(new ClaimResponse(results)));
  }

  private void handlePut(HttpExchange ex) throws IOException {
    if (!ex.getRequestURI().getRawPath().equals("/v1/bodies/put")) {
      handleGetBody(ex);
      return;
    }
    if (!ex.getRequestMethod().equals("PUT")) {
      respond(ex, 405, "text/plain", new byte[0]);
      return;
    }
    Map<String, String> q = query(ex);
    String key = q.getOrDefault("key", "");
    long exp = parseLong(q.get("exp"), 0);
    String sig = q.getOrDefault("sig", "");
    if (!key.startsWith("raw/")) {
      respond(ex, 400, "text/plain", "bad key".getBytes(StandardCharsets.UTF_8));
      return;
    }
    if (!config.authToken().isEmpty()) {
      if (exp < System.currentTimeMillis() / 1000 || !constantTimeEquals(sig, sign(key, exp))) {
        respond(ex, 403, "text/plain", "bad capability".getBytes(StandardCharsets.UTF_8));
        return;
      }
    }
    Optional<byte[]> body = readBody(ex);
    if (body.isEmpty()) {
      respond(ex, 413, "text/plain", "body too large".getBytes(StandardCharsets.UTF_8));
      return;
    }
    store.put(key, body.get());
    pending.clear(key); // stored — release the pending guard
    // C2: fold the id into the live bloom incrementally (mirrors the CF BloomDO) — no O(N) re-walk.
    String[] parts = key.split("/"); // raw / <network> / <kind> / <idhex>
    if (parts.length == 4) {
      blooms.add(parts[1], HexFormat.of().parseHex(parts[3]));
    }
    respond(ex, 200, "text/plain", new byte[0]);
  }

  private void handleGetBody(HttpExchange ex) throws IOException {
    if (!ex.getRequestMethod().equals("GET")) {
      respond(ex, 405, "text/plain", new byte[0]);
      return;
    }
    Optional<String> key = bodyGetKey(ex.getRequestURI().getRawPath());
    if (key.isEmpty()) {
      respond(ex, 400, "text/plain", "bad body key".getBytes(StandardCharsets.UTF_8));
      return;
    }
    Optional<byte[]> body = store.get(key.get());
    if (body.isEmpty()) {
      respond(ex, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8));
      return;
    }
    ex.getResponseHeaders().set("Cache-Control", "public, max-age=31536000, immutable");
    respond(ex, 200, "application/octet-stream", body.get());
  }

  private boolean bearerOk(HttpExchange ex) {
    if (config.authToken().isEmpty()) {
      return true;
    }
    String header = ex.getRequestHeaders().getFirst("Authorization");
    return header != null && constantTimeEquals("Bearer " + config.authToken(), header);
  }

  /**
   * Constant-time compare (UTF-8) — no timing side-channel on the bearer token / PUT capability.
   */
  private static boolean constantTimeEquals(String a, String b) {
    return MessageDigest.isEqual(
        a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
  }

  /** A non-loopback bind exposes the server beyond localhost (so it must be authenticated). */
  private static boolean exposed(String host) {
    return !(host.equals("127.0.0.1") || host.equals("::1") || host.equalsIgnoreCase("localhost"));
  }

  private static Optional<String> bodyGetKey(String rawPath) {
    if (!rawPath.startsWith(BODY_GET_PREFIX)) {
      return Optional.empty();
    }
    String suffix = rawPath.substring(BODY_GET_PREFIX.length());
    String[] parts = suffix.split("/", -1);
    if (parts.length != 3
        || !validNetwork(parts[0])
        || !validKind(parts[1])
        || !validIdHex(parts[2])) {
      return Optional.empty();
    }
    return Optional.of("raw/" + suffix);
  }

  private static boolean validNetwork(String s) {
    if (s.isEmpty()) {
      return false;
    }
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_')) {
        return false;
      }
    }
    return true;
  }

  private static boolean validKind(String s) {
    for (RawObject.Kind kind : RawObject.Kind.values()) {
      if (kind.name().equalsIgnoreCase(s) && kind.name().toLowerCase().equals(s)) {
        return true;
      }
    }
    return false;
  }

  private static boolean validIdHex(String s) {
    if (s.length() != 64) {
      return false;
    }
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
        return false;
      }
    }
    return true;
  }

  /** Read the request body capped at {@code maxBodyBytes}; empty ⇒ over the cap (caller → 413). */
  private Optional<byte[]> readBody(HttpExchange ex) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[8192];
    long total = 0;
    int n;
    try (InputStream in = ex.getRequestBody()) {
      while ((n = in.read(buf)) != -1) {
        total += n;
        if (total > config.maxBodyBytes()) {
          return Optional.empty();
        }
        out.write(buf, 0, n);
      }
    }
    return Optional.of(out.toByteArray());
  }

  /** HMAC-SHA256(authToken, key|exp) → hex; the PUT capability ("dev" when no token). */
  String sign(String key, long exp) {
    if (config.authToken().isEmpty()) {
      return "dev";
    }
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(
          new SecretKeySpec(config.authToken().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
      return HexFormat.of()
          .formatHex(mac.doFinal((key + "\n" + exp).getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.GeneralSecurityException e) {
      throw new IllegalStateException("HMAC unavailable", e);
    }
  }

  private static Map<String, String> query(HttpExchange ex) {
    String raw = ex.getRequestURI().getRawQuery();
    Map<String, String> out = new java.util.HashMap<>();
    if (raw != null) {
      for (String pair : raw.split("&")) {
        int eq = pair.indexOf('=');
        if (eq > 0) {
          out.put(
              URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
              URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
      }
    }
    return out;
  }

  private static long parseLong(String s, long dflt) {
    try {
      return s == null ? dflt : Long.parseLong(s);
    } catch (NumberFormatException e) {
      return dflt;
    }
  }

  private static void respond(HttpExchange ex, int status, String contentType, byte[] body)
      throws IOException {
    ex.getResponseHeaders().set("Content-Type", contentType);
    ex.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
    if (body.length > 0) {
      try (OutputStream os = ex.getResponseBody()) {
        os.write(body);
      }
    }
    ex.close();
  }

  @Override
  public void close() {
    if (server != null) {
      server.stop(0);
    }
  }
}
