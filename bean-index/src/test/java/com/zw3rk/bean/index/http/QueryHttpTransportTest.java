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
import java.util.function.Function;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #41: the transport seam. The <em>same</em> {@link HttpRoute} must behave identically on both the
 * Helidon (default) and JDK (legacy {@code --legacy-http}) transports — that equivalence is what lets
 * the Step-3 rollout flip server-by-server and fall back without changing any response. Each test
 * runs against both {@link QueryHttpTransport} implementations (parametrized by the {@code legacy}
 * flag) and asserts the status, content-type, and body.
 */
class QueryHttpTransportTest {

  /** The shared route under test — exercises query parity, headers, body echo, errors, and 404. */
  private static final HttpRoute ROUTE =
      req ->
          switch (req.path()) {
            case "/echo" ->
                HttpReply.json(
                    200,
                    "{\"method\":\""
                        + req.method()
                        + "\",\"name\":\""
                        + req.q("name").orElse("<absent>")
                        + "\",\"dup\":\""
                        + req.q("dup").orElse("<absent>")
                        + "\",\"ct\":\""
                        + req.header("Content-Type").orElse("none")
                        + "\",\"body\":\""
                        + new String(req.body(), UTF_8)
                        + "\"}");
            case "/flag" ->
                // Kupo-style valueless param presence (?unspent) must read identically on both.
                HttpReply.json(200, "{\"present\":" + req.q("unspent").isPresent() + "}");
            case "/boom" -> throw new IllegalArgumentException("bad input");
            case "/metrics" -> HttpReply.text(200, "text/plain; version=0.0.4", "bean_up 1\n");
            default -> HttpReply.json(404, "{\"error\":\"not found\"}");
          };

  /** Each server maps its own expected errors; an uncaught one becomes a 400 here (vs default 500). */
  private static final Function<Throwable, HttpReply> ERROR_MAPPER =
      t ->
          t instanceof IllegalArgumentException
              ? HttpReply.json(400, "{\"error\":\"" + t.getMessage() + "\"}")
              : HttpReply.json(500, "{\"error\":\"internal\"}");

  private static String base(QueryHttpTransport t, int port) {
    return "http://127.0.0.1:" + port;
  }

  @ParameterizedTest(name = "legacy={0}")
  @ValueSource(booleans = {false, true})
  @Timeout(30)
  void getEchoesQueryWithParity(boolean legacy) throws Exception {
    QueryHttpTransport t = QueryHttpTransport.create(legacy);
    int port = t.start(0, "127.0.0.1", ROUTE, ERROR_MAPPER);
    try {
      HttpResponse<String> r = get(port, "/echo?name=a%20b&dup=1&dup=2");
      assertEquals(200, r.statusCode());
      assertEquals("application/json", contentType(r));
      assertTrue(r.body().contains("\"method\":\"GET\""), r.body());
      assertTrue(r.body().contains("\"name\":\"a b\""), r.body()); // %20 decoded
      assertTrue(r.body().contains("\"dup\":\"1\""), r.body()); // first-wins
    } finally {
      t.close();
    }
  }

  @ParameterizedTest(name = "legacy={0}")
  @ValueSource(booleans = {false, true})
  @Timeout(30)
  void postRoundTripsBodyAndHeader(boolean legacy) throws Exception {
    QueryHttpTransport t = QueryHttpTransport.create(legacy);
    int port = t.start(0, "127.0.0.1", ROUTE, ERROR_MAPPER);
    try {
      HttpResponse<String> r =
          HttpClient.newHttpClient()
              .send(
                  HttpRequest.newBuilder(URI.create(base(t, port) + "/echo"))
                      .header("Content-Type", "application/proto")
                      .POST(HttpRequest.BodyPublishers.ofString("hello-tx"))
                      .build(),
                  HttpResponse.BodyHandlers.ofString());
      assertEquals(200, r.statusCode());
      assertTrue(r.body().contains("\"ct\":\"application/proto\""), r.body());
      assertTrue(r.body().contains("\"body\":\"hello-tx\""), r.body());
    } finally {
      t.close();
    }
  }

  /** Kupo's filter params are valueless (?unspent); both transports must see them as present. */
  @ParameterizedTest(name = "legacy={0}")
  @ValueSource(booleans = {false, true})
  @Timeout(30)
  void valuelessQueryParamIsPresentOnEither(boolean legacy) throws Exception {
    QueryHttpTransport t = QueryHttpTransport.create(legacy);
    int port = t.start(0, "127.0.0.1", ROUTE, ERROR_MAPPER);
    try {
      assertTrue(get(port, "/flag?unspent").body().contains("\"present\":true"));
      assertTrue(get(port, "/flag").body().contains("\"present\":false"));
    } finally {
      t.close();
    }
  }

  @ParameterizedTest(name = "legacy={0}")
  @ValueSource(booleans = {false, true})
  @Timeout(30)
  void uncaughtExceptionMapsToErrorReply(boolean legacy) throws Exception {
    QueryHttpTransport t = QueryHttpTransport.create(legacy);
    int port = t.start(0, "127.0.0.1", ROUTE, ERROR_MAPPER);
    try {
      HttpResponse<String> r = get(port, "/boom");
      assertEquals(400, r.statusCode());
      assertEquals("application/json", contentType(r));
      assertTrue(r.body().contains("\"error\":\"bad input\""), r.body());
    } finally {
      t.close();
    }
  }

  @ParameterizedTest(name = "legacy={0}")
  @ValueSource(booleans = {false, true})
  @Timeout(30)
  void notFoundReplyIsJson404(boolean legacy) throws Exception {
    QueryHttpTransport t = QueryHttpTransport.create(legacy);
    int port = t.start(0, "127.0.0.1", ROUTE, ERROR_MAPPER);
    try {
      HttpResponse<String> r = get(port, "/nope");
      assertEquals(404, r.statusCode());
      assertEquals("application/json", contentType(r));
      assertTrue(r.body().contains("not found"), r.body());
    } finally {
      t.close();
    }
  }

  @ParameterizedTest(name = "legacy={0}")
  @ValueSource(booleans = {false, true})
  @Timeout(30)
  void textContentTypeIsPreserved(boolean legacy) throws Exception {
    QueryHttpTransport t = QueryHttpTransport.create(legacy);
    int port = t.start(0, "127.0.0.1", ROUTE, ERROR_MAPPER);
    try {
      HttpResponse<String> r = get(port, "/metrics");
      assertEquals(200, r.statusCode());
      assertEquals("text/plain; version=0.0.4", contentType(r));
      assertTrue(r.body().contains("bean_up 1"), r.body());
    } finally {
      t.close();
    }
  }

  @ParameterizedTest(name = "legacy={0}")
  @ValueSource(booleans = {false, true})
  @Timeout(30)
  void headHasNoBodyOnEither(boolean legacy) throws Exception {
    QueryHttpTransport t = QueryHttpTransport.create(legacy);
    int port = t.start(0, "127.0.0.1", ROUTE, ERROR_MAPPER);
    try {
      HttpResponse<String> r =
          HttpClient.newHttpClient()
              .send(
                  HttpRequest.newBuilder(URI.create(base(t, port) + "/echo"))
                      .method("HEAD", HttpRequest.BodyPublishers.noBody())
                      .build(),
                  HttpResponse.BodyHandlers.ofString());
      assertEquals(200, r.statusCode());
      assertTrue(r.body().isEmpty(), "HEAD must not return a body, got: " + r.body());
    } finally {
      t.close();
    }
  }

  /**
   * Both transports reject an over-cap body and keep serving — but differ in <em>how</em>: the JDK
   * path returns 413 in-handler, while Helidon enforces at the protocol layer (connection reset).
   * The cross-transport contract is "does not succeed + server survives", not an identical status.
   */
  @ParameterizedTest(name = "legacy={0}")
  @ValueSource(booleans = {false, true})
  @Timeout(60)
  void oversizedBodyIsRejectedOnEither(boolean legacy) throws Exception {
    QueryHttpTransport t = QueryHttpTransport.create(legacy);
    int port = t.start(0, "127.0.0.1", ROUTE, ERROR_MAPPER);
    try {
      byte[] tooBig = new byte[(int) (HelidonHttpServer.DEFAULT_MAX_PAYLOAD_BYTES + (1 << 20))];
      int status;
      try {
        status =
            HttpClient.newHttpClient()
                .send(
                    HttpRequest.newBuilder(URI.create(base(t, port) + "/echo"))
                        .POST(HttpRequest.BodyPublishers.ofByteArray(tooBig))
                        .build(),
                    HttpResponse.BodyHandlers.discarding())
                .statusCode();
      } catch (java.io.IOException rejectedAtTransport) {
        status = -1; // a connection reset is an acceptable rejection too (Helidon's protocol layer)
      }
      assertTrue(status == -1 || status >= 400, "oversized body must be rejected, got " + status);
      // The server stays up afterwards (no OOM, no death).
      HttpResponse<String> ok = get(port, "/echo");
      assertEquals(200, ok.statusCode());
    } finally {
      t.close();
    }
  }

  private static HttpResponse<String> get(int port, String pathAndQuery) throws Exception {
    return HttpClient.newHttpClient()
        .send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + pathAndQuery)).GET().build(),
            HttpResponse.BodyHandlers.ofString());
  }

  private static String contentType(HttpResponse<String> r) {
    return r.headers().firstValue("content-type").orElse("");
  }
}
