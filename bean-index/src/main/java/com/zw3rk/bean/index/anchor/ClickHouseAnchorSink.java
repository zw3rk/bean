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
package com.zw3rk.bean.index.anchor;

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
 * A {@link MetadataAnchorSink} that streams archive rows straight into ClickHouse over its HTTP
 * interface — one {@code INSERT INTO <db>.metadata_anchor FORMAT JSONEachRow} per {@link #flush}
 * (mirrors the ingest's {@code ClickHouseSink}). Rows render via {@link
 * MetadataArchive.ArchiveRow#toJson()} (column names match the schema).
 *
 * <p>{@link #flush} returns normally only on a 2xx (a synchronous INSERT means the part is
 * committed); a non-2xx or I/O error throws and <b>retains</b> the batch for retry. Re-sends are
 * harmless: {@code sentry.metadata_anchor} is a {@code ReplacingMergeTree(updated_at)} keyed on
 * {@code (network, anchor_kind, subject_id, anchor_hash)}.
 */
public final class ClickHouseAnchorSink implements MetadataAnchorSink, AutoCloseable {

  private final HttpClient http;
  private final URI insertUri;
  private final String user;
  private final String password;
  private final Object lock = new Object();
  private final StringBuilder buffer = new StringBuilder(16 * 1024);

  /** Build a sink with a default HTTP client; {@code endpoint} is the ClickHouse base URL. */
  public ClickHouseAnchorSink(String endpoint, String database, String user, String password) {
    this(
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(),
        endpoint,
        database,
        user,
        password);
  }

  /** As above but with an injected {@link HttpClient} (tests point it at a stub server). */
  public ClickHouseAnchorSink(
      HttpClient http, String endpoint, String database, String user, String password) {
    this.http = Objects.requireNonNull(http, "http");
    this.user = user == null ? "" : user;
    this.password = password == null ? "" : password;
    String insert =
        "INSERT INTO "
            + Objects.requireNonNull(database, "database")
            + ".metadata_anchor"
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
  public void accept(MetadataArchive.ArchiveRow row) {
    String line = row.toJson();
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
        throw new UncheckedIOException("clickhouse anchor insert failed (batch retained)", e);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new UncheckedIOException(
            "clickhouse anchor insert interrupted (batch retained)", new IOException(e));
      }
      if (resp.statusCode() / 100 != 2) {
        throw new UncheckedIOException(
            new IOException(
                "clickhouse anchor insert HTTP " + resp.statusCode() + " (batch retained)"));
      }
      buffer.setLength(0); // batch durable — safe to drop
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
}
