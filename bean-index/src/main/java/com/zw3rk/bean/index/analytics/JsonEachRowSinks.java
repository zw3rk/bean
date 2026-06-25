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
package com.zw3rk.bean.index.analytics;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** Minimal sinks for table-specific ClickHouse JSONEachRow output. */
public final class JsonEachRowSinks {

  private JsonEachRowSinks() {}

  public interface RowSink extends AutoCloseable {
    void accept(String table, String jsonLine);

    @Override
    void close();
  }

  /** Writes {@code <table>.jsonl} atomically by first writing {@code <table>.jsonl.tmp}. */
  public static final class DirectorySink implements RowSink {
    private final Path dir;
    private final Map<String, BufferedWriter> writers = new HashMap<>();
    private final Map<String, Path> temps = new HashMap<>();

    public DirectorySink(Path dir) {
      this.dir = Objects.requireNonNull(dir, "dir");
      try {
        Files.createDirectories(dir);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    @Override
    public void accept(String table, String jsonLine) {
      try {
        BufferedWriter w = writer(table);
        w.write(jsonLine);
        w.newLine();
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    private BufferedWriter writer(String table) throws IOException {
      BufferedWriter existing = writers.get(table);
      if (existing != null) {
        return existing;
      }
      Path tmp = dir.resolve(table + ".jsonl.tmp");
      BufferedWriter created = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8);
      writers.put(table, created);
      temps.put(table, tmp);
      return created;
    }

    @Override
    public void close() {
      UncheckedIOException failure = null;
      for (Map.Entry<String, BufferedWriter> e : writers.entrySet()) {
        try {
          e.getValue().close();
          Files.move(
              temps.get(e.getKey()),
              dir.resolve(e.getKey() + ".jsonl"),
              StandardCopyOption.REPLACE_EXISTING,
              StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException x) {
          failure = new UncheckedIOException(x);
        }
      }
      if (failure != null) {
        throw failure;
      }
    }
  }

  /** Appends batches to ClickHouse. Use only when the target table's replay semantics are explicit. */
  public static final class ClickHouseSink implements RowSink {
    private static final int FLUSH_BYTES = 1024 * 1024;

    private final HttpClient http;
    private final String endpoint;
    private final String database;
    private final String user;
    private final String password;
    private final Map<String, StringBuilder> buffers = new HashMap<>();

    public ClickHouseSink(String endpoint, String database, String user, String password) {
      this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
      this.endpoint = Objects.requireNonNull(endpoint, "endpoint").replaceAll("/+$", "");
      this.database = Objects.requireNonNull(database, "database");
      this.user = user == null ? "" : user;
      this.password = password == null ? "" : password;
    }

    @Override
    public void accept(String table, String jsonLine) {
      StringBuilder b = buffers.computeIfAbsent(table, ignored -> new StringBuilder(64 * 1024));
      b.append(jsonLine).append('\n');
      if (b.length() >= FLUSH_BYTES) {
        flush(table, b);
      }
    }

    private void flush(String table, StringBuilder b) {
      if (b.length() == 0) {
        return;
      }
      String sql = "INSERT INTO " + database + "." + table + " FORMAT JSONEachRow";
      URI uri =
          URI.create(
              endpoint
                  + "/?query="
                  + URLEncoder.encode(sql, StandardCharsets.UTF_8)
                  + "&input_format_json_read_objects_as_strings=1");
      HttpRequest.Builder req =
          HttpRequest.newBuilder(uri)
              .timeout(Duration.ofSeconds(60))
              .POST(HttpRequest.BodyPublishers.ofString(b.toString(), StandardCharsets.UTF_8));
      if (!user.isEmpty()) {
        req.header("X-ClickHouse-User", user).header("X-ClickHouse-Key", password);
      }
      HttpResponse<String> resp;
      try {
        resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
      } catch (IOException e) {
        throw new UncheckedIOException("clickhouse insert failed for " + table, e);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new UncheckedIOException(
            "clickhouse insert interrupted for " + table, new IOException(e));
      }
      if (resp.statusCode() / 100 != 2) {
        throw new UncheckedIOException(
            new IOException(
                "clickhouse insert into "
                    + table
                    + " HTTP "
                    + resp.statusCode()
                    + ": "
                    + resp.body()));
      }
      b.setLength(0);
    }

    @Override
    public void close() {
      try {
        buffers.forEach(this::flush);
      } finally {
        http.close();
      }
    }
  }
}
