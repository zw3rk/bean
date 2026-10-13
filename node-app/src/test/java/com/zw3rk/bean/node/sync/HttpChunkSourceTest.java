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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The HTTP chunk mirror source (M8-net #29): fetches {@code NNNNN.chunk} over HTTP, in parallel.
 */
final class HttpChunkSourceTest {

  private HttpServer server;
  private String base;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/immutable/",
        ex -> {
          String name = ex.getRequestURI().getPath().substring("/immutable/".length());
          if (name.equals("00000.chunk")) {
            byte[] body = "CHUNK-ZERO-BYTES".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
          } else {
            ex.sendResponseHeaders(404, -1); // a missing chunk must fail, not corrupt
          }
          ex.close();
        });
    server.start();
    base = "http://127.0.0.1:" + server.getAddress().getPort() + "/immutable";
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  @Test
  void fetchesAChunkOverHttp() {
    HttpChunkSource src = new HttpChunkSource(base, 1, 5);
    assertEquals(1, src.chunkCount());
    assertArrayEquals(
        "CHUNK-ZERO-BYTES".getBytes(StandardCharsets.UTF_8),
        src.fetchChunk(0),
        "the mirror's 00000.chunk bytes");
  }

  @Test
  void aMissingChunkFailsLoudly() {
    HttpChunkSource src = new HttpChunkSource(base, 2, 5);
    assertThrows(
        UncheckedIOException.class, () -> src.fetchChunk(1), "404 must surface, not corrupt");
  }

  /**
   * N23: a non-200 body must not be drained without bound. No Haskell rule: bean-only tooling (the
   * node never fetches chunks over HTTP). A mirror answering 500 and streaming 128 MiB must be cut
   * off after the status line is seen, not read to the end.
   */
  @Test
  void aNon200BodyIsNotDrained() throws Exception {
    final long total = 128L << 20;
    AtomicLong written = new AtomicLong();
    CountDownLatch done = new CountDownLatch(1);
    server.createContext(
        "/endless/",
        ex -> {
          try {
            ex.sendResponseHeaders(500, 0); // chunked, length unknown
            OutputStream out = ex.getResponseBody();
            byte[] block = new byte[64 * 1024];
            while (written.get() < total) {
              out.write(block);
              written.addAndGet(block.length);
            }
          } catch (IOException peerClosed) {
            // the client hung up: expected once it stops reading
          } finally {
            done.countDown();
            ex.close();
          }
        });
    HttpChunkSource src =
        new HttpChunkSource("http://127.0.0.1:" + server.getAddress().getPort() + "/endless", 1, 5);
    assertThrows(UncheckedIOException.class, () -> src.fetchChunk(0));
    assertTrue(done.await(30, TimeUnit.SECONDS), "the server stopped writing");
    assertTrue(
        written.get() < total / 2,
        "the client stopped reading near the status line, server wrote " + written.get());
  }

  /**
   * Q27: a 200 whose Content-Length is over the cap is refused, and its body is released. No
   * Haskell rule: bean-only tooling. After the refusal the client must hang up, so the mirror's
   * next writes fail; before the fix the connection stayed held and the mirror's writer simply
   * blocked.
   */
  @Test
  void anOverCapResponseReleasesItsConnection() throws Exception {
    CountDownLatch hungUp = new CountDownLatch(1);
    server.createContext(
        "/huge/",
        ex -> {
          try {
            ex.sendResponseHeaders(200, 300L << 20); // above the 256 MiB cap
            OutputStream out = ex.getResponseBody();
            byte[] block = new byte[64 * 1024];
            for (long sent = 0; sent < (300L << 20); sent += block.length) {
              out.write(block);
            }
          } catch (IOException peerClosed) {
            hungUp.countDown();
          } finally {
            ex.close();
          }
        });
    HttpChunkSource src =
        new HttpChunkSource("http://127.0.0.1:" + server.getAddress().getPort() + "/huge", 1, 5);
    assertThrows(UncheckedIOException.class, () -> src.fetchChunk(0));
    assertTrue(hungUp.await(10, TimeUnit.SECONDS), "the client released the connection");
  }

  /**
   * Q23: a 200 whose body stalls after the headers must fail within the idle deadline. No Haskell
   * rule: bean-only tooling. The request timeout does not cover the body read, so before the fix
   * the fetch blocked until the mirror gave up.
   */
  @Test
  void aStalledBodyFailsWithinTheIdleDeadline() {
    CountDownLatch release = new CountDownLatch(1);
    server.createContext(
        "/stall/",
        ex -> {
          try {
            ex.sendResponseHeaders(200, 1000);
            OutputStream out = ex.getResponseBody();
            out.write(new byte[10]);
            out.flush();
            release.await(); // then send nothing more
          } catch (IOException | InterruptedException ignored) {
            // client hung up
          } finally {
            ex.close();
          }
        });
    HttpChunkSource src =
        new HttpChunkSource(
            "http://127.0.0.1:" + server.getAddress().getPort() + "/stall",
            1,
            5,
            java.time.Duration.ofMillis(500));
    try {
      org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
          java.time.Duration.ofSeconds(15),
          () -> assertThrows(UncheckedIOException.class, () -> src.fetchChunk(0)));
    } finally {
      release.countDown();
    }
  }

  /** Q23 neighbour: a slow body that keeps making progress is not cut off. */
  @Test
  void aSlowButProgressingBodyIsKept() throws Exception {
    server.createContext(
        "/slow/",
        ex -> {
          try {
            ex.sendResponseHeaders(200, 6);
            OutputStream out = ex.getResponseBody();
            for (int i = 0; i < 6; i++) {
              out.write('a');
              out.flush();
              Thread.sleep(200);
            }
          } catch (IOException | InterruptedException ignored) {
            // client hung up
          } finally {
            ex.close();
          }
        });
    HttpChunkSource src =
        new HttpChunkSource(
            "http://127.0.0.1:" + server.getAddress().getPort() + "/slow",
            1,
            5,
            java.time.Duration.ofMillis(1000));
    assertArrayEquals("aaaaaa".getBytes(StandardCharsets.UTF_8), src.fetchChunk(0));
  }
}
