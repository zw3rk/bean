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

  /** #35: a POST round-trips the body and a request header (UtxoRPC's Content-Type negotiation). */
  @Test
  @Timeout(30)
  void postRoundTripsBodyAndHeader() throws Exception {
    HelidonHttpServer server = new HelidonHttpServer();
    int port =
        server.start(
            0,
            "127.0.0.1",
            req -> {
              String ct = req.header("Content-Type").orElse("none");
              String echo = new String(req.body(), UTF_8);
              return new HelidonHttpServer.Reply(
                  200,
                  "application/json",
                  ("{\"ct\":\"" + ct + "\",\"body\":\"" + echo + "\"}").getBytes(UTF_8));
            });
    try {
      HttpResponse<String> r =
          HttpClient.newHttpClient()
              .send(
                  HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/submit"))
                      .header("Content-Type", "application/proto")
                      .POST(HttpRequest.BodyPublishers.ofString("hello-tx"))
                      .build(),
                  HttpResponse.BodyHandlers.ofString());
      assertEquals(200, r.statusCode());
      assertTrue(r.body().contains("\"ct\":\"application/proto\""), r.body());
      assertTrue(r.body().contains("\"body\":\"hello-tx\""), r.body());
    } finally {
      server.stop();
    }
  }

  /** #34: an uncaught Route exception is mapped to the configured Reply (status + JSON), not 500/text. */
  @Test
  @Timeout(30)
  void routeExceptionMapsToConfiguredReply() throws Exception {
    HelidonHttpServer server = new HelidonHttpServer();
    int port =
        server.start(
            0,
            "127.0.0.1",
            req -> {
              throw new IllegalArgumentException("bad input");
            },
            t ->
                t instanceof IllegalArgumentException
                    ? new HelidonHttpServer.Reply(
                        400, "application/json", ("{\"error\":\"" + t.getMessage() + "\"}").getBytes(UTF_8))
                    : new HelidonHttpServer.Reply(500, "application/json", "{}".getBytes(UTF_8)));
    try {
      HttpResponse<String> r =
          HttpClient.newHttpClient()
              .send(
                  HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/x")).GET().build(),
                  HttpResponse.BodyHandlers.ofString());
      // Without the mapper this would be Helidon's default 500 text/plain "bad input".
      assertEquals(400, r.statusCode());
      assertEquals(
          "application/json",
          r.headers().firstValue("content-type").orElse(""),
          "error must keep the JSON contract, not Helidon's text/plain default");
      assertTrue(r.body().contains("\"error\":\"bad input\""), r.body());
    } finally {
      server.stop();
    }
  }

  /** #34: the default error backstop is a JSON 500, not Helidon's text/plain page. */
  @Test
  @Timeout(30)
  void defaultBackstopIsJson500() throws Exception {
    HelidonHttpServer server = new HelidonHttpServer();
    int port =
        server.start(
            0,
            "127.0.0.1",
            req -> {
              throw new RuntimeException("boom");
            });
    try {
      HttpResponse<String> r =
          HttpClient.newHttpClient()
              .send(
                  HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/x")).GET().build(),
                  HttpResponse.BodyHandlers.ofString());
      assertEquals(500, r.statusCode());
      assertEquals("application/json", r.headers().firstValue("content-type").orElse(""));
      assertTrue(r.body().contains("\"error\""), r.body());
    } finally {
      server.stop();
    }
  }

  /** #36: a body over the cap is rejected and the server keeps serving (no OOM). */
  @Test
  @Timeout(60)
  void oversizedBodyIsRejectedAndServerSurvives() throws Exception {
    HelidonHttpServer server = new HelidonHttpServer();
    int port =
        server.start(
            0,
            "127.0.0.1",
            req -> new HelidonHttpServer.Reply(200, "application/json", "{\"ok\":true}".getBytes(UTF_8)));
    try {
      HttpClient client = HttpClient.newHttpClient();
      byte[] huge = new byte[(int) (HelidonHttpServer.DEFAULT_MAX_PAYLOAD_BYTES + (1 << 20))]; // +1 MiB
      int status;
      try {
        status =
            client
                .send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/submit"))
                        .POST(HttpRequest.BodyPublishers.ofByteArray(huge))
                        .build(),
                    HttpResponse.BodyHandlers.discarding())
                .statusCode();
      } catch (java.io.IOException rejectedAtTransport) {
        status = -1; // a connection reset is an acceptable rejection too
      }
      assertTrue(status == -1 || status >= 400, "oversized body must be rejected, got " + status);
      // The server must still serve a normal request — it did not OOM or die.
      HttpResponse<String> ok =
          client.send(
              HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/ok")).GET().build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(200, ok.statusCode());
      assertTrue(ok.body().contains("ok"), ok.body());
    } finally {
      server.stop();
    }
  }
}
