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
package com.zw3rk.bean.sentry.event;

import java.util.List;

/**
 * One upload from an edge agent to {@code bean-sentry-ingest}: a sensor identity plus a run of
 * already-encoded event records and raw-object records drained from the spools (design §6.2,
 * §11.1). Carrying the verbatim spool bytes means the edge never re-encodes; the server decodes
 * each record with {@link SentryEventCodec}/{@link RawObject#fromCbor}.
 *
 * <p>The batch carries <em>no</em> sequence cursor: the ack is the edge's own concern (it advances
 * its spools only after a durable 200), and the server is made idempotent by per-event {@code
 * event_id} dedup + content-addressed raw objects — so a retried batch is harmless.
 *
 * <p><b>Note:</b> the {@code byte[]} elements of the record lists are referenced, not copied.
 *
 * @param schemaVersion wire schema version
 * @param sensorId the uploading sensor
 * @param sensorBootId the sensor's current boot id (gap detection)
 * @param eventRecords each is a {@link SentryEventCodec}-encoded {@link SentryEvent}
 * @param rawRecords each is a {@link RawObject#toCbor()} blob
 */
public record IngestBatch(
    int schemaVersion,
    String sensorId,
    String sensorBootId,
    List<byte[]> eventRecords,
    List<byte[]> rawRecords) {

  /** The current ingest-batch schema version. */
  public static final int SCHEMA_VERSION = 1;

  public int size() {
    return eventRecords.size() + rawRecords.size();
  }
}
