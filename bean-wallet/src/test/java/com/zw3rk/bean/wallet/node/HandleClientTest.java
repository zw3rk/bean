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
package com.zw3rk.bean.wallet.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** The wallet resolves a $handle recipient to an address via bean-index's HTTP API (rules 4/8). */
final class HandleClientTest {

  private static final String ADDR =
      "addr1xynkw7pdxyptaynul697270yhlh2cy86ch2nsvfyl2hr8vegujk243yymays4ekkc5krktnz7fva5dtyh7vtxvallcwsd5k00x";

  /** A stub bean-index: /handle/$cardano → the address; everything else → 404. */
  private static HttpServer stubIndex() throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/handle/",
        ex -> {
          boolean cardano = ex.getRequestURI().getPath().contains("cardano");
          byte[] body =
              cardano
                  ? ("{\"handle\":\"$cardano\",\"address\":\"" + ADDR + "\"}")
                      .getBytes(StandardCharsets.UTF_8)
                  : "{\"error\":\"handle not found\"}".getBytes(StandardCharsets.UTF_8);
          ex.sendResponseHeaders(cardano ? 200 : 404, body.length);
          try (var os = ex.getResponseBody()) {
            os.write(body);
          }
        });
    server.start();
    return server;
  }

  @Test
  void resolvesAndPassesThrough() throws Exception {
    HttpServer server = stubIndex();
    try {
      HandleClient client = new HandleClient("http://127.0.0.1:" + server.getAddress().getPort());

      assertEquals(ADDR, client.resolve("$cardano").orElseThrow(), "$handle → address");
      assertTrue(client.resolve("$nobody").isEmpty(), "unregistered → empty");

      // addressOf: resolves a $handle, passes a plain address through untouched (no HTTP).
      assertEquals(ADDR, client.addressOf("$cardano"));
      assertEquals("addr1qxyz", client.addressOf("addr1qxyz"));
      assertThrows(IllegalArgumentException.class, () -> client.addressOf("$nobody"));
    } finally {
      server.stop(0);
    }
  }
}
