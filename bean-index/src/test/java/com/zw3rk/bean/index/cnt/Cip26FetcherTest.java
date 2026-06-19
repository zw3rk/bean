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
package com.zw3rk.bean.index.cnt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** CIP-26 registry HTTPS fetch + parse, against a local stub server (no external network). Rules 4/8. */
final class Cip26FetcherTest {

  private static final String SUBJECT = "0a0a0a4245414e"; // a (fake) policy‖assetName subject

  private HttpServer server;
  private Cip26Fetcher fetcher;

  @BeforeEach
  void setUp() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        ex -> {
          boolean known = ex.getRequestURI().getPath().equals("/" + SUBJECT + ".json");
          byte[] body =
              known
                  ? ("{\"subject\":\"" + SUBJECT + "\",\"ticker\":{\"value\":\"BEAN\"},\"decimals\":{\"value\":6}}")
                      .getBytes(StandardCharsets.UTF_8)
                  : new byte[0];
          ex.sendResponseHeaders(known ? 200 : 404, known ? body.length : -1);
          try (OutputStream os = ex.getResponseBody()) {
            os.write(body);
          }
        });
    server.start();
    String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    fetcher = new Cip26Fetcher(HttpClient.newHttpClient(), base);
  }

  @AfterEach
  void tearDown() {
    server.stop(0);
  }

  @Test
  void fetchesAndParsesAnEntry() throws Exception {
    Cip26Entry entry = fetcher.fetch(SUBJECT).orElseThrow();
    assertEquals("BEAN", entry.ticker());
    assertEquals(6, entry.decimalsOpt().orElseThrow());
  }

  @Test
  void missingEntryIsEmpty() throws Exception {
    assertTrue(fetcher.fetch("deadbeef").isEmpty());
  }
}
