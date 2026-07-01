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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.http.scan.ScanAccountApi;
import com.zw3rk.bean.index.http.scan.ScanPoolApi;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.Transaction;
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
                Fixtures.btx(
                    Fixtures.txCerts(0x10, List.of(registration(poolA), registration(poolB)))))));
    ledger.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btx(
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
                Fixtures.btx(Fixtures.txCerts(0x30, List.of(new Cert.PoolRetire(poolB, 500L)))))));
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
    assertTrue(a.contains("\"activeStake\":5001000"), a); // real: 5 ADA UTxO + 1000 reward
    assertTrue(a.contains("\"saturationLevel\":"), a); // real (a tiny fraction of a saturated pool)
    assertTrue(a.contains("\"liveStake\":null"), a); // stubbed (needs epoch stake distribution)
    assertTrue(a.contains("\"currentEpochBlocks\":0"), a); // #22: served (this pool made no blocks)
    assertTrue(a.contains("\"lifetimeBlocks\":0"), a); // #22: served
    assertTrue(a.contains("\"lifetimeRewards\":null"), a); // per-credential Result → per-pool stub

    // Pool B is scheduled to retire.
    String b = api.pool(poolB).orElseThrow();
    assertTrue(b.contains("\"status\":\"retiring\""), b);
    assertTrue(b.contains("\"retiringEpoch\":500"), b);
  }

  @Test
  void poolStatsAreStubbedWithoutAccounting() {
    ScanPoolApi api = new ScanPoolApi(registry(), null, 0);
    String a = api.pool(poolA).orElseThrow();
    assertTrue(a.contains("\"activeStake\":null"), a);
    assertTrue(a.contains("\"saturationLevel\":null"), a);
    assertTrue(
        a.contains("\"currentEpochBlocks\":null"), a); // no accounting → block counts stubbed
    assertTrue(a.contains("\"lifetimeBlocks\":null"), a);
    assertTrue(a.contains("\"delegatorCount\":1"), a); // registry still works
  }

  @Test
  void rewardAccountHasDelegationAndRewards() {
    ScanAccountApi api = new ScanAccountApi(registry(), accounting());
    String r = api.account(rewardAccount(delegator));
    assertTrue(r.contains("\"rewardAddress\":\"stake"), r);
    assertTrue(r.contains("\"delegatedPool\":\"pool1"), r);
    // status is honestly null-stubbed: the old `pool.isPresent() || rewards>0 || utxoStake>0`
    // heuristic fabricated a registration boolean LedgerProjection cannot answer (it does not track
    // RegStaking/UnRegStaking). Even with a real delegation + rewards here, we do NOT claim "true".
    assertTrue(r.contains("\"status\":null"), r);
    assertTrue(r.contains("\"stake\":5001000"), r); // 5 ADA UTxO + 1000 reward (genuinely derived)
    assertTrue(r.contains("\"rewardsAvailable\":1000"), r);
    assertTrue(r.contains("\"rewardsWithdrawn\":null"), r); // history stubbed
  }

  /**
   * Negative side of the data-honesty fix: an account with no delegation, no rewards and no UTxO
   * stake still reports {@code status:null} — never the fabricated {@code false} the old heuristic
   * produced (a registered-but-idle stake key would have been mis-reported as unregistered).
   */
  @Test
  void rewardAccountStatusIsNullEvenWithNoDelegationOrFunds() {
    // Fresh registry (pools only) + no accounting: this credential has no delegation/rewards/UTxO.
    ScanAccountApi api = new ScanAccountApi(registry(), null);
    String r = api.account(rewardAccount(Fixtures.hash28(0x55)));
    assertTrue(r.contains("\"delegatedPool\":null"), r); // genuinely not delegated
    assertTrue(r.contains("\"status\":null"), r); // registration unknown → honest null, not false
    assertTrue(r.contains("\"stake\":null"), r); // no accounting wired → stubbed
    assertTrue(r.contains("\"rewardsAvailable\":null"), r);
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
          get(client, base, "/pool/" + HEX.formatHex(poolA)).contains("\"activeStake\":5001000"));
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
