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

import com.zw3rk.bean.sentry.event.SentryEvent;
import com.zw3rk.bean.sentry.event.SentryEventJson;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;

/**
 * A {@link MetadataSink} that streams accepted events straight into ClickHouse over its HTTP
 * interface — one {@code INSERT … FORMAT JSONEachRow} per {@link #flush} (i.e. per ingested batch).
 * This is the continuous, near-real-time path that retires the re-load-the-whole-file {@code
 * load.sh} cron ({@code config/sentry-clickhouse/load.sh}): each batch is inserted exactly once as
 * it arrives, instead of re-scanning a growing {@code events.jsonl}. Events render with {@link
 * SentryEventJson} (column names match the {@code sentry.events} schema); the nested {@code
 * payload} object rides as a JSON string via {@code input_format_json_read_objects_as_strings=1}.
 *
 * <p><b>Durability contract (C1).</b> {@link #flush} returns normally only once ClickHouse has
 * accepted the batch — a 2xx from a synchronous HTTP INSERT means the part is committed. A non-2xx
 * or an I/O error throws and <b>retains</b> the buffered batch, so the ingest does not acknowledge
 * and the edge re-sends from its durable spool. Re-sends are harmless: {@code sentry.events} is a
 * {@code ReplacingMergeTree} keyed on {@code event_id}.
 *
 * <p>Thread-safe: many ingest request threads {@link #accept} concurrently under one lock
 * (mirroring {@link JsonlMetadataSink}); a flush sends every event accepted so far.
 */
public final class ClickHouseSink implements MetadataSink {

  private final HttpClient http;
  private final URI insertUri;
  private final String user;
  private final String password;
  private final Object lock = new Object();
  private final StringBuilder buffer = new StringBuilder(64 * 1024);

  /**
   * Build a sink with a default HTTP client.
   *
   * @param endpoint the ClickHouse base URL (e.g. {@code http://127.0.0.1:8123})
   * @param database target database (e.g. {@code sentry})
   * @param table target table (e.g. {@code events})
   * @param user ClickHouse user (empty ⇒ no auth header)
   * @param password ClickHouse password
   */
  public ClickHouseSink(
      String endpoint, String database, String table, String user, String password) {
    this(
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(),
        endpoint,
        database,
        table,
        user,
        password);
  }

  /** As above but with an injected {@link HttpClient} (tests point it at a stub server). */
  public ClickHouseSink(
      HttpClient http,
      String endpoint,
      String database,
      String table,
      String user,
      String password) {
    this.http = Objects.requireNonNull(http, "http");
    this.user = user == null ? "" : user;
    this.password = password == null ? "" : password;
    String insert =
        "INSERT INTO "
            + Objects.requireNonNull(database, "database")
            + "."
            + Objects.requireNonNull(table, "table")
            + " FORMAT JSONEachRow";
    String base = Objects.requireNonNull(endpoint, "endpoint").replaceAll("/+$", "");
    this.insertUri =
        URI.create(
            base
                + "/?query="
                + URLEncoder.encode(insert, StandardCharsets.UTF_8)
                + "&input_format_json_read_objects_as_strings=1");
  }

  @Override
  public void accept(SentryEvent event) {
    String line = SentryEventJson.toJson(event);
    synchronized (lock) {
      buffer.append(line).append('\n');
    }
  }

  @Override
  public void flush() {
    synchronized (lock) {
      if (buffer.length() == 0) {
        return; // nothing accepted since the last successful send
      }
      byte[] body = buffer.toString().getBytes(StandardCharsets.UTF_8);
      HttpRequest.Builder req =
          HttpRequest.newBuilder(insertUri)
              .timeout(Duration.ofSeconds(30))
              .POST(HttpRequest.BodyPublishers.ofByteArray(body));
      if (!user.isEmpty()) {
        req.header("X-ClickHouse-User", user).header("X-ClickHouse-Key", password);
      }
      HttpResponse<String> resp;
      try {
        resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
      } catch (IOException e) {
        throw new UncheckedIOException("clickhouse insert failed (batch retained for retry)", e);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new UncheckedIOException(
            "clickhouse insert interrupted (batch retained for retry)", new IOException(e));
      }
      if (resp.statusCode() / 100 != 2) {
        throw new UncheckedIOException(
            new IOException(
                "clickhouse insert HTTP "
                    + resp.statusCode()
                    + " (batch retained for retry): "
                    + brief(resp.body())));
      }
      buffer.setLength(0); // batch durable in ClickHouse — safe to drop
    }
  }

  @Override
  public void close() {
    try {
      flush();
    } finally {
      http.close();
    }
  }

  /** A short, log-safe slice of a ClickHouse error body. */
  private static String brief(String body) {
    if (body == null) {
      return "";
    }
    String s = body.strip();
    return s.length() > 200 ? s.substring(0, 200) + "…" : s;
  }
}
