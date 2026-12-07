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
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * {@link MithrilCdnClient} against a <b>local</b> {@link HttpServer} serving a real (tiny,
 * synthetic) {@code .tar.zst} — the download-and-extract plumbing runs for real, with no live
 * network dependency in the automated suite. The URL template and chunk-padding logic were
 * additionally verified manually against the real mainnet CDN 2026-10-04 (MW4 report).
 */
final class MithrilCdnClientTest {

  @Test
  void urlForSubstitutesTheZeroPaddedChunkNumber() {
    assertEquals(
        "https://cdn.example/immutable/00042.tar.zst",
        MithrilCdnClient.urlFor(
            "https://cdn.example/immutable/{immutable_file_number}.tar.zst", 42));
    assertEquals(
        "https://cdn.example/immutable/09233.tar.zst",
        MithrilCdnClient.urlFor(
            "https://cdn.example/immutable/{immutable_file_number}.tar.zst", 9233));
  }

  @Test
  void urlForRejectsANegativeChunkNumber() {
    assertThrows(
        IllegalArgumentException.class,
        () -> MithrilCdnClient.urlFor("http://x/{immutable_file_number}", -1));
  }

  private static byte[] fixtureBytes() throws IOException {
    try (InputStream in =
        MithrilCdnClientTest.class.getResourceAsStream("/mithril/history/00042.tar.zst")) {
      return in.readAllBytes();
    }
  }

  @Test
  void fetchesAndExtractsARealTarZstOverHttp() throws Exception {
    byte[] fixture = fixtureBytes();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/immutable/00042.tar.zst",
        exchange -> {
          exchange.sendResponseHeaders(200, fixture.length);
          try (var os = exchange.getResponseBody()) {
            os.write(fixture);
          }
        });
    server.start();
    try {
      String template =
          "http://127.0.0.1:"
              + server.getAddress().getPort()
              + "/immutable/{immutable_file_number}.tar.zst";
      MithrilCdnClient client = new MithrilCdnClient(template);
      ImmutableFileReconstructor.Trio trio = client.fetch(42);
      assertArrayEquals("hello-chunk-bytes".getBytes(StandardCharsets.US_ASCII), trio.chunk());
      assertArrayEquals("hello-primary-bytes".getBytes(StandardCharsets.US_ASCII), trio.primary());
      assertArrayEquals(
          "hello-secondary-bytes".getBytes(StandardCharsets.US_ASCII), trio.secondary());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void fetchFailsClosedOnANon200Response() throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/immutable/00099.tar.zst",
        exchange -> {
          exchange.sendResponseHeaders(404, -1);
          exchange.close();
        });
    server.start();
    try {
      String template =
          "http://127.0.0.1:"
              + server.getAddress().getPort()
              + "/immutable/{immutable_file_number}.tar.zst";
      MithrilCdnClient client = new MithrilCdnClient(template);
      assertThrows(IOException.class, () -> client.fetch(99));
    } finally {
      server.stop(0);
    }
  }

  /** Names the status: without the status check, extracting the empty body also throws. */
  @Test
  void aNon200ResponseIsReportedAsItsHttpStatus() throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/immutable/00098.tar.zst",
        exchange -> {
          exchange.sendResponseHeaders(404, -1);
          exchange.close();
        });
    server.start();
    try {
      MithrilCdnClient client =
          new MithrilCdnClient(
              "http://127.0.0.1:"
                  + server.getAddress().getPort()
                  + "/immutable/{immutable_file_number}.tar.zst");
      IOException e = assertThrows(IOException.class, () -> client.fetch(98));
      assertTrue(e.getMessage().contains("HTTP 404"), e.getMessage());
    } finally {
      server.stop(0);
    }
  }

  // AD62 (-/regression): a scratch-directory failure after the 200 must close the body (and so
  // the connection): the server's write to the abandoned stream then fails.
  @Test
  void ad62ScratchDirFailureClosesTheResponseBody() throws Exception {
    java.util.concurrent.atomic.AtomicBoolean serverSawClose =
        new java.util.concurrent.atomic.AtomicBoolean();
    java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/immutable/00042.tar.zst",
        exchange -> {
          try {
            exchange.sendResponseHeaders(200, 0); // chunked
            try (var os = exchange.getResponseBody()) {
              byte[] block = new byte[1 << 20];
              for (int i = 0; i < 256; i++) {
                os.write(block);
                os.flush();
              }
            }
          } catch (IOException closed) {
            serverSawClose.set(true);
          } finally {
            done.countDown();
          }
        });
    server.start();
    try {
      String template =
          "http://127.0.0.1:"
              + server.getAddress().getPort()
              + "/immutable/{immutable_file_number}.tar.zst";
      MithrilCdnClient client = new MithrilCdnClient(template);
      client.scratchFactory =
          prefix -> {
            throw new IOException("no space for scratch");
          };
      assertThrows(IOException.class, () -> client.fetch(42));
      assertTrue(done.await(20, java.util.concurrent.TimeUnit.SECONDS));
      assertTrue(serverSawClose.get(), "the abandoned body was closed, not leaked");
    } finally {
      server.stop(0);
    }
  }
}
