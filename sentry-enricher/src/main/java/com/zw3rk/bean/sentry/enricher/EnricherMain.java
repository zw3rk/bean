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

import com.zw3rk.bean.sentry.body.HttpBodyFetcher;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Entry point for {@code bean-sentry-enricher}. Configuration layers an optional {@code
 * .properties} file (first arg, default {@code config/sentry-enricher.properties}) under {@code
 * -Dsentry.<key>=<value>} overrides. Polls the ingest's object store and writes enriched JSONL;
 * with {@code enricher.interval.millis=0} it makes a single pass and exits (handy for a
 * cron/backfill).
 */
public final class EnricherMain {

  private EnricherMain() {}

  public static void main(String[] args) throws InterruptedException {
    Path configFile = Path.of(args.length > 0 ? args[0] : "config/sentry-enricher.properties");
    Properties props = new Properties();
    if (Files.exists(configFile)) {
      try (var in = Files.newInputStream(configFile)) {
        props.load(in);
      } catch (IOException e) {
        throw new UncheckedIOException("reading " + configFile, e);
      }
    }
    overlaySystemProperties(props);

    EnricherConfig config = EnricherConfig.fromProperties(props);
    // GLOBAL_DEDUP (coordinator URL set) → fetch bodies from R2 via the coordinator; else the local
    // raw/ store. Both implement Enricher.
    Enricher enricher =
        config.coordinatorUrl().isEmpty()
            ? new ObjectStoreEnricher(config.dataDir(), config.outDir())
            : new CoordinatorEnricher(
                config.dataDir(),
                config.outDir(),
                new HttpBodyFetcher(config.coordinatorUrl()),
                config.fetchConcurrency(),
                java.time.Duration.ofMillis(config.fetchTimeoutMillis()));
    System.err.printf(
        "🧪 bean-sentry-enricher: data=%s out=%s interval=%dms source=%s%n",
        config.dataDir(),
        config.outDir(),
        config.intervalMillis(),
        config.coordinatorUrl().isEmpty() ? "local-raw" : "coordinator:" + config.coordinatorUrl());

    if (config.intervalMillis() <= 0) {
      int n = enricher.enrichOnce();
      System.err.printf("enriched %d object(s); exiting (one-shot)%n", n);
      return;
    }

    AtomicBoolean running = new AtomicBoolean(true);
    Runtime.getRuntime().addShutdownHook(new Thread(() -> running.set(false)));
    while (running.get()) {
      int n = enricher.enrichOnce();
      if (n > 0) {
        System.err.printf(
            "enriched %d new object(s) (total processed %d)%n", n, enricher.processedCount());
      }
      Thread.sleep(config.intervalMillis());
    }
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
}
