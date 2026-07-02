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
package com.zw3rk.bean.index.http.scan;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Task #35: accounting-derived responses carry a staleness marker so a client can tell whether the
 * served ada-pots / σ / reward balances are current or FROZEN. When the projection degrades (frozen
 * at a consistent-but-stale tip after a fold gap) it keeps serving its values but flips {@code
 * stale} to true and reports the frozen {@code asOf} tip + {@code staleReason}.
 */
final class ScanAccountingStalenessTest {

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final long TIP_SLOT = 300L * 86_400L;

  /** A pots-seeded accounting projection folded up to {@link #TIP_SLOT}. */
  private static LedgerAccountingProjection seededProjection() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 300L);
    ls.seedPots(new Pots(5_000L, 2_000L, 0L)); // treasury, reserves, fees
    LedgerAccountingProjection proj =
        new LedgerAccountingProjection(ls, s -> s / 86_400L, MAX_SUPPLY, 8);
    proj.apply(new IngestBlock(new IndexPoint(TIP_SLOT, Fixtures.hash32(0xA1)), 1, List.of()));
    return proj;
  }

  @Test
  void healthyAccountingIsNotStale() {
    String s = new ScanNetworkApi(seededProjection(), null).state();
    assertTrue(s.contains("\"stale\":false"), s);
    assertTrue(s.contains("\"asOf\":" + TIP_SLOT), s); // as-of the live tip
    assertTrue(s.contains("\"staleReason\":null"), s);
    assertTrue(s.contains("\"reserves\":2000"), s); // still serving the real pots
  }

  @Test
  void degradedAccountingMarksResponsesStaleButKeepsServing() {
    LedgerAccountingProjection proj = seededProjection();
    proj.markDegraded("non-contiguous block 99 after 1 (catch-up landed short)");

    // Network state: stale flagged, frozen tip reported, pots still served (stale-but-consistent).
    String net = new ScanNetworkApi(proj, null).state();
    assertTrue(net.contains("\"stale\":true"), net);
    assertTrue(net.contains("\"asOf\":" + TIP_SLOT), net);
    assertTrue(net.contains("\"staleReason\":\"non-contiguous block 99 after 1"), net);
    assertTrue(net.contains("\"reserves\":2000"), net);

    // Epoch reshaper carries the same marker.
    String epoch = new ScanEpochApi(proj).epoch(proj.currentEpoch());
    assertTrue(epoch.contains("\"stale\":true"), epoch);

    // Reward-account reshaper carries the same marker (empty ledger projection is fine here).
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    String acct = new ScanAccountApi(new LedgerProjection(), proj).account(rewardAccount);
    assertTrue(acct.contains("\"stale\":true"), acct);
    assertTrue(acct.contains("\"asOf\":" + TIP_SLOT), acct);
  }

  @Test
  void absentAccountingIsNotStaleAndAsOfIsNull() {
    // The shared helper is schema-stable even with no accounting wired.
    Json.Obj o = Json.obj();
    ScanJson.accountingStaleness(o, null);
    String s = o.build();
    assertTrue(s.contains("\"stale\":false"), s);
    assertTrue(s.contains("\"asOf\":null"), s);
    assertTrue(s.contains("\"staleReason\":null"), s);
  }
}
