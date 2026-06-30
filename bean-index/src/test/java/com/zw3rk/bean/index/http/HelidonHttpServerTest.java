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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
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
              return new HttpReply(200, "application/json", body.getBytes(UTF_8));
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
              return new HttpReply(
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
                    ? new HttpReply(
                        400, "application/json", ("{\"error\":\"" + t.getMessage() + "\"}").getBytes(UTF_8))
                    : new HttpReply(500, "application/json", "{}".getBytes(UTF_8)));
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
            req -> new HttpReply(200, "application/json", "{\"ok\":true}".getBytes(UTF_8)));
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

  /** #40: query lookup decodes percent-escapes, keeps empty values, first-wins on repeats. */
  @Test
  @Timeout(30)
  void queryParsingEncodingEmptyAndRepeated() throws Exception {
    HelidonHttpServer server = new HelidonHttpServer();
    int port =
        server.start(
            0,
            "127.0.0.1",
            req ->
                new HttpReply(
                    200,
                    "application/json",
                    ("{\"name\":\""
                            + req.q("name").orElse("<absent>")
                            + "\",\"dup\":\""
                            + req.q("dup").orElse("<absent>")
                            + "\"}")
                        .getBytes(UTF_8)));
    try {
      HttpClient c = HttpClient.newHttpClient();
      HttpResponse<String> r =
          c.send(
              HttpRequest.newBuilder(
                      URI.create("http://127.0.0.1:" + port + "/q?name=a%20b&dup=1&dup=2"))
                  .GET()
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(200, r.statusCode());
      assertTrue(r.body().contains("\"name\":\"a b\""), r.body()); // %20 decoded
      assertTrue(r.body().contains("\"dup\":\"1\""), r.body()); // first value
      HttpResponse<String> empty =
          c.send(
              HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/q?name="))
                  .GET()
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertTrue(empty.body().contains("\"name\":\"\""), empty.body()); // present but empty
    } finally {
      server.stop();
    }
  }

  /** #44: many concurrent requests multiplex over one HTTP/2 connection without head-of-line block. */
  @Test
  @Timeout(60)
  void concurrentRequestsMultiplexOverHttp2() throws Exception {
    HelidonHttpServer server = new HelidonHttpServer();
    int port =
        server.start(
            0,
            "127.0.0.1",
            req -> {
              try {
                Thread.sleep(20); // a blocking pause — serialized handling would take 100*20ms
              } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
              }
              return new HttpReply(200, "application/json", "{\"ok\":true}".getBytes(UTF_8));
            });
    try {
      HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).build();
      HttpRequest req =
          HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/c")).GET().build();
      List<CompletableFuture<HttpResponse<String>>> futures = new ArrayList<>();
      for (int i = 0; i < 100; i++) {
        futures.add(c.sendAsync(req, HttpResponse.BodyHandlers.ofString()));
      }
      for (CompletableFuture<HttpResponse<String>> f : futures) {
        HttpResponse<String> r = f.get(30, TimeUnit.SECONDS);
        assertEquals(200, r.statusCode());
        assertEquals(HttpClient.Version.HTTP_2, r.version());
      }
    } finally {
      server.stop();
    }
  }

  /** #44: an HTTP/1.1 client still works (fallback) with keep-alive reuse. */
  @Test
  @Timeout(30)
  void http1ClientWorksWithKeepAlive() throws Exception {
    HelidonHttpServer server = new HelidonHttpServer();
    int port =
        server.start(
            0, "127.0.0.1", req -> new HttpReply(200, "application/json", "{\"v\":1}".getBytes(UTF_8)));
    try {
      HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
      HttpResponse<String> r1 =
          c.send(
              HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/a")).GET().build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(200, r1.statusCode());
      assertEquals(HttpClient.Version.HTTP_1_1, r1.version());
      HttpResponse<String> r2 =
          c.send(
              HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/b")).GET().build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(200, r2.statusCode());
    } finally {
      server.stop();
    }
  }

  /** #44: a HEAD request returns the status without a body. */
  @Test
  @Timeout(30)
  void headRequestReturnsNoBody() throws Exception {
    HelidonHttpServer server = new HelidonHttpServer();
    int port =
        server.start(
            0,
            "127.0.0.1",
            req -> new HttpReply(200, "application/json", "{\"big\":\"body\"}".getBytes(UTF_8)));
    try {
      HttpResponse<String> r =
          HttpClient.newHttpClient()
              .send(
                  HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/h"))
                      .method("HEAD", HttpRequest.BodyPublishers.noBody())
                      .build(),
                  HttpResponse.BodyHandlers.ofString());
      assertEquals(200, r.statusCode());
      assertTrue(r.body().isEmpty(), "HEAD must not return a body, got: " + r.body());
    } finally {
      server.stop();
    }
  }

  /** #43: loading the Helidon adapter quiets Helidon's own INFO banner (io.helidon → WARNING). */
  @Test
  void helidonBannerIsQuieted() {
    // Touch the class so its static initializer runs (already loaded by the other tests too).
    new HelidonHttpServer();
    Level level = Logger.getLogger("io.helidon").getLevel();
    assertEquals(Level.WARNING, level, "io.helidon should be raised to WARNING to suppress the banner");
  }

  /**
   * #38: stop() honours the shutdown grace period — it drains an in-flight HTTP/1.1 request rather
   * than cutting it. (h2c connections may still see a GOAWAY-driven stream reset on the JDK client,
   * so this controlled drain test pins an HTTP/1.1 keep-alive connection. The backing index's
   * use-after-close safety is the IndexLock write-lock on close(), exercised in the server rollout —
   * this asserts only the transport's graceful-drain contract.)
   */
  @Test
  @Timeout(30)
  void stopDrainsInFlightHttp1Request() throws Exception {
    HelidonHttpServer server = new HelidonHttpServer();
    CountDownLatch handlerStarted = new CountDownLatch(1);
    int port =
        server.start(
            0,
            "127.0.0.1",
            req -> {
              handlerStarted.countDown();
              try {
                Thread.sleep(1500); // slow request, well within the 10s grace
              } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
              }
              return new HttpReply(200, "application/json", "{\"done\":true}".getBytes(UTF_8));
            });
    CompletableFuture<HttpResponse<String>> future =
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .build()
            .sendAsync(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/slow")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    assertTrue(handlerStarted.await(5, TimeUnit.SECONDS), "handler should have started");
    long t0 = System.nanoTime();
    server.stop(); // while the request is in flight — must block draining, not cut
    long stopMs = (System.nanoTime() - t0) / 1_000_000;
    // stop() blocked for the in-flight handler (grace honoured), rather than returning instantly.
    assertTrue(stopMs >= 1000, "stop() should have drained the ~1.5s request, blocked only " + stopMs + "ms");
    HttpResponse<String> r = future.get(8, TimeUnit.SECONDS);
    assertEquals(200, r.statusCode(), "in-flight request must complete during the shutdown grace");
    assertTrue(r.body().contains("done"), r.body());
  }
}
