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

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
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
}
