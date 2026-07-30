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
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Task #35: accounting-derived responses carry a staleness marker so a client can tell whether the
 * served ada-pots / σ / reward balances are current or FROZEN. When the projection degrades (frozen
 * at a consistent-but-stale tip after a fold gap) it keeps serving its values but flips {@code
 * stale} to true and reports the frozen {@code asOf} tip + {@code staleReason}.
 */
final class ScanAccountingStalenessTest {

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final long EPOCH_SLOTS = 86_400L;
  private static final long TIP_SLOT = 300L * EPOCH_SLOTS;
  private static final String BYRON_GENESIS =
      """
      {
        "protocolConsts": { "protocolMagic": 2 },
        "nonAvvmBalances": {},
        "avvmDistr": {}
      }
      """;

  /** A public from-genesis accounting provider folded up to {@link #TIP_SLOT}. */
  private static LedgerAccountingProjection seededProjection() {
    var schedule = new LedgerAccountingProvider.EpochSchedule(0L, 0L, EPOCH_SLOTS, EPOCH_SLOTS);
    var inputs =
        new LedgerAccountingProvider.GenesisInputs(
            BYRON_GENESIS,
            resource("/genesis/preview-shelley-genesis.json"),
            resource("/genesis/preview-alonzo-genesis.json"),
            resource("/genesis/preview-conway-genesis.json"),
            schedule);
    var configuration = new LedgerAccountingProvider.Configuration(MAX_SUPPLY, 20L, EPOCH_SLOTS, 8);
    var identity = LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
    LedgerAccountingProjection proj =
        new LedgerAccountingProjection(
            LedgerAccountingProvider.fromGenesis(identity, configuration, inputs),
            slot -> slot / EPOCH_SLOTS,
            8);
    proj.apply(
        new IngestBlock(new IndexPoint(TIP_SLOT, Fixtures.hash32(0xA1)), 0L, List.of(), 0, 0));
    return proj;
  }

  private static String resource(String name) {
    try (var in = ScanAccountingStalenessTest.class.getResourceAsStream(name)) {
      if (in == null) {
        throw new IllegalStateException("missing test resource " + name);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException failure) {
      throw new IllegalStateException("cannot read test resource " + name, failure);
    }
  }

  @Test
  void healthyAccountingIsNotStale() {
    LedgerAccountingProjection projection = seededProjection();
    String s = new ScanNetworkApi(projection).state();
    assertTrue(s.contains("\"stale\":false"), s);
    assertTrue(s.contains("\"asOf\":" + TIP_SLOT), s); // as-of the live tip
    assertTrue(s.contains("\"staleReason\":null"), s);
    assertTrue(
        s.contains("\"reserves\":" + projection.pots().orElseThrow().reserves()),
        s); // still serving the real provider pots
  }

  @Test
  void degradedAccountingMarksResponsesStaleButKeepsServing() {
    LedgerAccountingProjection proj = seededProjection();
    proj.markDegraded("non-contiguous block 99 after 1 (catch-up landed short)");

    // Network state: stale flagged, frozen tip reported, pots still served (stale-but-consistent).
    String net = new ScanNetworkApi(proj).state();
    assertTrue(net.contains("\"stale\":true"), net);
    assertTrue(net.contains("\"asOf\":" + TIP_SLOT), net);
    assertTrue(net.contains("\"staleReason\":\"non-contiguous block 99 after 1"), net);
    assertTrue(net.contains("\"reserves\":" + proj.pots().orElseThrow().reserves()), net);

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
