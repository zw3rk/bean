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
    // Write both feeds: events.jsonl (human / direct ClickHouse load) and events.cbor.log
    // (machine-readable, replayed by downstream consumers like the fork-tracker).
    MetadataSink metadata =
        new CompositeMetadataSink(
            new JsonlMetadataSink(config.metadataFile()),
            new CborLogMetadataSink(config.eventLogFile()));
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
        "📥 bean-sentry-ingest up on %s:%d (data=%s, auth=%s)%n",
        config.host(),
        server.port(),
        config.dataDir(),
        config.authToken().isEmpty() ? "open" : "bearer-token");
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
}
