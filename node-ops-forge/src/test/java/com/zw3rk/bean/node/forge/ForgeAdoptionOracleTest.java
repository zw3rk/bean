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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.forge.ForgeAdoptionOracle.Request;
import com.zw3rk.bean.node.forge.ForgeAdoptionOracle.Response;
import com.zw3rk.bean.node.forge.ForgeAdoptionOracle.Transport;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * TDD for the {@link ForgeAdoptionOracle} — the <b>authoritative on-chain adoption verdict</b>
 * (task #150) that replaces the proven-broken follow-back {@code ForgeAdoptionTracker} (it reported
 * ~0% where the real chain is preprod 80% / preview 46% / leios 7%). The oracle asks the
 * <em>real</em> chain whether a hash we forged actually settled: preprod/preview via Koios {@code
 * block_info}, leios (magic-164) via KleioScan's canonical-block-by-height.
 *
 * <p>The load-bearing invariant is <b>fail-soft to {@link AdoptionStatus#UNKNOWN}</b> — a transport
 * error, timeout, rate-limit, 5xx, or malformed body must NEVER be reported as {@link
 * AdoptionStatus#ORPHANED}, because a wrong ORPHANED is exactly the defect we are fixing. Every
 * response is injected through the {@link Transport} seam; no test touches the network.
 */
final class ForgeAdoptionOracleTest {

  // A 64-hex-char (32-byte) block hash, the shape bean forges.
  private static final String FORGED_HASH =
      "abc0000000000000000000000000000000000000000000000000000000000def";

  /** A canned transport that returns one fixed response and records the last request it saw. */
  private static final class CannedTransport implements Transport {
    final Response response;
    volatile Request lastRequest;
    final AtomicInteger calls = new AtomicInteger();

    CannedTransport(Response response) {
      this.response = response;
    }

    @Override
    public Response send(Request request) {
      calls.incrementAndGet();
      this.lastRequest = request;
      return response;
    }
  }

  private static ForgeAdoptionOracle koios(String network, Response response) {
    return ForgeAdoptionOracle.forNetwork(network, new CannedTransport(response));
  }

  // ---------------------------------------------------------------------------------------------
  // Koios (preprod / preview) — positive
  // ---------------------------------------------------------------------------------------------

  @Test
  void koiosBlockHeightPresentIsAdopted() {
    Response ok =
        new Response(
            200, "[{\"hash\":\"" + FORGED_HASH + "\",\"epoch_no\":42,\"block_height\":10861342}]");
    assertEquals(AdoptionStatus.ADOPTED, koios("preprod", ok).verdict(10861342, FORGED_HASH));
    assertEquals(AdoptionStatus.ADOPTED, koios("preview", ok).verdict(10861342, FORGED_HASH));
  }

  @Test
  void koiosPostsBlockHashesToTheRightEndpoint() {
    CannedTransport t =
        new CannedTransport(
            new Response(200, "[{\"block_height\":7,\"hash\":\"" + FORGED_HASH + "\"}]"));
    ForgeAdoptionOracle.forNetwork("preprod", t).verdict(7, FORGED_HASH);
    assertEquals("POST", t.lastRequest.method());
    assertTrue(t.lastRequest.url().contains("preprod.koios.rest"), t.lastRequest.url());
    assertTrue(t.lastRequest.url().endsWith("/block_info"), t.lastRequest.url());
    assertEquals(
        "application/json",
        t.lastRequest.headers().get("content-type"),
        t.lastRequest.headers().toString());
    assertTrue(t.lastRequest.body().contains("_block_hashes"), t.lastRequest.body());
    assertTrue(t.lastRequest.body().contains(FORGED_HASH), t.lastRequest.body());
  }

  // ---------------------------------------------------------------------------------------------
  // Koios — negative (absent ⇒ ORPHANED; malformed / error ⇒ UNKNOWN, never ORPHANED)
  // ---------------------------------------------------------------------------------------------

  @Test
  void koiosEmptyArrayIsOrphaned() {
    // A well-formed 200 that simply does not contain the block is the one definitive ORPHANED.
    assertEquals(
        AdoptionStatus.ORPHANED,
        koios("preprod", new Response(200, "[]")).verdict(999, FORGED_HASH));
  }

  @Test
  void koiosMalformedBodyIsUnknownNotOrphaned() {
    // Garbage that is not a JSON array must NOT be read as "no block_height ⇒ ORPHANED".
    assertEquals(
        AdoptionStatus.UNKNOWN,
        koios("preprod", new Response(200, "<html>502 Bad Gateway</html>"))
            .verdict(1, FORGED_HASH));
    assertEquals(
        AdoptionStatus.UNKNOWN, koios("preprod", new Response(200, "")).verdict(1, FORGED_HASH));
  }

  @Test
  void koiosServerErrorIsUnknown() {
    assertEquals(
        AdoptionStatus.UNKNOWN,
        koios("preprod", new Response(500, "internal error")).verdict(1, FORGED_HASH));
    assertEquals(
        AdoptionStatus.UNKNOWN,
        koios("preview", new Response(429, "rate limited")).verdict(1, FORGED_HASH));
  }

  @Test
  void koiosTransportIoExceptionIsUnknown() {
    Transport throwing =
        request -> {
          throw new IOException("connection reset");
        };
    assertEquals(
        AdoptionStatus.UNKNOWN,
        ForgeAdoptionOracle.forNetwork("preprod", throwing).verdict(1, FORGED_HASH));
  }

  // ---------------------------------------------------------------------------------------------
  // KleioScan (leios / magic-164) — hash match ⇒ LANDED (ADOPTED), mismatch ⇒ ORPHANED
  // ---------------------------------------------------------------------------------------------

  @Test
  void kleioScanCanonicalHashMatchIsAdopted() {
    Response ok = new Response(200, "{\"block_no\":51234,\"hash\":\"" + FORGED_HASH + "\"}");
    assertEquals(AdoptionStatus.ADOPTED, koios("leios", ok).verdict(51234, FORGED_HASH));
  }

  @Test
  void kleioScanGetsCanonicalBlockByHeight() {
    CannedTransport t =
        new CannedTransport(new Response(200, "{\"hash\":\"" + FORGED_HASH + "\"}"));
    ForgeAdoptionOracle.forNetwork("leios", t).verdict(51234, FORGED_HASH);
    assertEquals("GET", t.lastRequest.method());
    assertTrue(t.lastRequest.url().contains("kleioscan.com"), t.lastRequest.url());
    assertTrue(t.lastRequest.url().endsWith("/blocks/51234"), t.lastRequest.url());
  }

  @Test
  void kleioScanCanonicalHashMismatchIsOrphaned() {
    String canonical = "ffff000000000000000000000000000000000000000000000000000000000000";
    Response other = new Response(200, "{\"block_no\":51234,\"hash\":\"" + canonical + "\"}");
    assertEquals(AdoptionStatus.ORPHANED, koios("leios", other).verdict(51234, FORGED_HASH));
  }

  @Test
  void kleioScanWhitespaceAroundHashStillMatches() {
    // A pretty-printed body ("hash": "...") must still resolve — the JSON check tolerates spacing.
    Response ok =
        new Response(200, "{\n  \"block_no\": 51234,\n  \"hash\": \"" + FORGED_HASH + "\"\n}");
    assertEquals(AdoptionStatus.ADOPTED, koios("leios", ok).verdict(51234, FORGED_HASH));
  }

  @Test
  void kleioScanMalformedBodyIsUnknown() {
    assertEquals(
        AdoptionStatus.UNKNOWN,
        koios("leios", new Response(200, "not json at all")).verdict(1, FORGED_HASH));
  }

  @Test
  void kleioScanNotFoundIsUnknownNotOrphaned() {
    // No canonical block yet at that height (404) is transient, not a definitive orphan.
    assertEquals(
        AdoptionStatus.UNKNOWN,
        koios("leios", new Response(404, "not found")).verdict(1, FORGED_HASH));
  }

  @Test
  void kleioScanUsesTheMusashiNetworkPath() {
    // WP13: KleioScan renamed the network id leios → musashi at the testnet respin; the old
    // /api/leios/* path 404s ({"error":"unknown_network"}), which left every leios forge verdict
    // UNKNOWN since 2026-07-01 (forge-adoption-authoritative-leios.csv: 468/468 UNKNOWN).
    CannedTransport t =
        new CannedTransport(new Response(200, "{\"hash\":\"" + FORGED_HASH + "\"}"));
    ForgeAdoptionOracle.forNetwork("leios", t).verdict(51234, FORGED_HASH);
    assertTrue(
        t.lastRequest.url().contains("/api/musashi/blocks/51234"), t.lastRequest.url());
  }

  @Test
  void kleioScanErrorBodiesAreUnknownNeverOrphaned() {
    // WP13: a well-formed JSON body WITHOUT a canonical "hash" is non-terminal — the API's error
    // shapes ({"error":"unknown_network"} on a renamed network id, {"error":"not_found"} for a
    // by-height miss) must resolve UNKNOWN. ORPHANED is only ever a canonical block whose hash
    // differs; anything else folded into ORPHANED would be exactly the false-orphan class the
    // oracle exists to prevent.
    assertEquals(
        AdoptionStatus.UNKNOWN,
        koios("leios", new Response(200, "{\"error\":\"unknown_network\"}"))
            .verdict(1, FORGED_HASH));
    assertEquals(
        AdoptionStatus.UNKNOWN,
        koios("leios", new Response(200, "{\"error\":\"not_found\"}")).verdict(1, FORGED_HASH));
  }

  // ---------------------------------------------------------------------------------------------
  // Cross-cutting: hash normalization, retries, dispatch
  // ---------------------------------------------------------------------------------------------

  @Test
  void hashIsNormalizedUppercaseAndPrefix() {
    // Callers may pass 0x-prefixed or uppercase hex; the verdict must still match.
    Response ok = new Response(200, "[{\"block_height\":9,\"hash\":\"" + FORGED_HASH + "\"}]");
    assertEquals(
        AdoptionStatus.ADOPTED,
        koios("preprod", ok).verdict(9, "0x" + FORGED_HASH.toUpperCase(java.util.Locale.ROOT)));
  }

  @Test
  void retriesOnceThenSucceeds() {
    // First attempt throws, second returns a good body — a transient blip must not become UNKNOWN.
    AtomicInteger n = new AtomicInteger();
    Transport flaky =
        request -> {
          if (n.getAndIncrement() == 0) {
            throw new IOException("transient");
          }
          return new Response(200, "[{\"block_height\":3,\"hash\":\"" + FORGED_HASH + "\"}]");
        };
    ForgeAdoptionOracle oracle = ForgeAdoptionOracle.forNetwork("preprod", flaky, 3, Duration.ZERO);
    assertEquals(AdoptionStatus.ADOPTED, oracle.verdict(3, FORGED_HASH));
    assertTrue(n.get() >= 2, "expected a retry, saw " + n.get() + " attempts");
  }

  @Test
  void retriesAreBoundedThenUnknown() {
    AtomicInteger n = new AtomicInteger();
    Transport alwaysDown =
        request -> {
          n.incrementAndGet();
          throw new IOException("down");
        };
    ForgeAdoptionOracle oracle =
        ForgeAdoptionOracle.forNetwork("preprod", alwaysDown, 3, Duration.ZERO);
    assertEquals(AdoptionStatus.UNKNOWN, oracle.verdict(1, FORGED_HASH));
    assertEquals(3, n.get(), "should stop after the bounded attempt budget");
  }

  @Test
  void unknownNetworkIsRejected() {
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class,
        () ->
            ForgeAdoptionOracle.forNetwork(
                "dogecoin", new CannedTransport(new Response(200, "[]"))));
  }

  @Test
  void nullOrBlankHashIsUnknown() {
    assertEquals(
        AdoptionStatus.UNKNOWN, koios("preprod", new Response(200, "[]")).verdict(1, null));
    assertEquals(
        AdoptionStatus.UNKNOWN, koios("preprod", new Response(200, "[]")).verdict(1, "  "));
  }
}
