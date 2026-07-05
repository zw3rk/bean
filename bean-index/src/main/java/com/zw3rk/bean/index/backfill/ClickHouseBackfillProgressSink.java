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

/**
 * Publishes {@link BackfillProgress} into {@code sentry.backfill_progress} (a {@code
 * ReplacingMergeTree(updated_at)} keyed on {@code (job, network)}, so each publish upserts the row;
 * query the current status with {@code SELECT … FROM sentry.backfill_progress FINAL}).
 *
 * <p>Progress is telemetry, not the fold's correctness path, so a publish is <b>best-effort</b>: a
 * transient ClickHouse error is swallowed (logged) rather than thrown, so a blip in the status feed
 * can never abort or corrupt the backfill itself.
 */
public final class ClickHouseBackfillProgressSink implements BackfillProgressSink, AutoCloseable {

  /**
   * The status table (unqualified; the client qualifies it with its database, e.g. {@code sentry}).
   */
  public static final String TABLE = "backfill_progress";

  private final ClickHouseClient client;
  private final boolean ownsClient;

  /** Publish through {@code client}; the caller owns the client's lifecycle. */
  public ClickHouseBackfillProgressSink(ClickHouseClient client) {
    this(client, false);
  }

  private ClickHouseBackfillProgressSink(ClickHouseClient client, boolean ownsClient) {
    this.client = client;
    this.ownsClient = ownsClient;
  }

  /** Build from connection parameters; the returned sink owns and closes its own client. */
  public static ClickHouseBackfillProgressSink connect(
      String endpoint, String database, String user, String password) {
    return new ClickHouseBackfillProgressSink(
        new ClickHouseClient(endpoint, database, user, password), true);
  }

  @Override
  public void publish(BackfillProgress progress) {
    try {
      client.insertJsonEachRow(TABLE, progress.toJson() + "\n");
    } catch (RuntimeException e) {
      // Best-effort telemetry: never let a status blip derail the fold.
      System.err.println("[backfill] progress publish failed (ignored): " + e.getMessage());
    }
  }

  @Override
  public void close() {
    if (ownsClient) {
      client.close();
    }
  }
}
