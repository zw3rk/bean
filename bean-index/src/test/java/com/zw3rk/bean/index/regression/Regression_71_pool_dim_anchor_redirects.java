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
package com.zw3rk.bean.index.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.anchor.AddressPolicy;
import com.zw3rk.bean.index.anchor.AnchorResolver;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Regression for task #71 — the {@code pool_dim} ticker-coverage gap. 34% of recent mainnet
 * producers (including the top 5) had no ticker not because the metadata was missing but because
 * {@link AnchorResolver} was built {@code followRedirects(NEVER)} as a blunt SSRF guard: a 3xx from a
 * URL-shortener anchor ({@code tinyurl}/{@code bit.ly}/{@code git.io}) read as {@code statusCode != 200}
 * → {@link AnchorResolver.Verdict#UNFETCHABLE}, dropping the pool (the #1 mainnet producer's anchor is
 * a {@code https://tinyurl.com/…}).
 *
 * <p>The fix follows redirects <b>manually</b>, up to 5 hops, <b>re-applying the {@link AddressPolicy}
 * SSRF check to every {@code Location}</b> before following it — so a shortener resolves to its 200,
 * while a redirect that bounces to an internal address is still {@link AnchorResolver.Verdict#BLOCKED}.
 * This pins BOTH: the shortener path is now followed, and the SSRF property is preserved hop-by-hop.
 */
final class Regression_71_pool_dim_anchor_redirects {

  private HttpServer server;
  private String base;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    base = "http://127.0.0.1:" + server.getAddress().getPort();
    server.createContext("/", this::route);
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  /** A tiny router that models a shortener (3xx), a redirect chain, a loop, and an SSRF bounce. */
  private void route(HttpExchange x) throws IOException {
    String path = x.getRequestURI().getPath();
    switch (path) {
      case "/ok" -> ok(x, DOCUMENT);
      case "/short-abs" -> redirect(x, base + "/ok"); // shortener → absolute final URL
      case "/short-rel" -> redirect(x, "/ok"); // relative Location, resolved against the prior URL
      case "/to-private" -> redirect(x, "http://169.254.169.254/latest/meta-data/"); // SSRF bounce
      case "/loop-a" -> redirect(x, "/loop-b");
      case "/loop-b" -> redirect(x, "/loop-a");
      case "/no-location" -> {
        x.sendResponseHeaders(302, -1); // a 3xx with no Location — nothing to follow
        x.close();
      }
      default -> {
        // /chain/N → N further redirects down to /chain/0 → 200. Lets us pin the 5-hop boundary.
        if (path.startsWith("/chain/")) {
          int n = Integer.parseInt(path.substring("/chain/".length()));
          if (n <= 0) {
            ok(x, DOCUMENT);
          } else {
            redirect(x, "/chain/" + (n - 1));
          }
        } else {
          x.sendResponseHeaders(404, -1);
          x.close();
        }
      }
    }
  }

  private static void ok(HttpExchange x, byte[] body) throws IOException {
    x.sendResponseHeaders(200, body.length);
    x.getResponseBody().write(body);
    x.close();
  }

  private static void redirect(HttpExchange x, String location) throws IOException {
    x.getResponseHeaders().set("Location", location);
    x.sendResponseHeaders(302, -1);
    x.close();
  }

  private static final byte[] DOCUMENT = "pool metadata behind a shortener".getBytes(StandardCharsets.UTF_8);

  /**
   * Resolver whose {@link HttpClient} does NOT follow redirects itself (so our manual per-hop SSRF
   * re-check is the only thing following them), with {@code policy} deciding each resolved address.
   */
  private static AnchorResolver resolver(AddressPolicy policy) {
    return new AnchorResolver(
        HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),
        policy,
        1 << 20,
        Duration.ofSeconds(5));
  }

  /** Loopback is reachable (the stub) but every other private/reserved range is still blocked. */
  private static AnchorResolver loopbackAllowedElseBlockPrivate() {
    AddressPolicy blockPrivate = AddressPolicy.blockPrivate();
    return resolver(addr -> addr.isLoopbackAddress() || blockPrivate.allows(addr));
  }

  // ── The core fix: a shortener 3xx is now followed to its 200 and verified ─────────────────────

  @Test
  void shortenerRedirectFollowedToOk() {
    AnchorResolver.Result r = resolver(addr -> true).resolve(base + "/short-abs", Blake2b.hash256(DOCUMENT));
    assertEquals(AnchorResolver.Verdict.OK, r.verdict(), "the 302 → 200 shortener path is followed");
    assertArrayEquals(DOCUMENT, r.bytes(), "the verified document behind the shortener is returned");
  }

  @Test
  void relativeLocationResolvedAgainstPriorUrl() {
    // Location is a bare path "/ok" — it must resolve against the redirecting URL's host, not fail.
    AnchorResolver.Result r = resolver(addr -> true).resolve(base + "/short-rel", Blake2b.hash256(DOCUMENT));
    assertEquals(AnchorResolver.Verdict.OK, r.verdict(), "a relative Location resolves against the prior URL");
    assertArrayEquals(DOCUMENT, r.bytes());
  }

  @Test
  void redirectChainWithinLimitSucceeds() {
    // Exactly 5 redirects (chain/5 → … → chain/0 → 200) is within the 5-hop budget.
    AnchorResolver.Result r = resolver(addr -> true).resolve(base + "/chain/5", Blake2b.hash256(DOCUMENT));
    assertEquals(AnchorResolver.Verdict.OK, r.verdict(), "5 hops is within budget");
  }

  // ── SSRF is preserved on EVERY hop, not just the first URL ─────────────────────────────────────

  @Test
  void redirectToPrivateAddressIsBlocked() {
    // The first hop (loopback stub) is allowed; the 302 bounces to the cloud-metadata link-local
    // address 169.254.169.254 — the canonical SSRF target — which the re-applied policy must BLOCK.
    AnchorResolver.Result r = loopbackAllowedElseBlockPrivate().resolve(base + "/to-private", new byte[32]);
    assertEquals(
        AnchorResolver.Verdict.BLOCKED,
        r.verdict(),
        "the SSRF AddressPolicy is re-applied to the redirect target");
  }

  // ── Bounded following: loops and over-long chains bail, they do not hang ───────────────────────

  @Test
  void redirectLoopBailsUnfetchable() {
    AnchorResolver.Result r = resolver(addr -> true).resolve(base + "/loop-a", new byte[32]);
    assertEquals(AnchorResolver.Verdict.UNFETCHABLE, r.verdict(), "an A↔B loop is bounded, not infinite");
  }

  @Test
  void tooManyHopsBailsUnfetchable() {
    // 6 redirects exceeds the 5-hop budget.
    AnchorResolver.Result r = resolver(addr -> true).resolve(base + "/chain/6", new byte[32]);
    assertEquals(AnchorResolver.Verdict.UNFETCHABLE, r.verdict(), ">5 hops bails");
  }

  @Test
  void redirectWithoutLocationIsUnfetchable() {
    AnchorResolver.Result r = resolver(addr -> true).resolve(base + "/no-location", new byte[32]);
    assertEquals(AnchorResolver.Verdict.UNFETCHABLE, r.verdict(), "a 3xx with no Location has nothing to follow");
  }
}
