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
 * Entry point for the quarantined {@link SentryValidator}. Like the enricher it layers a {@code
 * .properties} file (first arg) under {@code -Dsentry.<key>} overrides, fetches bodies from the
 * coordinator, and polls; {@code validator.interval.millis=0} makes a single pass (backfill).
 */
public final class ValidatorMain {

  private ValidatorMain() {}

  public static void main(String[] args) throws InterruptedException {
    Path configFile = Path.of(args.length > 0 ? args[0] : "config/sentry-validator.properties");
    Properties props = new Properties();
    if (Files.exists(configFile)) {
      try (var in = Files.newInputStream(configFile)) {
        props.load(in);
      } catch (IOException e) {
        throw new UncheckedIOException("reading " + configFile, e);
      }
    }
    String prefix = "sentry.";
    for (String name : System.getProperties().stringPropertyNames()) {
      if (name.startsWith(prefix) && name.length() > prefix.length()) {
        props.setProperty(name.substring(prefix.length()), System.getProperty(name));
      }
    }

    Path dataDir = Path.of(props.getProperty("validator.data.dir", "sentry-ingest-data"));
    Path outDir = Path.of(props.getProperty("validator.out.dir", "sentry-validated"));
    long interval = Long.parseLong(props.getProperty("validator.interval.millis", "30000").trim());
    String coordinatorUrl = props.getProperty("validator.coordinator.url", "").trim();
    if (coordinatorUrl.isEmpty()) {
      System.err.println("validator.coordinator.url is required (where block bodies are fetched)");
      return;
    }

    SentryValidator validator =
        new SentryValidator(dataDir, outDir, new HttpBodyFetcher(coordinatorUrl));
    System.err.printf(
        "⚖️  bean-sentry-validator: data=%s out=%s interval=%dms coordinator=%s%n",
        dataDir, outDir, interval, coordinatorUrl);

    if (interval <= 0) {
      System.err.printf("validated %d block(s); exiting (one-shot)%n", validator.validateOnce());
      return;
    }
    AtomicBoolean running = new AtomicBoolean(true);
    Runtime.getRuntime().addShutdownHook(new Thread(() -> running.set(false)));
    while (running.get()) {
      int n = validator.validateOnce();
      if (n > 0) {
        System.err.printf("validated %d new block(s) (total %d)%n", n, validator.validatedCount());
      }
      Thread.sleep(interval);
    }
  }
}
