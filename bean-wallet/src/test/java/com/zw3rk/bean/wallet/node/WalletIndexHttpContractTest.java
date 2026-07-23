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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.wallet.node.IndexBackfillClient.BackfilledMatch;
import java.io.IOException;
import java.io.InputStream;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Bitgongjakso consumer characterization for the two Kalxas Bean Index routes retained by the
 * wallet. Fixtures are frozen at the first-release compatibility baseline {@code
 * dc1bfe7fce4d3b0f243eb7406f7234302fd83a2f}.
 */
final class WalletIndexHttpContractTest {

  private static final String FIXTURE_ROOT = "/contracts/kalxas-index/";
  private static final String FIXTURE_MANIFEST_SHA256 =
      "7a65e3bab08c0f15343b163673df8079e3a2ddd1ef927149196d90942dfa11b5";
  private static final String MATCH_ADDRESS =
      "addr_test1qqqszqgpqyqszqgpqyqszqgpqyqszqgpqyqszqgpqyqszqgzqgpqyqszqgpqyqszqgpqyqszqgpqyqszqgpqyqszqgpqf2jpcv";
  private static final String HANDLE_ADDRESS =
      "addr_test1qqzs2pg9q5zs2pg9q5zs2pg9q5zs2pg9q5zs2pg9q5zs2pgxqcrqvpsxqcrqvpsxqcrqvpsxqcrqvpsxqcrqvpsxqcrq2ke8td";
  private static final List<String> CONTRACT_FILES =
      List.of(
          "contract-source.properties",
          "handle-not-found.json",
          "handle-positive.json",
          "matches-empty.json",
          "matches-positive.json");

  @Test
  @DisplayName("consumer compatibility: GET /matches/{address} maps the current provider fixture")
  void matchesRequestAndPositiveMappingAreFrozen() throws Exception {
    AtomicReference<String> method = new AtomicReference<>();
    AtomicReference<String> rawPath = new AtomicReference<>();
    AtomicReference<String> accept = new AtomicReference<>();
    HttpServer server =
        stub(
            200,
            "application/json",
            fixture("matches-positive.json"),
            exchange -> {
              method.set(exchange.getRequestMethod());
              rawPath.set(exchange.getRequestURI().getRawPath());
              accept.set(exchange.getRequestHeaders().getFirst("Accept"));
            });
    try {
      IndexBackfillClient client = new IndexBackfillClient(base(server));
      List<BackfilledMatch> matches = client.matchesAt(MATCH_ADDRESS);

      assertEquals("GET", method.get());
      assertEquals("/matches/" + MATCH_ADDRESS, rawPath.get());
      assertEquals("application/json", accept.get());
      assertEquals(2, matches.size(), "multiple matches retain provider order");
      assertEquals("10".repeat(32), matches.get(0).transactionId());
      assertEquals(0, matches.get(0).outputIndex());
      assertEquals(1_000_000L, matches.get(0).coin());
      assertEquals(100L, matches.get(0).createdSlot());
      assertFalse(matches.get(0).spent(), "JSON null spent_at means unspent");
      assertEquals("10".repeat(32), matches.get(1).transactionId());
      assertEquals(1, matches.get(1).outputIndex());
      assertTrue(matches.get(1).spent(), "object spent_at means spent");
      assertEquals(List.of(matches.get(0)), client.unspentAt(MATCH_ADDRESS));
    } finally {
      server.stop(0);
    }
  }

  @Test
  @DisplayName("consumer compatibility: empty and duplicate /matches arrays are preserved")
  void emptyAndDuplicateMatchesAreFrozen() {
    assertTrue(IndexBackfillClient.parseMatches(fixture("matches-empty.json")).isEmpty());

    String one = fixture("matches-positive.json").strip();
    String first = one.substring(1, splitAfterFirstObject(one));
    List<BackfilledMatch> duplicates =
        IndexBackfillClient.parseMatches("[" + first + "," + first + "]");
    assertEquals(2, duplicates.size());
    assertEquals(
        duplicates.get(0), duplicates.get(1), "consumer does not deduplicate provider rows");
  }

  @Test
  @DisplayName("consumer compatibility: additive fields are ignored; missing/wrong fields default")
  void matchesShapeEvolutionIsFrozen() {
    String valid =
        "[{\"transaction_id\":\"aa\",\"output_index\":2,\"address\":\"addr_test1x\","
            + "\"value\":{\"coins\":7},\"created_at\":{\"slot_no\":9},\"spent_at\":null";
    BackfilledMatch additive =
        IndexBackfillClient.parseMatches(valid + ",\"future\":{\"nested\":true}}]").getFirst();
    assertEquals(new BackfilledMatch("aa", 2, "addr_test1x", 7, 9, false), additive);

    BackfilledMatch missing = IndexBackfillClient.parseMatches("[{}]").getFirst();
    assertEquals(new BackfilledMatch(null, 0, null, 0, 0, false), missing);

    BackfilledMatch wrong =
        IndexBackfillClient.parseMatches(
                "[{\"transaction_id\":42,\"output_index\":\"2\",\"address\":7,"
                    + "\"value\":{\"coins\":\"7\"},\"created_at\":false,\"spent_at\":0}]")
            .getFirst();
    assertEquals(new BackfilledMatch("42", 0, "7", 0, 0, true), wrong);
    assertTrue(
        IndexBackfillClient.parseMatches("{\"not\":\"an array\"}").isEmpty(),
        "a non-array top level currently maps to no matches");
  }

  @Test
  @DisplayName("consumer compatibility: malformed JSON fails while large/deep additive JSON parses")
  void malformedLargeAndDeepMatchesAreFrozen() {
    assertThrows(
        IllegalArgumentException.class,
        () -> IndexBackfillClient.parseMatches("[{\"transaction_id\":"));

    String large =
        "[{\"transaction_id\":\"aa\",\"output_index\":0,\"address\":\"a\","
            + "\"value\":{\"coins\":1},\"created_at\":{\"slot_no\":2},\"spent_at\":null,"
            + "\"future\":\""
            + "x".repeat(1 << 20)
            + "\"}]";
    assertEquals("aa", IndexBackfillClient.parseMatches(large).getFirst().transactionId());

    String deepValue = "[".repeat(64) + "null" + "]".repeat(64);
    String deep =
        "[{\"transaction_id\":\"aa\",\"output_index\":0,\"address\":\"a\","
            + "\"value\":{\"coins\":1},\"created_at\":{\"slot_no\":2},\"spent_at\":null,"
            + "\"future\":"
            + deepValue
            + "}]";
    assertEquals("aa", IndexBackfillClient.parseMatches(deep).getFirst().transactionId());
  }

  @Test
  @DisplayName("consumer compatibility: malformed address, non-200 and timeout failure mapping")
  void matchesFailureMappingIsFrozen() throws Exception {
    assertThrows(
        IllegalArgumentException.class,
        () -> new IndexBackfillClient("http://127.0.0.1").matchesAt("address with spaces"));

    HttpServer server =
        stub(400, "application/json", "{\"error\":\"bad address\"}", exchange -> {});
    try {
      IOException failure =
          assertThrows(
              IOException.class,
              () -> new IndexBackfillClient(base(server)).matchesAt("not-an-address"));
      assertEquals("bean-index returned HTTP 400 for not-an-address", failure.getMessage());
    } finally {
      server.stop(0);
    }

    HttpTimeoutException timeout = new HttpTimeoutException("fixture timeout");
    ThrowingHttpClient failingHttp = new ThrowingHttpClient(timeout);
    HttpTimeoutException observed =
        assertThrows(
            HttpTimeoutException.class,
            () ->
                new IndexBackfillClient("http://contract.invalid", failingHttp)
                    .matchesAt(MATCH_ADDRESS));
    assertEquals(
        "fixture timeout", observed.getMessage(), "transport timeout propagates unchanged");
    assertTrue(
        failingHttp.lastRequest().timeout().isEmpty(),
        "current client sets no per-request response deadline");
  }

  @Test
  @DisplayName("consumer compatibility: response Content-Type is requested but not validated")
  void responseContentTypeIsNotValidated() throws Exception {
    HttpServer matches = stub(200, "text/plain", fixture("matches-positive.json"), exchange -> {});
    HttpServer handle = stub(200, "text/plain", fixture("handle-positive.json"), exchange -> {});
    try {
      assertEquals(2, new IndexBackfillClient(base(matches)).matchesAt(MATCH_ADDRESS).size());
      assertEquals(
          HANDLE_ADDRESS, new HandleClient(base(handle)).resolve("$cardano name").orElseThrow());
    } finally {
      matches.stop(0);
      handle.stop(0);
    }
  }

  @Test
  @DisplayName("consumer compatibility: GET /handle/{url-encoded-name} maps current fixture")
  void handleRequestEncodingAndPositiveMappingAreFrozen() throws Exception {
    AtomicReference<String> rawPath = new AtomicReference<>();
    AtomicReference<String> accept = new AtomicReference<>();
    HttpServer server =
        stub(
            200,
            "application/json",
            fixture("handle-positive.json"),
            exchange -> {
              rawPath.set(exchange.getRequestURI().getRawPath());
              accept.set(exchange.getRequestHeaders().getFirst("Accept"));
            });
    try {
      HandleClient client = new HandleClient(base(server));
      assertEquals(HANDLE_ADDRESS, client.resolve("$Cardano Name").orElseThrow());
      assertEquals("/handle/%24Cardano+Name", rawPath.get());
      assertEquals("application/json", accept.get());
    } finally {
      server.stop(0);
    }
  }

  @Test
  @DisplayName("consumer compatibility: 404, additive, missing/wrong handle shapes are frozen")
  void handleAbsenceAndShapeEvolutionAreFrozen() throws Exception {
    HttpServer absent =
        stub(404, "application/json", fixture("handle-not-found.json"), exchange -> {});
    try {
      assertTrue(new HandleClient(base(absent)).resolve("$nobody").isEmpty());
    } finally {
      absent.stop(0);
    }

    assertEquals(
        HANDLE_ADDRESS,
        resolveHandleBody(
                "{\"handle\":\"$cardano\",\"address\":\""
                    + HANDLE_ADDRESS
                    + "\",\"future\":{\"version\":2}}")
            .orElseThrow());
    assertTrue(resolveHandleBody("{\"handle\":\"$cardano\"}").isEmpty());
    assertTrue(resolveHandleBody("{\"address\":42}").isEmpty());
    assertTrue(resolveHandleBody("[]").isEmpty());
    assertThrows(IllegalArgumentException.class, () -> resolveHandleBody("{\"address\":"));
  }

  @Test
  @DisplayName("consumer compatibility: malformed handle, non-200 and timeout mapping are frozen")
  void handleFailureMappingIsFrozen() throws Exception {
    HttpServer malformed =
        stub(404, "application/json", fixture("handle-not-found.json"), exchange -> {});
    try {
      assertTrue(
          new HandleClient(base(malformed)).resolve("   ").isEmpty(),
          "empty normalized handle is sent and 404 maps to absent");
    } finally {
      malformed.stop(0);
    }

    HttpServer unavailable =
        stub(503, "application/json", "{\"error\":\"unavailable\"}", exchange -> {});
    try {
      IOException failure =
          assertThrows(
              IOException.class, () -> new HandleClient(base(unavailable)).resolve("$cardano"));
      assertEquals("bean-index returned HTTP 503 for $cardano", failure.getMessage());
    } finally {
      unavailable.stop(0);
    }

    HttpTimeoutException timeout = new HttpTimeoutException("fixture timeout");
    assertInstanceOf(
        HttpTimeoutException.class,
        assertThrows(
            IOException.class,
            () ->
                new HandleClient("http://contract.invalid", new ThrowingHttpClient(timeout))
                    .resolve("$cardano")));
  }

  @Test
  @DisplayName("consumer compatibility: local fixture set matches the reviewed contract hash")
  void fixtureSetHasNoUnreviewedDrift() {
    String manifest = fixture("fixtures.sha256");
    assertEquals(FIXTURE_MANIFEST_SHA256, sha256(manifest.getBytes(StandardCharsets.UTF_8)));
    List<String> seen = new ArrayList<>();
    for (String line : manifest.lines().filter(s -> !s.isBlank()).toList()) {
      String[] columns = line.split("  ", 2);
      assertEquals(2, columns.length, "sha256 manifest syntax");
      assertEquals(sha256(fixtureBytes(columns[1])), columns[0], columns[1]);
      seen.add(columns[1]);
    }
    assertEquals(CONTRACT_FILES, seen, "fixture manifest has the complete sorted contract set");
  }

  private static Optional<String> resolveHandleBody(String body) throws Exception {
    HttpServer server = stub(200, "application/json", body, exchange -> {});
    try {
      return new HandleClient(base(server)).resolve("$cardano");
    } finally {
      server.stop(0);
    }
  }

  private static int splitAfterFirstObject(String jsonArray) {
    int depth = 0;
    boolean quoted = false;
    for (int i = 1; i < jsonArray.length(); i++) {
      char c = jsonArray.charAt(i);
      if (c == '"' && jsonArray.charAt(i - 1) != '\\') {
        quoted = !quoted;
      } else if (!quoted && c == '{') {
        depth++;
      } else if (!quoted && c == '}' && --depth == 0) {
        return i + 1;
      }
    }
    throw new IllegalArgumentException("fixture has no first object");
  }

  private static HttpServer stub(
      int status, String contentType, String body, ExchangeObserver observer) throws IOException {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          observer.observe(exchange);
          byte[] bytes = body.stripTrailing().getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", contentType);
          exchange.sendResponseHeaders(status, bytes.length);
          try (var out = exchange.getResponseBody()) {
            out.write(bytes);
          }
        });
    server.start();
    return server;
  }

  private static String base(HttpServer server) {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private static String fixture(String name) {
    return new String(fixtureBytes(name), StandardCharsets.UTF_8);
  }

  private static byte[] fixtureBytes(String name) {
    try (InputStream in =
        WalletIndexHttpContractTest.class.getResourceAsStream(FIXTURE_ROOT + name)) {
      if (in == null) {
        throw new AssertionError("missing fixture " + FIXTURE_ROOT + name);
      }
      return in.readAllBytes();
    } catch (IOException e) {
      throw new AssertionError("cannot read fixture " + name, e);
    }
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
  }

  @FunctionalInterface
  private interface ExchangeObserver {
    void observe(com.sun.net.httpserver.HttpExchange exchange);
  }

  /** Deterministic transport failure without a live service or timing race. */
  private static final class ThrowingHttpClient extends HttpClient {
    private final IOException failure;
    private HttpRequest lastRequest;

    private ThrowingHttpClient(IOException failure) {
      this.failure = failure;
    }

    @Override
    public Optional<CookieHandler> cookieHandler() {
      return Optional.empty();
    }

    @Override
    public Optional<Duration> connectTimeout() {
      return Optional.empty();
    }

    @Override
    public Redirect followRedirects() {
      return Redirect.NEVER;
    }

    @Override
    public Optional<ProxySelector> proxy() {
      return Optional.empty();
    }

    @Override
    public SSLContext sslContext() {
      return null;
    }

    @Override
    public SSLParameters sslParameters() {
      return new SSLParameters();
    }

    @Override
    public Optional<Authenticator> authenticator() {
      return Optional.empty();
    }

    @Override
    public Version version() {
      return Version.HTTP_1_1;
    }

    @Override
    public Optional<Executor> executor() {
      return Optional.empty();
    }

    @Override
    public <T> HttpResponse<T> send(
        HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler) throws IOException {
      lastRequest = request;
      throw failure;
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(
        HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler) {
      return CompletableFuture.failedFuture(failure);
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(
        HttpRequest request,
        HttpResponse.BodyHandler<T> responseBodyHandler,
        HttpResponse.PushPromiseHandler<T> pushPromiseHandler) {
      return CompletableFuture.failedFuture(failure);
    }

    private HttpRequest lastRequest() {
      if (lastRequest == null) {
        throw new AssertionError("no request was sent");
      }
      return lastRequest;
    }
  }
}
