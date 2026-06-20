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
package com.zw3rk.bean.sentry.agent;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;

/**
 * Entry point for the bean-sentry edge agent. Configuration is layered: an optional {@code
 * .properties} file (path as the first argument, default {@code config/sentry.properties}), then
 * any {@code -Dsentry.<key>=<value>} system property overlaid on top (so a quick run needs no file:
 * {@code -Dsentry.peers=relay:3001 -Dsentry.network=preview}). The default uploader writes captured
 * events to {@code <out.dir>/events.jsonl} and raw tx/block CBOR under {@code <out.dir>/raw/}.
 */
public final class SentryMain {

  private SentryMain() {}

  public static void main(String[] args) throws InterruptedException {
    Path configFile = Path.of(args.length > 0 ? args[0] : "config/sentry.properties");
    Properties props = new Properties();
    if (Files.exists(configFile)) {
      try (var in = Files.newInputStream(configFile)) {
        props.load(in);
      } catch (IOException e) {
        throw new UncheckedIOException("reading " + configFile, e);
      }
    }
    overlaySystemProperties(props);

    SentryConfig config = SentryConfig.fromProperties(props);
    if (config.networks().stream().allMatch(u -> u.peers().isEmpty())) {
      System.err.println(
          "bean-sentry: no peers configured. Set 'peers=host:port' (or 'networks=a,b' with"
              + " '<net>.peers=…' for multi-network) in "
              + configFile
              + " or pass -Dsentry.peers=host:port. See config/sentry.properties.example.");
      return;
    }

    EventUploader uploader =
        config.collectorUrl().isEmpty()
            ? new LocalDirUploader(config.outDir())
            : new HttpEventUploader(
                config.collectorUrl(),
                config.collectorToken(),
                config.collectorMaxBatchBytes(),
                java.time.Duration.ofMillis(config.connectTimeoutMillis()),
                java.time.Duration.ofSeconds(30));
    SentryAgent agent = new SentryAgent(config, uploader);
    CountDownLatch shutdown = new CountDownLatch(1);
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                () -> {
                  agent.stop();
                  shutdown.countDown();
                }));
    agent.start();
    shutdown.await(); // block until SIGINT/SIGTERM triggers the shutdown hook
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
