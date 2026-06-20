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
package com.zw3rk.bean.sentry.ingest;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.sentry.event.IngestBatch;
import com.zw3rk.bean.sentry.event.IngestBatchCodec;
import com.zw3rk.bean.sentry.event.RawObject;
import com.zw3rk.bean.sentry.event.SentryEvent;
import com.zw3rk.bean.sentry.event.SentryEventCodec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * {@code bean-sentry-ingest} (design §11.1): the central HTTP gateway that receives batched
 * observations from edge agents. Per batch it stores each raw tx/block CBOR in the {@link
 * RawObjectStore} (content-addressed, deduped), decodes each event and — unless its {@code
 * event_id} was already seen — writes it to the {@link MetadataSink}, then makes the metadata
 * durable <em>before</em> replying 200. A non-200 leaves the edge's spool intact for retry; the
 * dedup makes that retry idempotent.
 *
 * <p>Plain HTTP on the JDK {@link HttpServer} (no framework, no gRPC dep) — TLS/mTLS is terminated
 * by caddy/nginx in front and the sensor identity rides in the signed batch. One virtual thread per
 * request. {@code GET /v1/health} reports liveness + counters; {@code POST /v1/ingest/batch}
 * ingests.
 */
public final class IngestServer implements AutoCloseable {

  private final HttpServer http;
  private final RawObjectStore objects;
  private final MetadataSink metadata;
  private final EventIdDedup dedup;
  private final long maxBodyBytes;
  private final String authToken;

  private final AtomicLong batches = new AtomicLong();
  private final AtomicLong eventsIngested = new AtomicLong();
  private final AtomicLong rawIngested = new AtomicLong();
  private final AtomicLong duplicates = new AtomicLong();

  public IngestServer(IngestConfig config, RawObjectStore objects, MetadataSink metadata) {
    this.objects = objects;
    this.metadata = metadata;
    this.dedup = new EventIdDedup(config.dedupSize());
    this.maxBodyBytes = config.maxBodyBytes();
    this.authToken = config.authToken();
    // S2: refuse to expose an unauthenticated ingest. Bind loopback behind caddy/mTLS, or set a
    // token. Loopback (the proxy-fronted production pattern) stays open.
    if (exposed(config.host()) && (authToken == null || authToken.isEmpty())) {
      throw new IllegalStateException(
          "refusing to start unauthenticated on non-loopback host "
              + config.host()
              + ": set ingest.auth.token (or bind 127.0.0.1 behind a TLS proxy)");
    }
    try {
      this.http = HttpServer.create(new InetSocketAddress(config.host(), config.port()), 128);
    } catch (IOException e) {
      throw new UncheckedIOException("binding ingest " + config.host() + ":" + config.port(), e);
    }
    http.createContext("/v1/ingest/batch", this::handleBatch);
    http.createContext("/v1/health", this::handleHealth);
    http.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
  }

  public void start() {
    http.start();
  }

  /** The bound port (useful when configured with port 0 for an ephemeral test port). */
  public int port() {
    return http.getAddress().getPort();
  }

  public long eventsIngested() {
    return eventsIngested.get();
  }

  public long rawIngested() {
    return rawIngested.get();
  }

  @Override
  public void close() {
    http.stop(0);
    metadata.close();
  }

  private void handleHealth(HttpExchange ex) throws IOException {
    respond(
        ex,
        200,
        "{\"status\":\"ok\",\"batches\":"
            + batches.get()
            + ",\"events\":"
            + eventsIngested.get()
            + ",\"raw\":"
            + rawIngested.get()
            + ",\"deduped\":"
            + duplicates.get()
            + "}");
  }

  private void handleBatch(HttpExchange ex) throws IOException {
    try {
      if (!"POST".equals(ex.getRequestMethod())) {
        respond(ex, 405, err("POST required"));
        return;
      }
      if (!authorized(ex)) {
        respond(ex, 401, err("unauthorized"));
        return;
      }
      byte[] body;
      try {
        body = readBounded(ex.getRequestBody(), maxBodyBytes);
      } catch (BodyTooLargeException tooBig) {
        respond(ex, 413, err("body exceeds " + maxBodyBytes + " bytes"));
        return;
      }
      IngestBatch batch;
      try {
        batch = IngestBatchCodec.decode(body);
      } catch (RuntimeException malformed) {
        respond(ex, 400, err("malformed batch: " + malformed.getMessage()));
        return;
      }

      int raw = 0;
      int deduped = 0;
      for (byte[] record : batch.rawRecords()) {
        if (objects.put(RawObject.fromCbor(record))) {
          raw++;
        }
      }
      // C1: accept first, make durable, then record the dedup keys. Recording only AFTER a
      // successful flush keeps the retry idempotent WITHOUT losing events when the flush fails — a
      // failed flush 503s with nothing marked seen, so the edge's retry re-accepts and persists.
      java.util.LinkedHashSet<String> accepted = new java.util.LinkedHashSet<>();
      for (byte[] record : batch.eventRecords()) {
        SentryEvent event = SentryEventCodec.decode(record);
        String id = event.eventId();
        if (dedup.contains(id) || !accepted.add(id)) {
          deduped++; // already durable from a prior batch, or a duplicate within this batch
          continue;
        }
        metadata.accept(event);
      }
      metadata.flush(); // durable BEFORE we mark anything seen or reply 200
      accepted.forEach(dedup::record);
      int events = accepted.size();

      batches.incrementAndGet();
      eventsIngested.addAndGet(events);
      rawIngested.addAndGet(raw);
      duplicates.addAndGet(deduped);
      respond(
          ex,
          200,
          "{\"accepted\":true,\"events\":"
              + events
              + ",\"raw\":"
              + raw
              + ",\"deduped\":"
              + deduped
              + "}");
    } catch (RuntimeException internal) {
      // A backend hiccup (disk, a corrupt record) — 503 so the edge retries from its intact spool.
      respond(ex, 503, err("ingest error: " + internal.getClass().getSimpleName()));
    }
  }

  private boolean authorized(HttpExchange ex) {
    if (authToken == null || authToken.isEmpty()) {
      return true; // mTLS/auth terminated by the reverse proxy, or open (local) deployment
    }
    String header = ex.getRequestHeaders().getFirst("Authorization");
    // S1: constant-time compare — no timing side-channel on the bearer token.
    return header != null
        && java.security.MessageDigest.isEqual(
            ("Bearer " + authToken).getBytes(StandardCharsets.UTF_8),
            header.getBytes(StandardCharsets.UTF_8));
  }

  /** A non-loopback bind exposes the server beyond localhost (so it must be authenticated). */
  private static boolean exposed(String host) {
    return !(host.equals("127.0.0.1") || host.equals("::1") || host.equalsIgnoreCase("localhost"));
  }

  private static byte[] readBounded(InputStream in, long max) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[8192];
    long total = 0;
    int n;
    while ((n = in.read(buf)) != -1) {
      total += n;
      if (total > max) {
        throw new BodyTooLargeException();
      }
      out.write(buf, 0, n);
    }
    return out.toByteArray();
  }

  private static void respond(HttpExchange ex, int status, String json) throws IOException {
    byte[] body = json.getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().set("Content-Type", "application/json");
    ex.sendResponseHeaders(status, body.length);
    try (OutputStream os = ex.getResponseBody()) {
      os.write(body);
    }
  }

  private static String err(String message) {
    return "{\"accepted\":false,\"error\":\""
        + message.replace("\\", "\\\\").replace("\"", "\\\"")
        + "\"}";
  }

  private static final class BodyTooLargeException extends RuntimeException {}
}
