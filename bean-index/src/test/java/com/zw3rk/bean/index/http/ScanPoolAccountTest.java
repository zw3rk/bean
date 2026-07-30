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
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.AccountView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.CurrentPoolView;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/** cardanoscan pool + reward-account reshapers (Phase 4): registry + real live stake / rewards. */
final class ScanPoolAccountTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final long EPOCH_SLOTS = 86_400L;
  private static final String BYRON_GENESIS_TX_ID =
      "4843cf2e582b2f9ce37600e5ab4cc678991f988f8780fed05407f9537f7712bd";
  private static final String BYRON_GENESIS =
      """
      {
        "protocolConsts": { "protocolMagic": 2 },
        "nonAvvmBalances": {
          "FHnt4NL7yPXvDWHa8bVs73UEUdJd64VxWXSFNqetECtYfTd9TtJguJ14Lu3feth":
            "30000000000000000"
        },
        "avvmDistr": {}
      }
      """;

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

  /** Public provider: pool A + a registered delegator with a 5 ADA live UTxO. */
  private LedgerAccountingProjection accounting() {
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
    LedgerAccountingProjection accounting =
        new LedgerAccountingProjection(
            LedgerAccountingProvider.fromGenesis(identity, configuration, inputs),
            slot -> slot / EPOCH_SLOTS,
            8);

    Transaction funding =
        new Transaction(
            Fixtures.hash32(0xD1),
            List.of(new Transaction.Input(HEX.parseHex(BYRON_GENESIS_TX_ID), 0L)),
            List.of(
                new Transaction.Output(baseAddress(delegator), Transaction.Value.ada(5_000_000L))),
            0L);
    accounting.apply(
        new IngestBlock(Fixtures.point(1, 0xD1), 0L, List.of(Fixtures.btx(funding)), 0, 0));

    int[] preConwayMajors = {2, 3, 4, 5, 7, 9};
    for (int i = 0; i < preConwayMajors.length; i++) {
      accounting.apply(
          new IngestBlock(
              Fixtures.point((i + 1L) * EPOCH_SLOTS, 0xD2 + i),
              i + 1L,
              List.of(),
              preConwayMajors[i],
              0));
    }
    List<Cert> certificates =
        List.of(
            new Cert.RegStaking(delegatorCred, OptionalLong.empty()),
            registration(poolA),
            new Cert.DelegStaking(delegatorCred, new Cert.Delegatee.Stake(poolA)));
    accounting.apply(
        new IngestBlock(
            Fixtures.point(6L * EPOCH_SLOTS + 1L, 0xD8),
            7L,
            List.of(Fixtures.btxStateEvents(Fixtures.txCerts(0xD8, certificates))),
            9,
            0));
    return accounting;
  }

  private static String resource(String name) {
    try (var in = ScanPoolAccountTest.class.getResourceAsStream(name)) {
      if (in == null) {
        throw new IllegalStateException("missing test resource " + name);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException failure) {
      throw new IllegalStateException("cannot read test resource " + name, failure);
    }
  }

  @Test
  void poolDetailHasRegistryAndLiveStake() {
    LedgerAccountingProjection accounting = accounting();
    ScanPoolApi api = new ScanPoolApi(registry(), accounting);
    String a = api.pool(poolA).orElseThrow();
    assertTrue(a.contains("\"poolId\":\"pool1"), a);
    assertTrue(a.contains("\"declaredPledge\":1000000"), a);
    assertTrue(a.contains("\"cost\":340"), a);
    assertTrue(a.contains("\"vrfKeyHash\":\"" + HEX.formatHex(vrf) + "\""), a);
    assertTrue(a.contains("\"status\":\"registered\""), a);
    assertTrue(a.contains("https://pool.example/meta.json"), a);
    assertTrue(a.contains("\"relay.example\""), a);
    assertTrue(a.contains("\"delegatorCount\":1"), a);
    CurrentPoolView current = accounting.currentPool(poolA).orElseThrow();
    assertEquals(5_000_000L, current.delegatedStake());
    assertTrue(a.contains("\"liveStake\":5000000"), a);
    if (current.setSnapshotStake().isPresent()) {
      assertTrue(a.contains("\"activeStake\":" + current.setSnapshotStake().orElseThrow()), a);
    } else {
      assertTrue(a.contains("\"activeStake\":null"), a);
    }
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
    ScanPoolApi api = new ScanPoolApi(registry(), null);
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
    // status = registered: the public provider folded the delegator's reg_cert (registered ⇔ cred
    // ∈ dom(rewards)), so we serve it from the registered-stake set.
    assertTrue(r.contains("\"status\":\"registered\""), r);
    assertTrue(r.contains("\"stake\":5000000"), r);
    assertTrue(r.contains("\"rewardsAvailable\":0"), r);
    assertTrue(r.contains("\"rewardsWithdrawn\":0"), r);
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
    assertEquals(0L, registered.rewards());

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
   * {@code null} — the registered-stake set lives behind the accounting provider, which is absent
   * here. Never a fabricated {@code false}/{@code true} the old delegation heuristic produced.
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
          get(client, base, "/pool/" + HEX.formatHex(poolA)).contains("\"liveStake\":5000000"));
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
