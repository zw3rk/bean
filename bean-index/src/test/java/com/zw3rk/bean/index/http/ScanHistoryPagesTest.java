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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.EpochHistory;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.LedgerAccountingHistory;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.http.scan.ScanAccountApi;
import com.zw3rk.bean.index.http.scan.ScanEpochApi;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The cardanoscan HISTORICAL pages: a past (settled) epoch serves its retained aggregates from
 * {@link LedgerAccountingHistory}, and a reward account serves its per-epoch reward-earned history.
 */
final class ScanHistoryPagesTest {

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;

  private static byte[] hash28(int b) {
    byte[] a = new byte[28];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] rewardAccount(int b) {
    byte[] r = new byte[29];
    r[0] = (byte) 0xE0; // stake-key reward address, testnet
    System.arraycopy(hash28(b), 0, r, 1, 28);
    return r;
  }

  private static Credential cred(int b) {
    return Credential.keyHash(hash28(b));
  }

  /** An accounting projection parked at epoch 302 (so 300/301 are past), with a reward balance. */
  private static LedgerAccountingProjection accountingAtEpoch302() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 302L);
    ls.seedPots(new Pots(10L, 20L, 0L));
    ls.seedRewards(Map.of(cred(0x99), 1_234L)); // rewardsAvailable for the history endpoint
    return new LedgerAccountingProjection(ls, s -> s / 86_400L, MAX_SUPPLY, 8);
  }

  /** A history store with epoch 300 aggregates + per-credential reward deltas for 300 and 302. */
  private static LedgerAccountingHistory history() {
    LedgerAccountingHistory h = new LedgerAccountingHistory(8);
    h.record(
        new EpochHistory(
            300,
            new Pots(1_000L, 2_000L, 50L),
            5_000L,
            2,
            999L,
            Map.of("aa", 3_000L, "bb", 2_000L),
            Map.of("aa", 3L, "bb", 1L),
            42L), // txCount (task #21)
        Map.of(cred(0x99), 40L));
    h.record(
        new EpochHistory(302, new Pots(1L, 2L, 0L), 0L, 0, 0L, Map.of(), Map.of()),
        Map.of(cred(0x99), 50L)); // 302 is 'current' for the projection → not served as past
    return h;
  }

  @Test
  void pastEpochServesRetainedAggregates() {
    ScanEpochApi api = new ScanEpochApi(accountingAtEpoch302(), history());
    String e = api.epoch(300); // strictly below current (302) ⇒ served from history
    assertTrue(e.contains("\"epoch\":300"), e);
    assertTrue(e.contains("\"isCurrent\":false"), e);
    assertTrue(e.contains("\"activeStake\":5000"), e);
    assertTrue(e.contains("\"poolCount\":2"), e);
    assertTrue(e.contains("\"blockCount\":4"), e); // Σ blocksPerPool
    assertTrue(e.contains("\"fees\":50"), e);
    assertTrue(e.contains("\"rewards\":999"), e);
    assertTrue(e.contains("\"txCount\":42"), e); // #21: retained per-epoch tx count
    assertTrue(e.contains("\"startTime\":null"), e); // no genesis wall-clock wired here
  }

  @Test
  void currentAndUnretainedEpochsStayOnTheLivePath() {
    ScanEpochApi api = new ScanEpochApi(accountingAtEpoch302(), history());
    // The current epoch (302) is live even though the store also happens to hold a 302 entry.
    String cur = api.epoch(302);
    assertTrue(cur.contains("\"isCurrent\":true"), cur);
    assertTrue(cur.contains("\"blockCount\":null"), cur); // live path stubs aggregates
    // A past epoch with no retained snapshot falls back to the live-distribution stub (no crash).
    String gap = api.epoch(250);
    assertTrue(gap.contains("\"activeStake\":null"), gap);
    assertTrue(gap.contains("\"blockCount\":null"), gap);
  }

  @Test
  void rewardAccountHistoryListsPerEpochRewards() {
    ScanAccountApi api =
        new ScanAccountApi(new LedgerProjection(), accountingAtEpoch302(), history());
    String r = api.rewardHistory(rewardAccount(0x99));
    assertTrue(r.contains("\"rewardAddress\":\"stake"), r);
    assertTrue(r.contains("\"epoch\":300"), r);
    assertTrue(r.contains("\"reward\":40"), r);
    assertTrue(r.contains("\"cumulativeReward\":40"), r);
    assertTrue(r.contains("\"epoch\":302"), r);
    assertTrue(r.contains("\"reward\":50"), r);
    assertTrue(r.contains("\"cumulativeReward\":90"), r); // running total over the window
    assertTrue(r.contains("\"rewardsAvailable\":1234"), r); // live balance
    assertTrue(r.contains("\"rewardsWithdrawn\":null"), r); // still stubbed

    // An account that never earned ⇒ an empty (but stable) history array.
    String none = api.rewardHistory(rewardAccount(0x77));
    assertTrue(none.contains("\"history\":[]"), none);
  }

  @Test
  void rewardHistoryEmptyWithoutAStore() {
    ScanAccountApi api = new ScanAccountApi(new LedgerProjection(), accountingAtEpoch302(), null);
    String r = api.rewardHistory(rewardAccount(0x99));
    assertTrue(r.contains("\"history\":[]"), r);
  }

  @Test
  void historyRoutesResolveOnTheServer() throws Exception {
    HttpClient client = HttpClient.newHttpClient();
    try (CardanoscanHttpServer s =
        new CardanoscanHttpServer(
            new InMemoryIndex(),
            null,
            new LedgerProjection(),
            accountingAtEpoch302(),
            history(),
            null,
            0,
            null,
            100)) {
      String base = "http://127.0.0.1:" + s.start(0);
      assertTrue(get(client, base, "/epoch/300").contains("\"activeStake\":5000"));
      String bech = CardanoAddress.toBech32(rewardAccount(0x99));
      assertTrue(
          get(client, base, "/api/v1/rewardAccount/history?rewardAddress=" + bech)
              .contains("\"reward\":40"));
      // The `/rewards` suffix is routed to the history, not swallowed by the generic /stakeKey/.
      String viaWeb = get(client, base, "/stakeKey/" + bech + "/rewards");
      assertTrue(viaWeb.contains("\"cumulativeReward\":90"), viaWeb);
      assertFalse(
          viaWeb.contains("\"delegatedPool\""), viaWeb); // it is the history shape, not /account
    }
  }

  private static String get(HttpClient client, String base, String path) throws Exception {
    return client
        .send(
            HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
            HttpResponse.BodyHandlers.ofString())
        .body();
  }
}
