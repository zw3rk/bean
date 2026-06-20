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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Entry point for {@code bean-sentry-coordinator}. Layers an optional {@code .properties} file
 * (first arg, default {@code config/sentry-coordinator.properties}) under {@code
 * -Dsentry.<key>=<value>} overrides. Starts the HTTP server and a periodic bloom rebuild.
 */
public final class CoordinatorMain {

  private CoordinatorMain() {}

  public static void main(String[] args) throws InterruptedException {
    Path configFile = Path.of(args.length > 0 ? args[0] : "config/sentry-coordinator.properties");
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

    CoordinatorConfig config = CoordinatorConfig.fromProperties(props);
    BodyStore store = new LocalFsBodyStore(config.dataDir());
    KnownBloomCache blooms = new KnownBloomCache(store, config.bloomM(), config.bloomK());
    blooms.rebuild();
    CoordinatorServer server = new CoordinatorServer(config, store, blooms);
    server.start();

    Thread.ofVirtual()
        .name("coordinator-bloom-rebuild")
        .start(
            () -> {
              while (true) {
                try {
                  TimeUnit.MILLISECONDS.sleep(config.bloomRebuildIntervalMillis());
                  blooms.rebuild();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return;
                } catch (RuntimeException keepGoing) {
                  // a rebuild error must not kill the loop
                }
              }
            });

    System.err.printf(
        "🧭 bean-sentry-coordinator up on %s:%d (data=%s, auth=%s)%n",
        config.host(), server.port(), config.dataDir(), config.authToken().isEmpty() ? "open" : "token");
    new CountDownLatch(1).await(); // run until killed
  }
}
