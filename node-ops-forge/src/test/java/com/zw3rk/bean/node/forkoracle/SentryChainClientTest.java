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
package com.zw3rk.bean.node.forkoracle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.forkoracle.ForkBranch.Role;
import com.zw3rk.bean.node.forkoracle.SentryChainClient.Transport;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * TDD for {@link SentryChainClient} — parses the passive fork oracle's {@code GET /v1/chain}
 * response (a real, live-captured fixture; see the class javadoc for the endpoint) into a {@link
 * ChainSnapshot}. All I/O goes through the injected {@link Transport} seam; no test touches the
 * network.
 */
final class SentryChainClientTest {

  /** A canned transport that returns one fixed body and records the last request it saw. */
  private static final class CannedTransport implements Transport {
    private final String body;
    private volatile URI lastUri;
    private volatile Map<String, String> lastHeaders;

    CannedTransport(String body) {
      this.body = body;
    }

    @Override
    public String get(URI uri, Map<String, String> headers) {
      this.lastUri = uri;
      this.lastHeaders = headers;
      return body;
    }
  }

  /** A transport that always fails, simulating a non-200 response or a network error. */
  private static final class FailingTransport implements Transport {
    private final String message;

    FailingTransport(String message) {
      this.message = message;
    }

    @Override
    public String get(URI uri, Map<String, String> headers) throws IOException {
      throw new IOException(message);
    }
  }

  private static String loadFixture(String name) {
    try (InputStream in = SentryChainClientTest.class.getResourceAsStream("/forkoracle/" + name)) {
      if (in == null) {
        throw new IllegalStateException("missing test fixture: " + name);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Positive: parse a real, live-captured /v1/chain response.
  // ---------------------------------------------------------------------------------------------

  @Test
  void parsesTheRealPreviewFixture() throws Exception {
    CannedTransport transport = new CannedTransport(loadFixture("chain-preview.json"));
    SentryChainClient client =
        new SentryChainClient("https://sentry-api.kalxas.com", "Basic x", transport);

    ChainSnapshot snapshot = client.fetch("preview", 30);

    assertEquals("preview", snapshot.network());
    assertEquals(12, snapshot.settleDepth());
    assertEquals(34, snapshot.blocks().size());
    assertEquals(200, snapshot.forks().size());
  }

  @Test
  void decodesAKnownBlockFieldByField() throws Exception {
    CannedTransport transport = new CannedTransport(loadFixture("chain-preview.json"));
    SentryChainClient client =
        new SentryChainClient("https://sentry-api.kalxas.com", "Basic x", transport);

    ChainSnapshot snapshot = client.fetch("preview", 30);
    ChainBlock first = snapshot.blocks().get(0);

    assertEquals("c38d0bd821d09d1e68ba4a1031f0c9527e844df40d2217973377b8d581c7d438", first.hash());
    assertEquals(
        "ae83780cd1a9f85c4ac836eccfd7ad6c89ebea69b955598821d0917673095dd6", first.prevHash());
    // slot_no / block_no arrive as JSON STRINGS on the wire — must decode via Long.parseLong,
    // not as JSON numbers.
    assertEquals(118027080L, first.slot());
    assertEquals(4494499L, first.blockNo());
    assertEquals("2afbef2f8a3a624f6f4492260fe2053f6daebd8c5ff13f6f14574417", first.poolId());
    assertEquals(1784683080072541325L, first.firstSeenNs());
    assertEquals(12, first.sensors());
    assertEquals(925L, first.bodySize());
    assertEquals("", first.ticker());
    assertEquals("", first.poolName());
  }

  @Test
  void decodesAKnownBlockWithNonEmptyTickerAndPoolName() throws Exception {
    CannedTransport transport = new CannedTransport(loadFixture("chain-preview.json"));
    SentryChainClient client =
        new SentryChainClient("https://sentry-api.kalxas.com", "Basic x", transport);

    ChainSnapshot snapshot = client.fetch("preview", 30);
    Optional<ChainBlock> lead =
        snapshot.blocks().stream()
            .filter(
                b ->
                    b.hash()
                        .equals("0396f50788221cf898ae5979968a3405e27925e15842a00b2789c9538f84f031"))
            .findFirst();

    assertTrue(lead.isPresent());
    assertEquals("LEAD", lead.get().ticker());
    assertEquals("LEAD Stake Pool", lead.get().poolName());
  }

  @Test
  void decodesForksWithWinnerRole() throws Exception {
    CannedTransport transport = new CannedTransport(loadFixture("chain-preview.json"));
    SentryChainClient client =
        new SentryChainClient("https://sentry-api.kalxas.com", "Basic x", transport);

    ChainSnapshot snapshot = client.fetch("preview", 30);
    ForkBranch first = snapshot.forks().get(0);

    assertEquals(
        "2983d682a8f113e2458e3602678339ca256a2852064e8f7a228c8cfda5fde36a", first.anchor());
    assertEquals("1b6b0f52613b959ed382757f16b115a0d32d9ab47492370088ed6b2099ba9c63", first.tip());
    assertEquals(Role.WINNER, first.role());
  }

  @Test
  void buildsTheRequestUriAndAuthHeaderFromConstructorArgs() throws Exception {
    CannedTransport transport = new CannedTransport(loadFixture("chain-preview.json"));
    SentryChainClient client =
        new SentryChainClient("https://sentry-api.kalxas.com", "Basic a2FseGFzOmJldGE=", transport);

    client.fetch("preview", 30);

    assertTrue(
        transport.lastUri.toString().contains("network=preview"), transport.lastUri.toString());
    assertTrue(transport.lastUri.toString().contains("minutes=30"), transport.lastUri.toString());
    assertEquals("Basic a2FseGFzOmJldGE=", transport.lastHeaders.get("Authorization"));
  }

  @Test
  void clampsMinutesToTheAcceptedRange() throws Exception {
    CannedTransport transport = new CannedTransport(loadFixture("chain-preview.json"));
    SentryChainClient client =
        new SentryChainClient("https://sentry-api.kalxas.com", "Basic x", transport);

    client.fetch("preview", 0);
    assertTrue(transport.lastUri.toString().contains("minutes=1"), transport.lastUri.toString());

    client.fetch("preview", 10_000);
    assertTrue(transport.lastUri.toString().contains("minutes=360"), transport.lastUri.toString());
  }

  // ---------------------------------------------------------------------------------------------
  // Negative: malformed JSON and non-200 both map to SentryChainException.
  // ---------------------------------------------------------------------------------------------

  @Test
  void malformedJsonThrowsSentryChainException() {
    CannedTransport transport = new CannedTransport("{not valid json");
    SentryChainClient client =
        new SentryChainClient("https://sentry-api.kalxas.com", "Basic x", transport);

    assertThrows(SentryChainException.class, () -> client.fetch("preview", 30));
  }

  @Test
  void unexpectedShapeThrowsSentryChainException() {
    // Valid JSON, but missing the required fields entirely.
    CannedTransport transport = new CannedTransport("{\"unexpected\":true}");
    SentryChainClient client =
        new SentryChainClient("https://sentry-api.kalxas.com", "Basic x", transport);

    assertThrows(SentryChainException.class, () -> client.fetch("preview", 30));
  }

  @Test
  void nonTwoHundredTransportFailureThrowsSentryChainException() {
    SentryChainClient client =
        new SentryChainClient(
            "https://sentry-api.kalxas.com",
            "Basic x",
            new FailingTransport("HTTP 401 fetching /v1/chain"));

    assertThrows(SentryChainException.class, () -> client.fetch("preview", 30));
  }

  // ---------------------------------------------------------------------------------------------
  // defaults() wiring
  // ---------------------------------------------------------------------------------------------

  @Test
  void defaultsWiresTheProductionBaseUrlAndFallbackAuthHeader() {
    // No network call — defaults() must not throw, and the constants it falls back to (absent
    // SENTRY_API_BASIC_AUTH) must match the verified-live endpoint + beta-gate literal.
    assertEquals("https://sentry-api.kalxas.com", SentryChainClient.DEFAULT_BASE_URL);
    assertEquals("Basic a2FseGFzOmJldGE=", SentryChainClient.DEFAULT_AUTH_HEADER);
    assertEquals(
        "kalxas:beta",
        new String(
            java.util.Base64.getDecoder().decode("a2FseGFzOmJldGE="), StandardCharsets.UTF_8));
    assertTrue(SentryChainClient.defaults() != null);
  }
}
