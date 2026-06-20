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
package com.zw3rk.bean.sentry.coordinator;

import java.nio.file.Path;
import java.util.Properties;

/**
 * Configuration for {@link CoordinatorServer}.
 *
 * @param host bind address (loopback; front with caddy for TLS)
 * @param port HTTP port
 * @param dataDir body-store root
 * @param authToken bearer (bloom/claim) + HMAC key (PUT capabilities); empty = open (dev)
 * @param publicUrl externally-reachable base for PUT URLs; empty ⇒ derive from the request Host
 * @param bloomM bloom bits
 * @param bloomK bloom hash functions
 * @param bloomRebuildIntervalMillis how often to rebuild the bloom from the store
 * @param putTtlSeconds PUT-capability lifetime
 * @param maxBodyBytes reject a claim/PUT body larger than this (DoS guard) → 413
 */
public record CoordinatorConfig(
    String host,
    int port,
    Path dataDir,
    String authToken,
    String publicUrl,
    int bloomM,
    int bloomK,
    long bloomRebuildIntervalMillis,
    long putTtlSeconds,
    long maxBodyBytes) {

  public static CoordinatorConfig fromProperties(Properties p) {
    return new CoordinatorConfig(
        p.getProperty("coordinator.host", "127.0.0.1"),
        (int) longProp(p, "coordinator.port", 8667),
        Path.of(p.getProperty("coordinator.data.dir", "sentry-coordinator-data")),
        p.getProperty("coordinator.auth.token", "").trim(),
        p.getProperty("coordinator.public.url", "").trim(),
        (int) longProp(p, "coordinator.bloom.m", 1 << 20),
        (int) longProp(p, "coordinator.bloom.k", 7),
        longProp(p, "coordinator.bloom.rebuild.interval.millis", 60_000),
        longProp(p, "coordinator.put.ttl.seconds", 90),
        longProp(p, "coordinator.max.body.bytes", 16L << 20));
  }

  private static long longProp(Properties p, String key, long dflt) {
    String v = p.getProperty(key);
    return v == null ? dflt : Long.parseLong(v.trim());
  }
}
