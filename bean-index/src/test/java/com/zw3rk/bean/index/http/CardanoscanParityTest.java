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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.EpochSlots;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.LedgerProjection;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The cardanoscan.io parity manifest, executed. {@link #COVERED} is the machine-readable list of
 * the cardanoscan REST + web routes the {@link CardanoscanHttpServer} serves; the test asserts
 * every one <b>resolves</b> (never the catch-all {@code {"error":"not found"}}), and that a
 * representative gap ({@link #NOT_WIRED}) is honestly the catch-all 404. It also asserts the stub
 * registry documents the key null-stubbed fields. Mirrors the Koios parity manifest
 * (cloud/sentry-api-cf/test), but native to the JVM surface. See
 * lode/research/indexer/cardanoscan-parity.md.
 */
final class CardanoscanParityTest {

  private static final String CATCH_ALL = "{\"error\":\"not found\"}";
  private static final String HASH64 = "0".repeat(64);
  private static final String POLICY56 = "0".repeat(56);
  private static final String ACCOUNT58 = "e0" + "0".repeat(56); // 29-byte reward account (key)
  private static final String ACTION = HASH64 + "%230"; // txId#0, url-encoded

  /**
   * Every cardanoscan route the server serves (its wiring is asserted — content is exercised
   * elsewhere).
   */
  private static final List<String> COVERED =
      List.of(
          "/api/v1/health",
          "/api/v1/_meta/stubs",
          // Block
          "/api/v1/block?blockHash=" + HASH64,
          "/api/v1/block/latest",
          "/block/" + HASH64,
          // Transaction
          "/api/v1/transaction?hash=" + HASH64,
          "/transaction/" + HASH64,
          // Address
          "/api/v1/address/balance?address=" + POLICY56,
          "/api/v1/utxo/list?paymentAddress=" + POLICY56,
          "/address/" + POLICY56,
          // Asset / token
          "/api/v1/asset?assetId=" + POLICY56,
          "/api/v1/asset/list/byPolicyId?policyId=" + POLICY56,
          "/api/v1/asset/holders/byAssetId?assetId=" + POLICY56,
          "/token/" + POLICY56,
          "/tokenPolicy/" + POLICY56,
          "/tokenHolders/" + POLICY56,
          // Pool
          "/api/v1/pool/list",
          "/api/v1/pool?poolId=" + POLICY56,
          "/pool/" + POLICY56,
          // Reward account / stake key
          "/api/v1/rewardAccount?rewardAddress=" + ACCOUNT58,
          "/stakeKey/" + ACCOUNT58,
          // Reward account per-epoch reward history
          "/api/v1/rewardAccount/history?rewardAddress=" + ACCOUNT58,
          "/stakeKey/" + ACCOUNT58 + "/rewards",
          // Governance
          "/api/v1/governance/dRep/list",
          "/api/v1/governance/dRep?dRepId=" + POLICY56,
          "/drep/" + POLICY56,
          "/api/v1/governance/action/list",
          "/api/v1/governance/action?actionId=" + ACTION,
          "/govAction/" + ACTION,
          "/api/v1/votes/byAction?actionId=" + ACTION,
          // Network
          "/api/v1/network/state",
          "/api/v1/network/protocolParams",
          // Epoch
          "/epoch/latest",
          "/api/v1/epoch?epoch=1",
          "/epoch/1");

  /**
   * Representative cardanoscan routes NOT yet wired — documented as the catch-all 404 (the gap).
   */
  private static final List<String> NOT_WIRED =
      List.of("/api/v1/pool/stats?poolId=" + POLICY56, "/api/v1/asset/metadata", "/api/v1/unknown");

  private CardanoscanHttpServer server;
  private String base;
  private HttpClient client;

  @BeforeEach
  void setUp() {
    // A ledger projection (so pool/gov routes resolve) but no block store / accounting: the routes
    // still resolve (503 / stubbed / entity-404), never the catch-all — that is what parity
    // asserts.
    server =
        new CardanoscanHttpServer(
            new InMemoryIndex(),
            null,
            new LedgerProjection(),
            null,
            null,
            0,
            EpochSlots.epochOfNetwork("preview"),
            100);
    base = "http://127.0.0.1:" + server.start(0);
    client = HttpClient.newHttpClient();
  }

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.close();
    }
  }

  private HttpResponse<String> get(String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void everyCoveredRouteIsWired() throws Exception {
    for (String path : COVERED) {
      HttpResponse<String> r = get(path);
      // Wired ⇒ never the catch-all "not found": a recognised route answers 200 / 400 / 503 / an
      // entity-specific 404 ("pool not found"), but never {"error":"not found"}.
      assertNotEquals(CATCH_ALL, r.body(), "route not wired: " + path + " → " + r.body());
    }
  }

  @Test
  void unwiredRoutesAreHonestlyTheCatchAll() throws Exception {
    for (String path : NOT_WIRED) {
      HttpResponse<String> r = get(path);
      assertTrue(
          r.statusCode() == 404 && CATCH_ALL.equals(r.body()),
          "expected the catch-all 404 for the unwired route " + path + " → " + r.body());
    }
  }

  @Test
  void stubRegistryDocumentsTheNullStubbedFields() throws Exception {
    String stubs = get("/api/v1/_meta/stubs").body();
    for (String key :
        List.of(
            "block.timestamp", // block.vrfVKey/opcert crypto are now SERVED (task #36); timestamp
            // isn't
            "asset.metadata",
            "rewardAccount.status", // stake-key registration is not tracked → honest null
            "rewardAccount.rewardsWithdrawn",
            "network.reserves",
            "epoch.aggregates",
            "governance.votingPower")) {
      assertTrue(stubs.contains(key), "stub registry missing " + key);
    }
    // transaction.scriptDataHash is SERVED now (task #65) — re-parsed from the body CBOR — so it
    // must
    // no longer be listed as a null stub.
    assertFalse(
        stubs.contains("transaction.scriptDataHash"),
        "scriptDataHash is served now; drop it from the stub registry");
    // pool.lifetimeRewards is SERVED now (task #76) — the monotone per-pool lifetime rewards
    // accumulator — so it must no longer be listed as a null stub either.
    assertFalse(
        stubs.contains("pool.lifetimeRewards"),
        "pool.lifetimeRewards is served now; drop it from the stub registry");
  }
}
