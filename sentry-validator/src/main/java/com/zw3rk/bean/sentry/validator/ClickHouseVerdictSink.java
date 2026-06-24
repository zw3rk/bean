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
package com.zw3rk.bean.sentry.validator;

import com.zw3rk.bean.sentry.validator.DryRunValidator.Verdict;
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
 * A {@link VerdictSink} that streams verdicts straight into ClickHouse over its HTTP interface — one
 * {@code INSERT … FORMAT JSONEachRow} per {@link #flush} (i.e. per validated batch) — the
 * near-real-time path that retires the re-load-the-whole-file {@code load.sh} cron for
 * tx_validation_result (ADR-0025 §5c). Rows render with {@link VerdictWriter#toJson} (column names
 * match the {@code sentry.tx_validation_result} schema).
 *
 * <p><b>Durability (mirrors sentry-ingest's {@code ClickHouseSink}).</b> {@link #flush} returns
 * normally only once ClickHouse 2xx's the batch; a non-2xx or I/O error throws and <b>retains</b> the
 * buffer so the next pass re-sends. Re-sends are harmless — {@code sentry.tx_validation_result} is a
 * {@code ReplacingMergeTree} keyed on {@code (network, tx_id, tip_hash)}.
 *
 * <p>Thread-safe: many threads {@link #write} concurrently under one lock; a flush sends everything
 * accepted so far.
 */
public final class ClickHouseVerdictSink implements VerdictSink {

  private final HttpClient http;
  private final URI insertUri;
  private final String user;
  private final String password;
  private final String validatorNodeId;
  private final Object lock = new Object();
  private final StringBuilder buffer = new StringBuilder(16 * 1024);

  public ClickHouseVerdictSink(
      String endpoint, String database, String table, String user, String password, String nodeId) {
    this(
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(),
        endpoint,
        database,
        table,
        user,
        password,
        nodeId);
  }

  /** As above with an injected {@link HttpClient} (tests point it at a stub server). */
  public ClickHouseVerdictSink(
      HttpClient http,
      String endpoint,
      String database,
      String table,
      String user,
      String password,
      String nodeId) {
    this.http = Objects.requireNonNull(http, "http");
    this.user = user == null ? "" : user;
    this.password = password == null ? "" : password;
    this.validatorNodeId = nodeId == null ? "" : nodeId;
    String insert =
        "INSERT INTO "
            + Objects.requireNonNull(database, "database")
            + "."
            + Objects.requireNonNull(table, "table")
            + " FORMAT JSONEachRow";
    String base = Objects.requireNonNull(endpoint, "endpoint").replaceAll("/+$", "");
    this.insertUri =
        URI.create(base + "/?query=" + URLEncoder.encode(insert, StandardCharsets.UTF_8));
  }

  @Override
  public void write(Verdict verdict) {
    String line = VerdictWriter.toJson(verdict, validatorNodeId);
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
        throw new UncheckedIOException("clickhouse verdict insert failed (batch retained)", e);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new UncheckedIOException(
            "clickhouse verdict insert interrupted (batch retained)", new IOException(e));
      }
      if (resp.statusCode() / 100 != 2) {
        throw new UncheckedIOException(
            new IOException(
                "clickhouse verdict insert HTTP "
                    + resp.statusCode()
                    + " (batch retained): "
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

  private static String brief(String body) {
    if (body == null) {
      return "";
    }
    String s = body.strip();
    return s.length() > 200 ? s.substring(0, 200) + "…" : s;
  }
}
