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

import java.nio.file.Path;
import java.util.Properties;

/**
 * Configuration for {@code bean-sentry-ingest} (.properties; no YAML dep). Defaults bind loopback —
 * the production deployment puts caddy/nginx in front for TLS + mTLS and proxies to {@code
 * 127.0.0.1:port} (design §2). An optional bearer token gives a simple shared-secret check when no
 * reverse-proxy mTLS is in play (e.g. local testing).
 *
 * @param host bind address (default {@code 127.0.0.1})
 * @param port listen port
 * @param dataDir root for the object store ({@code raw/}) and metadata ({@code events.jsonl})
 * @param maxBodyBytes reject a request body larger than this (a DoS guard)
 * @param authToken if non-empty, require {@code Authorization: Bearer <token>}
 * @param dedupSize bounded LRU size for {@code event_id} dedup
 */
public record IngestConfig(
    String host, int port, Path dataDir, long maxBodyBytes, String authToken, int dedupSize) {

  public static IngestConfig fromProperties(Properties p) {
    return new IngestConfig(
        p.getProperty("ingest.host", "127.0.0.1"),
        (int) longProp(p, "ingest.port", 8666),
        Path.of(p.getProperty("ingest.data.dir", "sentry-ingest-data")),
        longProp(p, "ingest.max.body.bytes", 64L << 20),
        p.getProperty("ingest.auth.token", ""),
        (int) longProp(p, "ingest.dedup.size", 1_000_000));
  }

  /** The object-store root ({@code <dataDir>/raw}). */
  public Path objectRoot() {
    return dataDir.resolve("raw");
  }

  /** The human-readable metadata file ({@code <dataDir>/events.jsonl}). */
  public Path metadataFile() {
    return dataDir.resolve("events.jsonl");
  }

  /**
   * The machine-readable event feed ({@code <dataDir>/events.cbor.log}) for downstream consumers.
   */
  public Path eventLogFile() {
    return dataDir.resolve("events.cbor.log");
  }

  private static long longProp(Properties p, String key, long dflt) {
    String v = p.getProperty(key);
    return v == null ? dflt : Long.parseLong(v.trim());
  }
}
