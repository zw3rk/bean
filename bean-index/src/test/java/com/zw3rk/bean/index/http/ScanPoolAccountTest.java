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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.http.scan.ScanAccountApi;
import com.zw3rk.bean.index.http.scan.ScanPoolApi;
import com.zw3rk.bean.index.http.scan.ScanStubs;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.AccountView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.CurrentPoolView;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** cardanoscan pool + reward-account reshapers (Phase 4): registry + real live stake / rewards. */
final class ScanPoolAccountTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;

  private final byte[] poolA = Fixtures.hash28(0x0B);
  private final byte[] poolB = Fixtures.hash28(0x0C);
  private final byte[] vrf = Fixtures.hash32(0x0C);
  private final byte[] owner = Fixtures.hash28(0x77);
  private final byte[] delegator = Fixtures.hash28(0x99);
  private final Credential delegatorCred = Credential.keyHash(delegator);

  private static byte[] rewardAccount(byte[] hash28) {
    byte[] r = new byte[29];
    r[0] = (byte) 0xE0; // stake-key reward address, testnet
    System.arraycopy(hash28, 0, r, 1, 28);
    return r;
  }

  private static byte[] baseAddress(byte[] stakeHash28) {
    byte[] a = new byte[57];
    a[0] = 0x00;
    Arrays.fill(a, 1, 29, (byte) 0x11);
    System.arraycopy(stakeHash28, 0, a, 29, 28);
    return a;
  }

  private Cert.PoolRegister registration(byte[] poolId) {
    return new Cert.PoolRegister(
        poolId,
        vrf,
        new Cert.PoolRegister.MetadataRef("https://pool.example/meta.json", Fixtures.hash32(0x0F)),
        1_000_000L,
        340L,
        0.03,
        rewardAccount(owner),
        List.of(owner),
        List.of("1.2.3.4:3001", "relay.example"));
  }

  /**
   * LedgerProjection with pools A/B registered, delegator→A, and B scheduled to retire at epoch
   * 500.
   */
  private LedgerProjection registry() {
    LedgerProjection ledger = new LedgerProjection();
    ledger.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(0x10, List.of(registration(poolA), registration(poolB)))))));
    ledger.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(
                        0x20,
                        List.of(
                            new Cert.DelegStaking(
                                delegatorCred, new Cert.Delegatee.Stake(poolA))))))));
    ledger.apply(
        new IngestBlock(
            Fixtures.point(300, 0xC3),
            3,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(0x30, List.of(new Cert.PoolRetire(poolB, 500L)))))));
    return ledger;
  }

  /** Accounting projection: pool A + delegator with 5 ADA UTxO stake and a 1000-lovelace reward. */
  private LedgerAccountingProjection accounting() {
    LedgerState ls = new LedgerState();
    ls.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(delegatorCred),
            List.of(),
            List.of(new PoolRegistration(poolA, vrf, pp())),
            List.of()));
    ls.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(delegatorCred, poolA)),
            List.of(),
            List.of(),
            List.of(),
            List.of()));
    ls.applyTransaction(
        new Transaction(
            Fixtures.hash32(0xD1),
            List.of(),
            List.of(
                new Transaction.Output(baseAddress(delegator), Transaction.Value.ada(5_000_000L))),
            0L));
    ls.seedRewards(Map.of(delegatorCred, 1_000L));
    ls.seedPots(new Pots(0L, 1_000_000L, 0L)); // reserves → circulation
    return new LedgerAccountingProjection(ls, s -> s / 86_400L, MAX_SUPPLY, 8);
  }

  private static PoolParameters pp() {
    return new PoolParameters(
        1_000L, 340L, Ratio.of(3, 100), Credential.keyHash(new byte[28]), List.of());
  }

  @Test
  void poolDetailHasRegistryAndLiveStake() {
    ScanPoolApi api = new ScanPoolApi(registry(), accounting(), 100);
    String a = api.pool(poolA).orElseThrow();
    assertTrue(a.contains("\"poolId\":\"pool1"), a);
    assertTrue(a.contains("\"declaredPledge\":1000000"), a);
    assertTrue(a.contains("\"cost\":340"), a);
    assertTrue(a.contains("\"vrfKeyHash\":\"" + HEX.formatHex(vrf) + "\""), a);
    assertTrue(a.contains("\"status\":\"registered\""), a);
    assertTrue(a.contains("https://pool.example/meta.json"), a);
    assertTrue(a.contains("\"relay.example\""), a);
    assertTrue(a.contains("\"delegatorCount\":1"), a);
    // Live stake — the current ledger state: 5 ADA UTxO + 1000 reward delegated to the pool.
    assertTrue(a.contains("\"liveStake\":5001000"), a);
    // Active stake — the frozen SET snapshot; null here because no snapshots are seeded in this
    // fixture (exercised with a seeded set snapshot in poolServesSetSnapshotActiveStakeAndPledge).
    assertTrue(a.contains("\"activeStake\":null"), a);
    // Active pledge — the owner (0x77) does not delegate to this pool here, so nothing backs it.
    assertTrue(a.contains("\"activePledge\":0"), a);
    assertTrue(a.contains("\"saturationLevel\":"), a); // real (a tiny fraction of a saturated pool)
    assertTrue(a.contains("\"currentEpochBlocks\":0"), a); // #22: served (this pool made no blocks)
    assertTrue(a.contains("\"lifetimeBlocks\":0"), a); // #22: served
    // #76: served from the accounting projection; 0 here — this σ-rotation fixture computes no
    // reward update, so no rewards are ever attributed (was a null stub before task #76).
    assertTrue(a.contains("\"lifetimeRewards\":0"), a);

    // Pool B is scheduled to retire.
    String b = api.pool(poolB).orElseThrow();
    assertTrue(b.contains("\"status\":\"retiring\""), b);
    assertTrue(b.contains("\"retiringEpoch\":500"), b);
  }

  @Test
  void poolStatsAreStubbedWithoutAccounting() {
    ScanPoolApi api = new ScanPoolApi(registry(), null, 0);
    String a = api.pool(poolA).orElseThrow();
    assertTrue(a.contains("\"liveStake\":null"), a); // no accounting → all stake fields stubbed
    assertTrue(a.contains("\"activeStake\":null"), a);
    assertTrue(a.contains("\"activePledge\":null"), a);
    assertTrue(a.contains("\"saturationLevel\":null"), a);
    assertTrue(
        a.contains("\"currentEpochBlocks\":null"), a); // no accounting → block counts stubbed
    assertTrue(a.contains("\"lifetimeBlocks\":null"), a);
    assertTrue(
        a.contains("\"lifetimeRewards\":null"), a); // #76: null only when no accounting wired
    assertTrue(a.contains("\"delegatorCount\":1"), a); // registry still works
  }

  @Test
  void rewardAccountHasDelegationAndRewards() {
    ScanAccountApi api = new ScanAccountApi(registry(), accounting());
    String r = api.account(rewardAccount(delegator));
    assertTrue(r.contains("\"rewardAddress\":\"stake"), r);
    assertTrue(r.contains("\"delegatedPool\":\"pool1"), r);
    // status = registered: the accounting projection's LedgerState folded the delegator's reg_cert
    // (registered ⇔ cred ∈ dom(rewards)), so we serve it from the registered-stake set.
    assertTrue(r.contains("\"status\":\"registered\""), r);
    assertTrue(r.contains("\"stake\":5001000"), r); // 5 ADA UTxO + 1000 reward (genuinely derived)
    assertTrue(r.contains("\"rewardsAvailable\":1000"), r);
    assertTrue(r.contains("\"rewardsWithdrawn\":null"), r); // history stubbed
  }

  @Test
  void ownerNeutralAccountViewPreservesCredentialKindAndAccounting() {
    LedgerAccountingProjection accounting = accounting();

    var key =
        new com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Credential(
            false, delegator);
    AccountView registered = accounting.account(key);
    assertEquals(key, registered.credential());
    assertTrue(registered.registered());
    assertEquals(5_000_000L, registered.utxoStake());
    assertEquals(1_000L, registered.rewards());

    var script =
        new com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Credential(
            true, Fixtures.hash28(0x55));
    AccountView unknown = accounting.account(script);
    assertEquals(script, unknown.credential());
    assertFalse(unknown.registered());
    assertEquals(0L, unknown.utxoStake());
    assertEquals(0L, unknown.rewards());
  }

  /**
   * Negative side: with no accounting wired, {@code status} (and stake / rewards) is honestly
   * {@code null} — the registered-stake set lives on the accounting projection's LedgerState, which
   * is absent here. Never a fabricated {@code false}/{@code true} the old delegation heuristic
   * produced.
   */
  @Test
  void rewardAccountStatusIsNullEvenWithNoDelegationOrFunds() {
    // Fresh registry (pools only) + no accounting: this credential has no delegation/rewards/UTxO.
    ScanAccountApi api = new ScanAccountApi(registry(), null);
    String r = api.account(rewardAccount(Fixtures.hash28(0x55)));
    assertTrue(r.contains("\"delegatedPool\":null"), r); // genuinely not delegated
    assertTrue(r.contains("\"status\":null"), r); // no accounting wired → honest null, not false
    assertTrue(r.contains("\"stake\":null"), r); // no accounting wired → stubbed
    assertTrue(r.contains("\"rewardsAvailable\":null"), r);
  }

  /**
   * {@code status} is served from the accounting projection's registered-stake set: a folded {@code
   * reg_cert} ⇒ {@code registered}; a credential the projection never registered ⇒ {@code
   * deregistered} (cardano-ledger: registered ⇔ cred ∈ dom(rewards)).
   */
  @Test
  void rewardAccountStatusServedFromRegistrationSet() {
    ScanAccountApi api = new ScanAccountApi(registry(), accounting());
    // delegatorCred's reg_cert was folded in accounting() ⇒ registered.
    assertTrue(api.account(rewardAccount(delegator)).contains("\"status\":\"registered\""));
    // A credential the projection never registered ⇒ deregistered (not in dom(rewards)).
    String other = api.account(rewardAccount(Fixtures.hash28(0x55)));
    assertTrue(other.contains("\"status\":\"deregistered\""), other);
  }

  @Test
  void poolAndAccountRoutesResolveAndGuard() throws Exception {
    HttpClient client = HttpClient.newHttpClient();
    LedgerProjection ledger = registry();
    LedgerAccountingProjection acct = accounting();
    try (CardanoscanHttpServer s =
        new CardanoscanHttpServer(new InMemoryIndex(), null, ledger, acct, null, 0, null, 100)) {
      String base = "http://127.0.0.1:" + s.start(0);
      assertTrue(
          get(client, base, "/pool/" + HEX.formatHex(poolA)).contains("\"liveStake\":5001000"));
      assertTrue(get(client, base, "/api/v1/pool/list").contains(HEX.formatHex(poolA)));
      assertTrue(
          get(client, base, "/stakeKey/" + CardanoAddress.toBech32(rewardAccount(delegator)))
              .contains("\"delegatedPool\":\"pool1"));
      assertEquals(404, status(client, base, "/pool/" + "00".repeat(28)));
    }
    // A server with no ledger projection → pool routes are 503.
    try (CardanoscanHttpServer noLedger = new CardanoscanHttpServer(new InMemoryIndex(), null)) {
      String base = "http://127.0.0.1:" + noLedger.start(0);
      assertEquals(503, status(client, base, "/api/v1/pool/list"));
    }
  }

  /**
   * The frozen SET-snapshot active stake and the active pledge are served, and are distinct from
   * the live stake. Driven through a fixture whose set snapshot, owner delegation and live UTxO are
   * known by construction so every value is hand-computable.
   */
  @Test
  void poolServesSetSnapshotActiveStakeAndPledge() {
    Credential ownerCred = Credential.keyHash(owner);
    // Registry: pool A owned by ownerCred, so activePledge attributes the owner's stake to it.
    LedgerProjection reg = new LedgerProjection();
    Cert.PoolRegister r =
        new Cert.PoolRegister(
            poolA,
            vrf,
            new Cert.PoolRegister.MetadataRef(
                "https://pool.example/meta.json", Fixtures.hash32(0x0F)),
            1_000_000L,
            340L,
            0.03,
            rewardAccount(owner),
            List.of(owner),
            List.of("relay.example"));
    reg.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(Fixtures.btxStateEvents(Fixtures.txCerts(0x10, List.of(r))))));

    // Accounting: pool A registered; owner + delegator both registered and delegating to A.
    LedgerState ls = new LedgerState();
    PoolParameters owned =
        new PoolParameters(
            1_000L, 340L, Ratio.of(3, 100), Credential.keyHash(new byte[28]), List.of(ownerCred));
    ls.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(ownerCred, delegatorCred),
            List.of(),
            List.of(new PoolRegistration(poolA, vrf, owned)),
            List.of()));
    ls.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(ownerCred, poolA), new PoolDelegation(delegatorCred, poolA)),
            List.of(),
            List.of(),
            List.of(),
            List.of()));
    // Live UTxO: owner 10 ADA, delegator 20 ADA.
    ls.applyTransaction(
        new Transaction(
            Fixtures.hash32(0xE1),
            List.of(),
            List.of(new Transaction.Output(baseAddress(owner), Transaction.Value.ada(10_000_000L))),
            0L));
    ls.applyTransaction(
        new Transaction(
            Fixtures.hash32(0xE2),
            List.of(),
            List.of(
                new Transaction.Output(baseAddress(delegator), Transaction.Value.ada(20_000_000L))),
            0L));
    ls.seedRewards(Map.of(ownerCred, 500L, delegatorCred, 1_000L));
    long reserves = 5_000_000_000_000_000L; // circulation = MAX_SUPPLY − reserves = 40e15
    ls.seedPots(new Pots(0L, reserves, 0L));
    // Frozen SET snapshot: DIFFERENT (smaller) stake than live, so activeStake != liveStake.
    StakeSnapshot set =
        new StakeSnapshot(
            Map.of(ownerCred, 3_000_000L, delegatorCred, 4_000_000L),
            Map.of(ownerCred, poolA, delegatorCred, poolA));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, set, empty, 0L); // poolDistributionForEpoch(0) = distributionOf(set)
    ls.seedRewardParams(new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 100L));
    LedgerAccountingProjection acct =
        new LedgerAccountingProjection(ls, s -> s / 86_400L, MAX_SUPPLY, 8);

    // The temporary bean-index wrapper delegates this exact accounting-only view to the provider.
    // Pool registration/params/owners/retirement remain sourced from the C1 registry above.
    CurrentPoolView current = acct.currentPool(poolA).orElseThrow();
    assertArrayEquals(poolA, current.poolId());
    assertEquals(30_001_500L, current.delegatedStake());
    assertEquals(10_000_500L, current.ownerDelegatedStake());
    assertEquals(7_000_000L, current.setSnapshotStake().orElseThrow());
    assertEquals(100L, current.optimalPoolCount().orElseThrow());

    ScanPoolApi api = new ScanPoolApi(reg, acct, 100);
    String a = api.pool(poolA).orElseThrow();
    // liveStake = (10 ADA + 500) + (20 ADA + 1000) = 30_001_500 (current ledger state).
    assertTrue(a.contains("\"liveStake\":30001500"), a);
    // activeStake = the SET snapshot sum for pool A = 3_000_000 + 4_000_000 = 7_000_000.
    assertTrue(a.contains("\"activeStake\":7000000"), a);
    // activePledge = the owner's live stake delegating to pool A = 10 ADA + 500 = 10_000_500.
    assertTrue(a.contains("\"activePledge\":10000500"), a);
    // saturationLevel = liveStake / (circulation / k), circulation = MAX_SUPPLY − reserves.
    double saturationPoint = (MAX_SUPPLY - reserves) / 100.0;
    assertTrue(
        a.contains("\"saturationLevel\":\"" + Double.toString(30_001_500 / saturationPoint) + "\""),
        a);
  }

  /**
   * Stub-registry parity: the now-served pool/reward-account fields stay registered (they carry a
   * JSON null only when accounting is absent), but their reasons are refreshed to describe what
   * serves them — no stale "needs …/not tracked" text. {@code pool.lifetimeRewards} is now served
   * too (task&nbsp;#76), so it is <em>removed</em> from the registry entirely.
   */
  @Test
  void stubRegistryRefreshedForServedPoolAndAccountFields() {
    String stubs = ScanStubs.notesJson();
    for (String key :
        List.of(
            "pool.liveStake",
            "pool.activeStake",
            "pool.activePledge",
            "pool.saturationLevel",
            "rewardAccount.status",
            "rewardAccount.stake",
            "rewardAccount.rewardsAvailable",
            "network.reserves",
            "network.treasury",
            "network.circulatingSupply")) {
      assertTrue(stubs.contains("\"" + key + "\""), "stub registry missing " + key);
      assertTrue(
          ScanStubs.reason(key).contains("served"),
          key + " reason not refreshed: " + ScanStubs.reason(key));
    }
    // pool.lifetimeRewards is served now (task #76) — it must no longer be listed as a null stub.
    assertFalse(stubs.contains("\"pool.lifetimeRewards\""), stubs);
    assertFalse(
        ScanStubs.registeredKeys().contains("pool.lifetimeRewards"),
        "pool.lifetimeRewards should be un-registered once served");
  }

  private static String get(HttpClient client, String base, String path) throws Exception {
    return client
        .send(
            HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
            HttpResponse.BodyHandlers.ofString())
        .body();
  }

  private static int status(HttpClient client, String base, String path) throws Exception {
    return client
        .send(
            HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
            HttpResponse.BodyHandlers.ofString())
        .statusCode();
  }
}
