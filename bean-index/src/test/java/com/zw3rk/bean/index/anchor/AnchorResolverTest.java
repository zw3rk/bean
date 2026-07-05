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
package com.zw3rk.bean.index.anchor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.crypto.Blake2b;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link AnchorResolver}: fail-closed fetch + verify of on-chain {@code (url, Blake2b-256 hash)}
 * anchors, with SSRF / scheme / size hardening. Functional cases use an allow-all address policy
 * against a loopback stub; the SSRF/scheme cases use the default block-private policy.
 */
final class AnchorResolverTest {

  private HttpServer server;
  private byte[] responseBody = new byte[0];
  private int responseCode = 200;
  private boolean stallBody = false;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          if (stallBody) {
            exchange.sendResponseHeaders(200, 64);
            exchange.getResponseBody().write('x');
            exchange.getResponseBody().flush();
            try {
              Thread.sleep(5_000);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            } finally {
              exchange.close();
            }
            return;
          }
          exchange.sendResponseHeaders(
              responseCode, responseBody.length == 0 ? -1 : responseBody.length);
          if (responseBody.length > 0) {
            exchange.getResponseBody().write(responseBody);
          }
          exchange.close();
        });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort() + "/meta";
  }

  /** Allow-all address policy so the loopback stub is reachable in functional tests. */
  private AnchorResolver allowAll(long maxBytes) {
    return allowAll(maxBytes, Duration.ofSeconds(20));
  }

  private AnchorResolver allowAll(long maxBytes, Duration requestTimeout) {
    return new AnchorResolver(
        HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),
        addr -> true,
        maxBytes,
        requestTimeout);
  }

  @Test
  void okWhenHashMatches() {
    responseBody = "pool metadata".getBytes(StandardCharsets.UTF_8);
    responseCode = 200;
    AnchorResolver.Result r = allowAll(1 << 20).resolve(url(), Blake2b.hash256(responseBody));
    assertEquals(AnchorResolver.Verdict.OK, r.verdict());
    assertArrayEquals(responseBody, r.bytes(), "the verified bytes are returned");
  }

  // ── ADR-0036 FailReason: each resolver return site maps 1:1 to a FailReason (+ status/final_url) ──

  @Test
  void okCarriesNoneReasonStatus200AndFinalUrl() {
    responseBody = "pool metadata".getBytes(StandardCharsets.UTF_8);
    responseCode = 200;
    AnchorResolver.Result r = allowAll(1 << 20).resolve(url(), Blake2b.hash256(responseBody));
    assertEquals(AnchorResolver.FailReason.NONE, r.reason(), "OK ⇒ NONE");
    assertEquals(200, r.httpStatus(), "OK carries the 200 status");
    assertEquals(url(), r.finalUrl(), "OK reports the (final) URL reached");
  }

  @Test
  void mismatchCarriesHashMismatchReason() {
    responseBody = "tampered".getBytes(StandardCharsets.UTF_8);
    responseCode = 200;
    byte[] wrong = Blake2b.hash256("the registered document".getBytes(StandardCharsets.UTF_8));
    AnchorResolver.Result r = allowAll(1 << 20).resolve(url(), wrong);
    assertEquals(AnchorResolver.Verdict.MISMATCH, r.verdict());
    assertEquals(AnchorResolver.FailReason.HASH_MISMATCH, r.reason());
    assertEquals(200, r.httpStatus(), "the 200 that produced the mismatched body");
  }

  @Test
  void httpErrorCarriesReasonAndTerminalStatus() {
    responseBody = new byte[0];
    responseCode = 404;
    AnchorResolver.Result r = allowAll(1 << 20).resolve(url(), new byte[32]);
    assertEquals(AnchorResolver.Verdict.UNFETCHABLE, r.verdict());
    assertEquals(AnchorResolver.FailReason.HTTP_ERROR, r.reason());
    assertEquals(404, r.httpStatus(), "the terminal 4xx status is carried");
  }

  @Test
  void oversizeCarriesOversizeReason() {
    responseBody = new byte[100];
    responseCode = 200;
    AnchorResolver.Result r = allowAll(16).resolve(url(), Blake2b.hash256(responseBody));
    assertEquals(AnchorResolver.Verdict.UNFETCHABLE, r.verdict());
    assertEquals(AnchorResolver.FailReason.OVERSIZE, r.reason());
  }

  @Test
  void timeoutCarriesTimeoutReason() {
    stallBody = true;
    AnchorResolver.Result r =
        assertTimeoutPreemptively(
            Duration.ofSeconds(2),
            () -> allowAll(1 << 20, Duration.ofMillis(150)).resolve(url(), new byte[32]));
    assertEquals(AnchorResolver.Verdict.UNFETCHABLE, r.verdict());
    assertEquals(AnchorResolver.FailReason.TIMEOUT, r.reason());
  }

  @Test
  void badSchemeCarriesBadSchemeReason() {
    AnchorResolver.Result r = allowAll(1 << 20).resolve("file:///etc/passwd", new byte[32]);
    assertEquals(AnchorResolver.Verdict.BLOCKED, r.verdict());
    assertEquals(AnchorResolver.FailReason.BAD_SCHEME, r.reason());
  }

  @Test
  void ssrfBlockedCarriesSsrfReason() {
    // Default policy blocks loopback — the SSRF guard fires with SSRF_BLOCKED.
    AnchorResolver.Result r = new AnchorResolver().resolve(url(), new byte[32]);
    assertEquals(AnchorResolver.Verdict.BLOCKED, r.verdict());
    assertEquals(AnchorResolver.FailReason.SSRF_BLOCKED, r.reason());
  }

  @Test
  void dnsFailureCarriesDnsReason() {
    // The reserved .invalid TLD never resolves (RFC 2606) — the guard's getAllByName throws.
    AnchorResolver.Result r =
        allowAll(1 << 20).resolve("http://this-host-does-not-exist.invalid/meta", new byte[32]);
    assertEquals(AnchorResolver.Verdict.UNFETCHABLE, r.verdict());
    assertEquals(AnchorResolver.FailReason.DNS_FAILURE, r.reason());
  }

  @Test
  void unparseableUrlCarriesBadUrlReason() {
    // A space makes the URI unparseable — URI.create throws before any fetch.
    AnchorResolver.Result r = allowAll(1 << 20).resolve("http://exa mple/meta", new byte[32]);
    assertEquals(AnchorResolver.Verdict.BLOCKED, r.verdict());
    assertEquals(AnchorResolver.FailReason.BAD_URL, r.reason());
  }

  @Test
  void mismatchWhenHashDiffers() {
    responseBody = "tampered".getBytes(StandardCharsets.UTF_8);
    responseCode = 200;
    byte[] wrong = Blake2b.hash256("the registered document".getBytes(StandardCharsets.UTF_8));
    AnchorResolver.Result r = allowAll(1 << 20).resolve(url(), wrong);
    assertEquals(
        AnchorResolver.Verdict.MISMATCH, r.verdict(), "published bytes != registered hash");
    assertNull(r.bytes(), "mismatched bytes are not surfaced");
  }

  @Test
  void unfetchableOn404() {
    responseBody = new byte[0];
    responseCode = 404;
    AnchorResolver.Result r = allowAll(1 << 20).resolve(url(), new byte[32]);
    assertEquals(AnchorResolver.Verdict.UNFETCHABLE, r.verdict());
  }

  @Test
  void oversizeRejectedNotTruncated() {
    responseBody = new byte[100];
    responseCode = 200;
    // maxBytes=16 < 100: must reject, never verify a truncated prefix.
    AnchorResolver.Result r = allowAll(16).resolve(url(), Blake2b.hash256(responseBody));
    assertEquals(AnchorResolver.Verdict.UNFETCHABLE, r.verdict());
  }

  @Test
  void stalledResponseBodyIsBoundedByRequestTimeout() {
    stallBody = true;

    AnchorResolver.Result r =
        assertTimeoutPreemptively(
            Duration.ofSeconds(2),
            () -> allowAll(1 << 20, Duration.ofMillis(150)).resolve(url(), new byte[32]));

    assertEquals(AnchorResolver.Verdict.UNFETCHABLE, r.verdict());
  }

  @Test
  void blocksLoopbackUnderDefaultPolicy() {
    // The default policy blocks loopback/private — the SSRF guard fires before any fetch.
    AnchorResolver.Result r = new AnchorResolver().resolve(url(), new byte[32]);
    assertEquals(AnchorResolver.Verdict.BLOCKED, r.verdict());
  }

  @Test
  void blocksNonHttpScheme() {
    AnchorResolver.Result r = allowAll(1 << 20).resolve("file:///etc/passwd", new byte[32]);
    assertEquals(AnchorResolver.Verdict.BLOCKED, r.verdict());
  }

  @Test
  void defaultPolicyClassifiesAddresses() throws Exception {
    AddressPolicy p = AddressPolicy.blockPrivate();
    assertFalse(p.allows(InetAddress.getByName("127.0.0.1")), "loopback blocked");
    assertFalse(p.allows(InetAddress.getByName("10.0.0.1")), "RFC1918 blocked");
    assertFalse(p.allows(InetAddress.getByName("192.168.1.1")), "RFC1918 blocked");
    assertFalse(p.allows(InetAddress.getByName("169.254.1.1")), "link-local blocked");
    assertFalse(p.allows(InetAddress.getByName("::1")), "v6 loopback blocked");
    assertTrue(p.allows(InetAddress.getByName("8.8.8.8")), "public address allowed");
  }
}
