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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.cnt.Bech32;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Koios-parity pool-registry routes ({@code /pool/*}, {@code /pools}) served from {@link
 * LedgerProjection} (WS-1, lode/plan/koios-parity-roadmap.md). Positive: pool_info (by hex +
 * bech32), pool_list, pool_delegators, pool_updates, pool_retirements. Negative: unknown pool 404,
 * malformed id 400, and a "ledger not enabled" 400 when the server is wired without a projection.
 */
final class RichHttpServerPoolTest {

  private static final HexFormat HEX = HexFormat.of();

  private final byte[] poolA = com.zw3rk.bean.index.Fixtures.hash28(0x0B);
  private final byte[] poolB = com.zw3rk.bean.index.Fixtures.hash28(0x0C);
  private final byte[] vrf = com.zw3rk.bean.index.Fixtures.hash32(0x0C);
  private final byte[] owner = com.zw3rk.bean.index.Fixtures.hash28(0x77);
  private final byte[] delegator = com.zw3rk.bean.index.Fixtures.hash28(0x99);
  private final byte[] reward = rewardAccount();
  private final String poolAHex = HEX.formatHex(poolA);

  private RichHttpServer server;
  private String base;
  private HttpClient client;

  private static byte[] rewardAccount() {
    byte[] r = new byte[29];
    r[0] = (byte) 0xE0; // stake-key reward address, testnet (high nibble 14 → stake_test1…)
    for (int i = 1; i < 29; i++) {
      r[i] = 0x44;
    }
    return r;
  }

  private Cert.PoolRegister registration(byte[] poolId) {
    return new Cert.PoolRegister(
        poolId,
        vrf,
        new Cert.PoolRegister.MetadataRef(
            "https://pool.example/meta.json", com.zw3rk.bean.index.Fixtures.hash32(0x0F)),
        1_000_000L,
        340L,
        0.03,
        reward,
        List.of(owner),
        List.of("1.2.3.4:3001", "relay.example"));
  }

  @BeforeEach
  void setUp() throws Exception {
    LedgerProjection ledger = new LedgerProjection();
    // Block 1: register two pools.
    ledger.apply(
        new IngestBlock(
            com.zw3rk.bean.index.Fixtures.point(100, 0xA1),
            1,
            List.of(
                com.zw3rk.bean.index.Fixtures.btxStateEvents(
                    com.zw3rk.bean.index.Fixtures.txCerts(
                        0x10, List.of(registration(poolA), registration(poolB)))))));
    // Block 2: delegate one stake credential to pool A.
    ledger.apply(
        new IngestBlock(
            com.zw3rk.bean.index.Fixtures.point(200, 0xB2),
            2,
            List.of(
                com.zw3rk.bean.index.Fixtures.btxStateEvents(
                    com.zw3rk.bean.index.Fixtures.txCerts(
                        0x20,
                        List.of(
                            new Cert.DelegStaking(
                                Credential.keyHash(delegator),
                                new Cert.Delegatee.Stake(poolA))))))));
    // Block 3: schedule pool B for retirement.
    ledger.apply(
        new IngestBlock(
            com.zw3rk.bean.index.Fixtures.point(300, 0xC3),
            3,
            List.of(
                com.zw3rk.bean.index.Fixtures.btxStateEvents(
                    com.zw3rk.bean.index.Fixtures.txCerts(
                        0x30, List.of(new Cert.PoolRetire(poolB, 500L)))))));

    server = new RichHttpServer(new InMemoryIndex(), null, null, ledger);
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
  void poolInfoByHexAndBech32() throws Exception {
    HttpResponse<String> r = get("/pool/" + poolAHex);
    assertEquals(200, r.statusCode());
    String b = r.body();
    assertTrue(b.contains("\"pledge\":1000000"), b);
    assertTrue(b.contains("\"fixed_cost\":340"), b);
    assertTrue(b.contains("\"margin\":\"0.03\""), b);
    assertTrue(b.contains("\"vrf_key_hash\":\"" + HEX.formatHex(vrf) + "\""), b);
    assertTrue(b.contains("\"pool_id_bech32\":\"pool1"), b);
    assertTrue(b.contains("https://pool.example/meta.json"), b);
    assertTrue(b.contains("\"relay.example\""), b);
    assertTrue(b.contains("\"active\":true"), b);
    assertTrue(b.contains("\"reward_account\":\"stake"), b);

    // The same pool resolves by its bech32 id.
    String bech = Bech32.encode("pool", poolA);
    assertEquals(200, get("/pool/" + bech).statusCode());
  }

  @Test
  void poolListHasBothPools() throws Exception {
    HttpResponse<String> r = get("/pools");
    assertEquals(200, r.statusCode());
    assertTrue(r.body().contains(poolAHex), r.body());
    assertTrue(r.body().contains(HEX.formatHex(poolB)), r.body());
  }

  @Test
  void poolDelegatorsListsTheDelegation() throws Exception {
    HttpResponse<String> r = get("/pool/" + poolAHex + "/delegators");
    assertEquals(200, r.statusCode());
    assertTrue(r.body().contains("\"delegator_count\":1"), r.body());
    assertTrue(r.body().contains(HEX.formatHex(delegator)), r.body());
    // Pool B has no delegators.
    assertTrue(
        get("/pool/" + HEX.formatHex(poolB) + "/delegators")
            .body()
            .contains("\"delegator_count\":0"));
  }

  @Test
  void poolUpdatesReturnsCurrentParams() throws Exception {
    HttpResponse<String> r = get("/pool/" + poolAHex + "/updates");
    assertEquals(200, r.statusCode());
    assertTrue(r.body().contains("\"updates\":["), r.body());
    assertTrue(r.body().contains("\"pledge\":1000000"), r.body());
  }

  @Test
  void poolRetirementsListsScheduledPool() throws Exception {
    HttpResponse<String> r = get("/pools/retired");
    assertEquals(200, r.statusCode());
    assertTrue(r.body().contains("\"retiring_epoch\":500"), r.body());
    assertTrue(r.body().contains(HEX.formatHex(poolB)), r.body());
    // Pool A is not retiring.
    assertFalse(r.body().contains(poolAHex), r.body());
  }

  @Test
  void unknownPoolIs404() throws Exception {
    assertEquals(404, get("/pool/" + "00".repeat(28)).statusCode());
    assertEquals(404, get("/pool/" + "00".repeat(28) + "/delegators").statusCode());
    assertEquals(404, get("/pool/" + "00".repeat(28) + "/updates").statusCode());
  }

  @Test
  void malformedPoolIdIs400() throws Exception {
    assertEquals(400, get("/pool/zznothex").statusCode());
  }

  @Test
  void ledgerRoutesAreDisabledWithoutAProjection() throws Exception {
    try (RichHttpServer noLedger = new RichHttpServer(new InMemoryIndex())) {
      String b2 = "http://127.0.0.1:" + noLedger.start(0);
      HttpResponse<String> r =
          client.send(
              HttpRequest.newBuilder(URI.create(b2 + "/pools")).GET().build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(400, r.statusCode());
      assertTrue(r.body().contains("ledger projection is not enabled"), r.body());
    }
  }
}
