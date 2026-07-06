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
package com.zw3rk.bean.index.backfill;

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
 * A small, reusable ClickHouse HTTP client: the single seam the backfill infrastructure uses to
 * both <b>insert</b> rows and <b>execute DDL</b> (the pre-existing sinks — {@code
 * JsonEachRowSinks.ClickHouseSink}, {@code ClickHouseAnchorSink} — each hand-rolled the same POST
 * plumbing but only for INSERT; a shadow-table swap needs {@code CREATE}/{@code EXCHANGE}/{@code
 * DROP} too).
 *
 * <p>ClickHouse's HTTP interface runs any statement passed as the {@code ?query=} parameter, so a
 * DDL statement is just a body-less POST and an INSERT is the same URL with the rows as the body.
 * Every call is <b>2xx-or-throw</b> — a swap must never silently half-apply, so a non-success
 * status surfaces as an {@link UncheckedIOException}.
 */
public final class ClickHouseClient implements AutoCloseable {

  private final HttpClient http;
  private final String endpoint;
  private final String database;
  private final String user;
  private final String password;

  /** Build a client with a default HTTP client; {@code endpoint} is the ClickHouse base URL. */
  public ClickHouseClient(String endpoint, String database, String user, String password) {
    this(
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(),
        endpoint,
        database,
        user,
        password);
  }

  /** As above but with an injected {@link HttpClient} (tests point it at a stub server). */
  public ClickHouseClient(
      HttpClient http, String endpoint, String database, String user, String password) {
    this.http = Objects.requireNonNull(http, "http");
    this.endpoint = Objects.requireNonNull(endpoint, "endpoint").replaceAll("/+$", "");
    this.database = Objects.requireNonNull(database, "database");
    this.user = user == null ? "" : user;
    this.password = password == null ? "" : password;
  }

  /**
   * The default database qualifier ({@code sentry}) targets resolve unqualified table names
   * against.
   */
  public String database() {
    return database;
  }

  /** Execute an arbitrary statement (DDL, {@code EXCHANGE TABLES}, …); body-less. 2xx-or-throw. */
  public void execute(String sql) {
    post(uri(sql), HttpRequest.BodyPublishers.noBody(), "execute [" + sql + "]");
  }

  /**
   * Run a read query ({@code SELECT … FORMAT …}) and return the response body verbatim; body-less
   * POST. 2xx-or-throw — a non-success surfaces rather than yielding a partial/empty read.
   */
  public String query(String sql) {
    return post(uri(sql), HttpRequest.BodyPublishers.noBody(), "query [" + sql + "]");
  }

  /**
   * Insert {@code body} (newline-delimited JSON objects) into {@code <database>.<table>} as {@code
   * FORMAT JSONEachRow}. {@code table} may already be qualified ({@code db.name}) or bare
   * (qualified with {@link #database()}).
   */
  public void insertJsonEachRow(String table, CharSequence body) {
    String target = table.indexOf('.') >= 0 ? table : database + "." + table;
    String sql = "INSERT INTO " + target + " FORMAT JSONEachRow";
    post(
        insertUri(sql),
        HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8),
        "insert into " + target);
  }

  private URI uri(String sql) {
    return URI.create(endpoint + "/?query=" + URLEncoder.encode(sql, StandardCharsets.UTF_8));
  }

  private URI insertUri(String sql) {
    return URI.create(
        endpoint
            + "/?query="
            + URLEncoder.encode(sql, StandardCharsets.UTF_8)
            + "&input_format_json_read_objects_as_strings=1");
  }

  private String post(URI uri, HttpRequest.BodyPublisher body, String what) {
    HttpRequest.Builder req =
        HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(60)).POST(body);
    if (!user.isEmpty()) {
      req.header("X-ClickHouse-User", user).header("X-ClickHouse-Key", password);
    }
    HttpResponse<String> resp;
    try {
      resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
    } catch (IOException e) {
      throw new UncheckedIOException("clickhouse " + what + " failed", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new UncheckedIOException("clickhouse " + what + " interrupted", new IOException(e));
    }
    if (resp.statusCode() / 100 != 2) {
      throw new UncheckedIOException(
          new IOException(
              "clickhouse " + what + " HTTP " + resp.statusCode() + ": " + resp.body()));
    }
    return resp.body();
  }

  @Override
  public void close() {
    http.close();
  }
}
