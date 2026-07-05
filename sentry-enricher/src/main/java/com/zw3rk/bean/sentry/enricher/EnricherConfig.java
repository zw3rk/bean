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
package com.zw3rk.bean.sentry.enricher;

import java.nio.file.Path;
import java.util.Properties;

/**
 * Configuration for {@code bean-sentry-enricher}. It reads the ingest's object store and writes
 * enriched JSONL alongside it.
 *
 * @param dataDir the ingest's data dir (contains {@code raw/block}/{@code raw/tx} locally, and the
 *     {@code events.cbor.log} the coordinator-backed enricher replays)
 * @param outDir where enriched output + the processed ledger are written
 * @param intervalMillis poll cadence; {@code 0} runs one pass and exits
 * @param coordinatorUrl when non-empty, fetch bodies from this coordinator's {@code GET /v1/bodies}
 *     (the GLOBAL_DEDUP profile, where bodies live in R2); empty ⇒ read the local {@code raw/}
 *     store
 * @param fetchConcurrency max in-flight coordinator body fetches (coordinator path only, #59)
 * @param fetchTimeoutMillis per-fetch wall-clock bound; a slower body is dropped+counted, retried
 */
public record EnricherConfig(
    Path dataDir,
    Path outDir,
    long intervalMillis,
    String coordinatorUrl,
    int fetchConcurrency,
    long fetchTimeoutMillis) {

  public static EnricherConfig fromProperties(Properties p) {
    return new EnricherConfig(
        Path.of(p.getProperty("enricher.data.dir", "sentry-ingest-data")),
        Path.of(p.getProperty("enricher.out.dir", "sentry-enriched")),
        longProp(p, "enricher.interval.millis", 5_000),
        p.getProperty("enricher.coordinator.url", "").trim(),
        (int) longProp(p, "enricher.fetch.concurrency", CoordinatorEnricher.DEFAULT_CONCURRENCY),
        longProp(
            p,
            "enricher.fetch.timeout.millis",
            CoordinatorEnricher.DEFAULT_FETCH_TIMEOUT.toMillis()));
  }

  private static long longProp(Properties p, String key, long dflt) {
    String v = p.getProperty(key);
    return v == null ? dflt : Long.parseLong(v.trim());
  }
}
