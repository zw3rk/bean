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
package com.zw3rk.bean.sentry.ingest;

import static com.zw3rk.bean.dex.pending.MinswapV2PoolPairContext.Status.AMBIGUOUS;
import static com.zw3rk.bean.dex.pending.MinswapV2PoolPairContext.Status.CURRENT_UNAMBIGUOUS;
import static com.zw3rk.bean.dex.pending.MinswapV2PoolPairContext.Status.MISSING;
import static com.zw3rk.bean.dex.pending.MinswapV2PoolPairContext.Status.STALE;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.dex.pending.MinswapV2PoolPairContext;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Fail-closed cache behavior for Minswap V2 pool-pair context. */
final class CachedMinswapV2PoolPairResolverTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final String AUTHEN_POLICY =
      "f5808c2c990d86da54bfc97d89cee6efa20cd8461616359478d96b4c";
  private static final String POOL_ID =
      "544188bb0cef476d81426abade5275c24d93e2a6fc33903617edc571baf9bd1a";
  private static final String TOKEN_POLICY =
      "b3ba7e8d2e3fa5246d8389ec69470236b8de44fa1aa0dc42a40cfde0";
  private static final String TOKEN_NAME = "457468657265756d";
  private static final String TIP_HASH =
      "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
  private static final AssetId LP_ASSET =
      new AssetId(HEX.parseHex(AUTHEN_POLICY), HEX.parseHex(POOL_ID));
  private static final AssetId TOKEN =
      new AssetId(HEX.parseHex(TOKEN_POLICY), HEX.parseHex(TOKEN_NAME));

  private HttpServer server;
  private final AtomicInteger requests = new AtomicInteger();
  private volatile int status = 200;
  private volatile String body = snapshot(pairJson());
  private MutableClock clock;

  @BeforeEach
  void startServer() throws IOException {
    clock = new MutableClock(Instant.parse("2026-06-29T00:00:00Z"));
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          requests.incrementAndGet();
          byte[] response = body.getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(status, response.length);
          exchange.getResponseBody().write(response);
          exchange.close();
        });
    server.start();
  }

  @AfterEach
  void stopServer() {
    if (server != null) {
      server.stop(0);
    }
  }

  @Test
  void goodRefreshInstallsCurrentUnambiguousPair() {
    try (CachedMinswapV2PoolPairResolver resolver = resolver()) {
      assertTrue(resolver.refreshNow(), "snapshot refresh");

      MinswapV2PoolPairContext context = resolver.resolve(LP_ASSET);

      assertEquals(CURRENT_UNAMBIGUOUS, context.status());
      assertTrue(context.poolPair().isPresent());
      assertEquals(POOL_ID, context.poolPair().orElseThrow().poolId());
      assertTrue(context.poolPair().orElseThrow().assetA().isEmpty(), "asset_a is ADA");
      assertEquals(TOKEN, context.poolPair().orElseThrow().assetB().orElseThrow());
    }
  }

  @Test
  void resolveReadsCacheWithoutHttp() {
    try (CachedMinswapV2PoolPairResolver resolver = resolver()) {
      assertTrue(resolver.refreshNow(), "snapshot refresh");
      requests.set(0);

      assertEquals(CURRENT_UNAMBIGUOUS, resolver.resolve(LP_ASSET).status());
      assertEquals(CURRENT_UNAMBIGUOUS, resolver.resolve(LP_ASSET).status());

      assertEquals(0, requests.get(), "resolve must not call the HTTP endpoint");
    }
  }

  @Test
  void httpDownFailsClosedAndDoesNotThrow() {
    String url = url();
    server.stop(0);
    server = null;

    try (CachedMinswapV2PoolPairResolver resolver = resolver(url)) {
      assertFalse(resolver.refreshNow(), "down endpoint is not a usable refresh");

      MinswapV2PoolPairContext context = assertDoesNotThrow(() -> resolver.resolve(LP_ASSET));
      assertEquals(MISSING, context.status());
    }
  }

  @Test
  void malformedRefreshFailsClosedAndDoesNotKeepPairCurrent() {
    try (CachedMinswapV2PoolPairResolver resolver = resolver()) {
      assertTrue(resolver.refreshNow(), "initial good refresh");
      body = "{\"pair_count\":1,\"pairs\":[{\"lp_asset\":\"not-an-asset\"}]}";

      assertFalse(resolver.refreshNow(), "malformed endpoint is not a usable refresh");

      MinswapV2PoolPairContext context = assertDoesNotThrow(() -> resolver.resolve(LP_ASSET));
      assertEquals(STALE, context.status(), "last good pair is retained only as non-current");
    }
  }

  @Test
  void missingTipFailsClosedAndDoesNotKeepPairCurrent() {
    try (CachedMinswapV2PoolPairResolver resolver = resolver()) {
      assertTrue(resolver.refreshNow(), "initial good refresh");
      body = "{\"pair_count\":1,\"pairs\":[" + pairJson() + "]}";

      assertFalse(resolver.refreshNow(), "untagged endpoint is not a usable refresh");

      MinswapV2PoolPairContext context = assertDoesNotThrow(() -> resolver.resolve(LP_ASSET));
      assertEquals(STALE, context.status(), "last good pair is retained only as non-current");
    }
  }

  @Test
  void malformedTipFailsClosedWithoutPriorCache() {
    body =
        "{\"tip\":{\"slot\":\"123\",\"hash\":\"aa\"},\"pair_count\":1,\"pairs\":["
            + pairJson()
            + "]}";

    try (CachedMinswapV2PoolPairResolver resolver = resolver()) {
      assertFalse(resolver.refreshNow(), "malformed tip is not a usable refresh");

      MinswapV2PoolPairContext context = assertDoesNotThrow(() -> resolver.resolve(LP_ASSET));
      assertEquals(MISSING, context.status());
    }
  }

  @Test
  void malformedTipHashFailsClosedWithoutPriorCache() {
    body =
        "{\"tip\":{\"slot\":123,\"hash\":\"not-hex\"},\"pair_count\":1,\"pairs\":["
            + pairJson()
            + "]}";

    try (CachedMinswapV2PoolPairResolver resolver = resolver()) {
      assertFalse(resolver.refreshNow(), "malformed tip hash is not a usable refresh");

      MinswapV2PoolPairContext context = assertDoesNotThrow(() -> resolver.resolve(LP_ASSET));
      assertEquals(MISSING, context.status());
    }
  }

  @Test
  void shortTipHashFailsClosedAfterPriorCache() {
    try (CachedMinswapV2PoolPairResolver resolver = resolver()) {
      assertTrue(resolver.refreshNow(), "initial good refresh");
      body =
          "{\"tip\":{\"slot\":123,\"hash\":\"aa\"},\"pair_count\":1,\"pairs\":["
              + pairJson()
              + "]}";

      assertFalse(resolver.refreshNow(), "short tip hash is not a usable refresh");

      MinswapV2PoolPairContext context = assertDoesNotThrow(() -> resolver.resolve(LP_ASSET));
      assertEquals(STALE, context.status(), "last good pair is retained only as non-current");
    }
  }

  @Test
  void mismatchedPoolIdFailsClosedAfterPriorCache() {
    try (CachedMinswapV2PoolPairResolver resolver = resolver()) {
      assertTrue(resolver.refreshNow(), "initial good refresh");
      body = snapshot(pairJsonWithPoolId("01020304"));

      assertFalse(resolver.refreshNow(), "mismatched pool id is not a usable refresh");

      MinswapV2PoolPairContext context = assertDoesNotThrow(() -> resolver.resolve(LP_ASSET));
      assertEquals(STALE, context.status(), "last good pair is retained only as non-current");
    }
  }

  @Test
  void staleCacheResolvesKnownPairAsNonCurrent() {
    try (CachedMinswapV2PoolPairResolver resolver = resolver()) {
      assertTrue(resolver.refreshNow(), "snapshot refresh");
      clock.advance(Duration.ofSeconds(31));

      MinswapV2PoolPairContext context = assertDoesNotThrow(() -> resolver.resolve(LP_ASSET));

      assertEquals(STALE, context.status());
      assertTrue(context.poolPair().isPresent(), "stale context can explain the old pair");
    }
  }

  @Test
  void missingPairResolvesNonCurrent() {
    AssetId unknown =
        new AssetId(HEX.parseHex(AUTHEN_POLICY), HEX.parseHex("0102030405060708"));

    try (CachedMinswapV2PoolPairResolver resolver = resolver()) {
      assertTrue(resolver.refreshNow(), "snapshot refresh");

      MinswapV2PoolPairContext context = assertDoesNotThrow(() -> resolver.resolve(unknown));

      assertEquals(MISSING, context.status());
    }
  }

  @Test
  void duplicateLpAssetResolvesAmbiguous() {
    body = snapshot(pairJson(), pairJson());

    try (CachedMinswapV2PoolPairResolver resolver = resolver()) {
      assertTrue(resolver.refreshNow(), "snapshot with duplicate LP asset still parses");

      MinswapV2PoolPairContext context = assertDoesNotThrow(() -> resolver.resolve(LP_ASSET));

      assertEquals(AMBIGUOUS, context.status());
    }
  }

  private CachedMinswapV2PoolPairResolver resolver() {
    return resolver(url());
  }

  private CachedMinswapV2PoolPairResolver resolver(String url) {
    return new CachedMinswapV2PoolPairResolver(
        HttpClient.newHttpClient(),
        URI.create(url),
        Duration.ofSeconds(2),
        Duration.ofMinutes(1),
        Duration.ofSeconds(30),
        clock);
  }

  private String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort() + "/dex/minswap-v2/pool-pairs";
  }

  private static String snapshot(String... pairs) {
    return "{\"tip\":{\"slot\":123,\"hash\":\""
        + TIP_HASH
        + "\"},\"pair_count\":"
        + pairs.length
        + ",\"pairs\":["
        + String.join(",", pairs)
        + "]}";
  }

  private static String pairJson() {
    return pairJsonWithPoolId(POOL_ID);
  }

  private static String pairJsonWithPoolId(String poolId) {
    String lpAsset = AUTHEN_POLICY + "." + POOL_ID;
    String token = TOKEN_POLICY + "." + TOKEN_NAME;
    return "{\"lp_asset\":\""
        + lpAsset
        + "\",\"pool_id\":\""
        + poolId
        + "\",\"asset_a\":{\"ada\":true},\"asset_b\":{\"policy_id\":\""
        + TOKEN_POLICY
        + "\",\"asset_name\":\""
        + TOKEN_NAME
        + "\",\"asset_id\":\""
        + token
        + "\"}}";
  }

  private static final class MutableClock extends Clock {
    private Instant instant;

    MutableClock(Instant instant) {
      this.instant = instant;
    }

    void advance(Duration duration) {
      instant = instant.plus(duration);
    }

    @Override
    public ZoneId getZone() {
      return ZoneId.of("UTC");
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return instant;
    }
  }
}
