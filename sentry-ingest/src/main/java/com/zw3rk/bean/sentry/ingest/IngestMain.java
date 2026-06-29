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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;

/**
 * Entry point for {@code bean-sentry-ingest}. Configuration layers an optional {@code .properties}
 * file (first arg, default {@code config/sentry-ingest.properties}) under any {@code
 * -Dsentry.<key>=<value>} override — so a quick run needs no file ({@code
 * -Dsentry.ingest.port=8666}). Wires the MVP sinks (local FS object store + JSONL metadata); swap
 * them for R2/ClickHouse behind the same interfaces without touching the server.
 */
public final class IngestMain {

  private IngestMain() {}

  public static void main(String[] args) throws InterruptedException {
    Path configFile = Path.of(args.length > 0 ? args[0] : "config/sentry-ingest.properties");
    Properties props = new Properties();
    if (Files.exists(configFile)) {
      try (var in = Files.newInputStream(configFile)) {
        props.load(in);
      } catch (IOException e) {
        throw new UncheckedIOException("reading " + configFile, e);
      }
    }
    overlaySystemProperties(props);

    IngestConfig config = IngestConfig.fromProperties(props);
    // Local feeds, always written: events.jsonl (human / load.sh backfill) and events.cbor.log
    // (machine-readable, replayed by downstream consumers like the fork-tracker). When
    // clickhouse.url is set, a ClickHouseSink additionally streams events straight into ClickHouse
    // on each batch — the continuous, near-real-time path that retires the load.sh re-load cron;
    // the local feeds then serve as the durable backfill / replay buffer.
    List<MetadataSink> sinks = new ArrayList<>();
    sinks.add(new JsonlMetadataSink(config.metadataFile()));
    sinks.add(new CborLogMetadataSink(config.eventLogFile()));
    String clickhouseUrl = props.getProperty("clickhouse.url", "").trim();
    if (!clickhouseUrl.isEmpty()) {
      sinks.add(
          new ClickHouseSink(
              clickhouseUrl,
              props.getProperty("clickhouse.database", "sentry"),
              props.getProperty("clickhouse.table", "events"),
              props.getProperty("clickhouse.user", ""),
              props.getProperty("clickhouse.password", "")));
    }
    // When chainhub.url (+chainhub.token) is set, a ChainHubPushSink best-effort PUSHES each
    // block_header_seen sighting into the live-chain streaming hub (ADR-0026 §B-v3) — the
    // sub-second latency path. It is fire-and-forget and swallows all errors, so it never blocks or
    // disturbs ingestion; the hub's periodic ClickHouse poll reconciles the true aggregate.
    String chainhubUrl = props.getProperty("chainhub.url", "").trim();
    String chainhubToken = props.getProperty("chainhub.token", "").trim();
    boolean chainhubOn = !chainhubUrl.isEmpty() && !chainhubToken.isEmpty();
    if (chainhubOn) {
      sinks.add(new ChainHubPushSink(chainhubUrl, chainhubToken));
      String coordinatorUrl = props.getProperty("coordinator.url", "").trim();
      if (!coordinatorUrl.isEmpty()) {
        String poolPairsUrl = props.getProperty("dex.minswap.v2.pool.pairs.url", "").trim();
        if (poolPairsUrl.isEmpty()) {
          sinks.add(new PendingDexOrderPushSink(coordinatorUrl, chainhubUrl, chainhubToken));
        } else {
          CachedMinswapV2PoolPairResolver minswapV2PoolPairResolver =
              new CachedMinswapV2PoolPairResolver(
                  poolPairsUrl,
                  durationMillis(props, "dex.minswap.v2.pool.pairs.refresh.millis", 60_000),
                  durationMillis(props, "dex.minswap.v2.pool.pairs.stale.millis", 300_000));
          minswapV2PoolPairResolver.start();
          sinks.add(
              new PendingDexOrderPushSink(
                  coordinatorUrl, chainhubUrl, chainhubToken, minswapV2PoolPairResolver));
        }
      }
    }
    MetadataSink metadata = new CompositeMetadataSink(sinks.toArray(new MetadataSink[0]));
    IngestServer server =
        new IngestServer(config, new LocalFsObjectStore(config.objectRoot()), metadata);
    CountDownLatch shutdown = new CountDownLatch(1);
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                () -> {
                  server.close();
                  shutdown.countDown();
                }));
    server.start();
    System.err.printf(
        "📥 bean-sentry-ingest up on %s:%d (data=%s, auth=%s, clickhouse=%s, chainhub=%s)%n",
        config.host(),
        server.port(),
        config.dataDir(),
        config.authToken().isEmpty() ? "open" : "bearer-token",
        clickhouseUrl.isEmpty() ? "off" : "on",
        chainhubOn ? "on" : "off");
    shutdown.await();
  }

  /**
   * Overlay {@code -Dsentry.<key>=<value>} onto {@code props} (stripping the {@code sentry.}
   * prefix).
   */
  private static void overlaySystemProperties(Properties props) {
    String prefix = "sentry.";
    for (String name : System.getProperties().stringPropertyNames()) {
      if (name.startsWith(prefix) && name.length() > prefix.length()) {
        props.setProperty(name.substring(prefix.length()), System.getProperty(name));
      }
    }
  }

  private static Duration durationMillis(Properties props, String key, long dflt) {
    String value = props.getProperty(key);
    return Duration.ofMillis(
        value == null || value.isBlank() ? dflt : Long.parseLong(value.trim()));
  }
}
