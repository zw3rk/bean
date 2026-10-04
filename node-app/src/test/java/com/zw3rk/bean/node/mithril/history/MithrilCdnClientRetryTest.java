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
package com.zw3rk.bean.node.mithril.history;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import com.zw3rk.bean.node.mithril.MithrilArchive;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * S2c: {@link MithrilCdnClient} retries a transient 5xx with backoff (bounded), and never retries a
 * 4xx. Runs against a local {@link HttpServer}.
 */
final class MithrilCdnClientRetryTest {

  private static MithrilCdnClient clientFor(HttpServer server) {
    String template =
        "http://127.0.0.1:"
            + server.getAddress().getPort()
            + "/immutable/{immutable_file_number}.tar.zst";
    return new MithrilCdnClient(
        template, MithrilArchive.ExtractLimits.defaults(), Duration.ofMillis(1));
  }

  private static byte[] fixtureBytes() throws IOException {
    try (InputStream in =
        MithrilCdnClientRetryTest.class.getResourceAsStream("/mithril/history/00042.tar.zst")) {
      return in.readAllBytes();
    }
  }

  @Test
  void aTransient503IsRetriedAndThenSucceeds() throws Exception {
    byte[] fixture = fixtureBytes();
    AtomicInteger hits = new AtomicInteger();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/immutable/00042.tar.zst",
        exchange -> {
          if (hits.incrementAndGet() <= 2) {
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
            return;
          }
          exchange.sendResponseHeaders(200, fixture.length);
          try (var os = exchange.getResponseBody()) {
            os.write(fixture);
          }
        });
    server.start();
    try {
      ImmutableFileReconstructor.Trio trio = clientFor(server).fetch(42);
      assertArrayEquals("hello-chunk-bytes".getBytes(StandardCharsets.US_ASCII), trio.chunk());
      assertEquals(3, hits.get());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void aPersistent500GivesUpAfterABoundedNumberOfAttempts() throws Exception {
    AtomicInteger hits = new AtomicInteger();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/immutable/00007.tar.zst",
        exchange -> {
          hits.incrementAndGet();
          exchange.sendResponseHeaders(500, -1);
          exchange.close();
        });
    server.start();
    try {
      IOException e = assertThrows(IOException.class, () -> clientFor(server).fetch(7));
      assertTrue(e.getMessage().contains("HTTP 500"), e.getMessage());
      assertEquals(3, hits.get());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void a404IsNeverRetried() throws Exception {
    AtomicInteger hits = new AtomicInteger();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/immutable/00009.tar.zst",
        exchange -> {
          hits.incrementAndGet();
          exchange.sendResponseHeaders(404, -1);
          exchange.close();
        });
    server.start();
    try {
      assertThrows(IOException.class, () -> clientFor(server).fetch(9));
      assertEquals(1, hits.get());
    } finally {
      server.stop(0);
    }
  }
}
