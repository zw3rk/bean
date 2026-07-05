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

import com.zw3rk.bean.index.analytics.JsonEachRowSinks.RowSink;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A {@link BackfillTarget} that re-folds into <b>shadow</b> ClickHouse tables and swaps them in
 * atomically with {@code EXCHANGE TABLES}.
 *
 * <p>For each live table {@code T} the target maintains a shadow {@code T__shadow}:
 *
 * <ul>
 *   <li>{@link #beginShadow()} — {@code DROP TABLE IF EXISTS T__shadow; CREATE TABLE T__shadow AS
 *       T} (ClickHouse's {@code CREATE … AS <existing>} clones the exact schema + engine, so the
 *       shadow is byte-compatible with live and stays empty until the fold writes it).
 *   <li>the fold writes rows via {@link #shadowRowSink()} using the <b>live</b> table names; the
 *       sink transparently redirects each to {@code __shadow}, so the projection code is unaware it
 *       is building a shadow and the live table receives no write.
 *   <li>{@link #commit()} — flush the shadow, then {@code EXCHANGE TABLES T AND T__shadow} (a
 *       single atomic swap; readers of {@code T} see either all-old or all-new, never half-built),
 *       then {@code DROP TABLE T__shadow} (now holding the old data).
 *   <li>{@link #abort()} — {@code DROP TABLE IF EXISTS T__shadow}; no {@code EXCHANGE} is issued,
 *       so live is exactly as it was.
 * </ul>
 *
 * <p>Because the sentry tables are {@code ReplacingMergeTree}, a full re-fold into the shadow is a
 * complete replacement — the swap makes the freshly-derived data authoritative in one step. The
 * swap is per-table; a multi-table backfill issues one {@code EXCHANGE} per table (each
 * individually atomic — the granularity ClickHouse offers — so no reader of a single table ever
 * sees it half-built).
 */
public final class ClickHouseTableTarget implements BackfillTarget {

  /** The suffix appended to a live table name to form its shadow. */
  public static final String SHADOW_SUFFIX = "__shadow";

  private static final int FLUSH_BYTES = 1024 * 1024;

  private enum State {
    NEW,
    SHADOW,
    COMMITTED,
    ABORTED
  }

  private final ClickHouseClient client;
  private final List<String> tables; // bare live table names
  private final ShadowSink sink = new ShadowSink();
  private State state = State.NEW;

  public ClickHouseTableTarget(ClickHouseClient client, List<String> tables) {
    this.client = Objects.requireNonNull(client, "client");
    this.tables = List.copyOf(Objects.requireNonNull(tables, "tables"));
    if (this.tables.isEmpty()) {
      throw new IllegalArgumentException("a ClickHouse backfill target needs at least one table");
    }
  }

  private String live(String table) {
    return client.database() + "." + table;
  }

  private String shadow(String table) {
    return client.database() + "." + table + SHADOW_SUFFIX;
  }

  @Override
  public void beginShadow() {
    sink.reset();
    for (String t : tables) {
      // Clear any stale shadow from a previous aborted run, then clone the live schema+engine.
      client.execute("DROP TABLE IF EXISTS " + shadow(t));
      client.execute("CREATE TABLE " + shadow(t) + " AS " + live(t));
    }
    state = State.SHADOW;
  }

  /**
   * The sink the fold writes into. It accepts <b>live</b> table names and redirects each row to the
   * corresponding {@code __shadow} table, so no write reaches live during the build.
   */
  public RowSink shadowRowSink() {
    return sink;
  }

  /** Force any buffered shadow rows to ClickHouse (also done implicitly by {@link #commit()}). */
  public void flushShadow() {
    sink.flushAll();
  }

  @Override
  public void commit() {
    if (state == State.COMMITTED) {
      return; // idempotent: a second commit must not swap the fresh data back out
    }
    if (state != State.SHADOW) {
      throw new IllegalStateException("commit requires an open shadow; state=" + state);
    }
    sink.flushAll();
    for (String t : tables) {
      // The atomic swap: after this, T holds the freshly-folded data and T__shadow holds the old.
      client.execute("EXCHANGE TABLES " + live(t) + " AND " + shadow(t));
      client.execute("DROP TABLE IF EXISTS " + shadow(t)); // drop the now-old data
    }
    state = State.COMMITTED;
  }

  @Override
  public void abort() {
    if (state == State.ABORTED || state == State.COMMITTED) {
      return; // idempotent; nothing to undo after a successful commit
    }
    sink.reset();
    for (String t : tables) {
      client.execute("DROP TABLE IF EXISTS " + shadow(t));
    }
    state = State.ABORTED;
  }

  /** Buffers shadow rows per table and POSTs them as {@code INSERT … FORMAT JSONEachRow}. */
  private final class ShadowSink implements RowSink {
    private final Map<String, StringBuilder> buffers = new HashMap<>();

    @Override
    public void accept(String table, String jsonLine) {
      StringBuilder b = buffers.computeIfAbsent(table, ignored -> new StringBuilder(64 * 1024));
      b.append(jsonLine).append('\n');
      if (b.length() >= FLUSH_BYTES) {
        flush(table, b);
      }
    }

    void flushAll() {
      buffers.forEach(this::flush);
    }

    void reset() {
      buffers.clear();
    }

    private void flush(String table, StringBuilder b) {
      if (b.length() == 0) {
        return;
      }
      client.insertJsonEachRow(table + SHADOW_SUFFIX, b);
      b.setLength(0);
    }

    @Override
    public void close() {
      flushAll();
    }
  }
}
