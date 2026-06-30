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
package com.zw3rk.bean.index.http;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Step 3 pilot: the Helidon Níma transport serves a bean-index-style blocking route over <b>HTTP/2
 * (cleartext h2c)</b> with connection reuse. Proves the dependency, the API, the virtual-thread
 * blocking handler, and HTTP/2 negotiation before migrating the real query servers onto it.
 */
class HelidonHttpServerTest {

  @Test
  @Timeout(30)
  void servesBlockingRouteOverHttp2() throws Exception {
    HelidonHttpServer server = new HelidonHttpServer();
    int port =
        server.start(
            0,
            "127.0.0.1",
            req -> {
              String body =
                  "{\"method\":\""
                      + req.method()
                      + "\",\"path\":\""
                      + req.path()
                      + "\",\"name\":\""
                      + req.q("name").orElse("")
                      + "\"}";
              return new HelidonHttpServer.Reply(200, "application/json", body.getBytes(UTF_8));
            });
    try {
      HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).build();

      HttpResponse<String> r1 =
          client.send(
              HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/health?name=bean"))
                  .GET()
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(200, r1.statusCode());
      assertEquals(HttpClient.Version.HTTP_2, r1.version(), "should negotiate HTTP/2 (h2c upgrade)");
      assertTrue(r1.body().contains("\"path\":\"/health\""), r1.body());
      assertTrue(r1.body().contains("\"name\":\"bean\""), r1.body());

      // A second request reuses the HTTP/2 connection.
      HttpResponse<String> r2 =
          client.send(
              HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/tip"))
                  .GET()
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(200, r2.statusCode());
      assertEquals(HttpClient.Version.HTTP_2, r2.version());
      assertTrue(r2.body().contains("\"path\":\"/tip\""), r2.body());
    } finally {
      server.stop();
    }
  }
}
