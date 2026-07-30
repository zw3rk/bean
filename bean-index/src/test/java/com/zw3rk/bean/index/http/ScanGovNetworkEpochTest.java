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
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.http.scan.ScanEpochApi;
import com.zw3rk.bean.index.http.scan.ScanGovApi;
import com.zw3rk.bean.index.http.scan.ScanNetworkApi;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.TxGovernance;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * cardanoscan governance + network + epoch reshapers (Phase 5): real gov tally + pots + epoch
 * stake.
 */
final class ScanGovNetworkEpochTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;

  private final byte[] drepHash = Fixtures.hash28(0x44);
  private final byte[] poolA = Fixtures.hash28(0x0B);
  private final byte[] delegator = Fixtures.hash28(0x99);
  private String actionId;

  /**
   * LedgerProjection with a registered DRep, an InfoAction proposal, and DREP-yes / SPO-abstain
   * votes.
   */
  private LedgerProjection govLedger() {
    LedgerProjection ledger = new LedgerProjection();
    Cert.Anchor drepAnchor = new Cert.Anchor("https://drep.example/meta", Fixtures.hash32(0x66));
    ledger.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(
                        0x10,
                        List.of(
                            new Cert.RegDRep(
                                Credential.keyHash(drepHash),
                                500_000L,
                                Optional.of(drepAnchor))))))));
    ProposalProcedure prop =
        new ProposalProcedure(
            1_000_000L,
            Fixtures.bytes(29, 0xE0),
            new GovAction.InfoAction(),
            Optional.of(new Cert.Anchor("https://prop.example/why", Fixtures.hash32(0x77))));
    Transaction propTx = Fixtures.txGov(0x30, new TxGovernance(List.of(prop), Map.of()));
    ledger.apply(
        new IngestBlock(Fixtures.point(200, 0xB2), 2, List.of(Fixtures.btxStateEvents(propTx))));
    var projectedAction = ledger.governance().tabledProposals().keySet().iterator().next();
    actionId = HEX.formatHex(projectedAction.txId()) + "#" + projectedAction.index();

    GovActionId action = new GovActionId(projectedAction.txId(), projectedAction.index());
    Map<Voter, Map<GovActionId, Vote>> votes =
        Map.of(
            new Voter(Role.DREP_KEY, drepHash), Map.of(action, Vote.YES),
            new Voter(Role.POOL_KEY, poolA), Map.of(action, Vote.ABSTAIN));
    ledger.apply(
        new IngestBlock(
            Fixtures.point(300, 0xC3),
            3,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txGov(0x31, new TxGovernance(List.of(), votes))))));
    return ledger;
  }

  private static byte[] baseAddress(byte[] stakeHash28) {
    byte[] a = new byte[57];
    a[0] = 0x00;
    Arrays.fill(a, 1, 29, (byte) 0x11);
    System.arraycopy(stakeHash28, 0, a, 29, 28);
    return a;
  }

  /**
   * Accounting seeded at epoch 300 with pot state + pool A, then folds a block producing the
   * delegator's 9 ADA and crosses the 300→301 boundary so the σ freezes into the mark (queryable
   * via {@code poolDistributionForEpoch(currentEpoch + 1)}).
   */
  private LedgerAccountingProjection accounting() {
    LedgerState ls = new LedgerState();
    ls.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(Credential.keyHash(delegator)),
            List.of(),
            List.of(
                new PoolRegistration(
                    poolA,
                    Fixtures.hash32(0x0C),
                    new PoolParameters(
                        1_000L,
                        340L,
                        Ratio.of(3, 100),
                        Credential.keyHash(new byte[28]),
                        List.of()))),
            List.of()));
    ls.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(Credential.keyHash(delegator), poolA)),
            List.of(),
            List.of(),
            List.of(),
            List.of()));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 300L);
    ls.seedPots(new Pots(5_000L, 2_000L, 0L)); // treasury, reserves, fees
    LedgerAccountingProjection proj =
        new LedgerAccountingProjection(ls, s -> s / 86_400L, MAX_SUPPLY, 8);
    proj.apply(block(300 * 86_400L, 0xA1, 1, produce(0xD1, delegator, 9_000_000L))); // epoch 300
    proj.apply(block(301 * 86_400L, 0xB1, 2)); // epoch 301 → boundary tick freezes σ
    return proj;
  }

  private static Transaction produce(int txByte, byte[] stakeHash28, long coin) {
    return new Transaction(
        Fixtures.hash32(txByte),
        List.of(),
        List.of(new Transaction.Output(baseAddress(stakeHash28), Transaction.Value.ada(coin))),
        0L);
  }

  private static ConwayBlockBody.BlockTransaction btx(Transaction tx) {
    return new ConwayBlockBody.BlockTransaction(
        tx, new byte[0], new WitnessSet(List.of()), new byte[0], null, true);
  }

  private static IngestBlock block(long slot, int hashByte, long blockNo, Transaction... txs) {
    List<ConwayBlockBody.BlockTransaction> bts =
        Arrays.stream(txs).map(ScanGovNetworkEpochTest::btx).toList();
    return new IngestBlock(new IndexPoint(slot, Fixtures.hash32(hashByte)), blockNo, bts, 9, 0);
  }

  @Test
  void governanceDrepsProposalsAndVotes() {
    ScanGovApi api = new ScanGovApi(govLedger());
    assertTrue(api.dreps().contains("https://drep.example/meta"));

    String drep = api.drep(Fixtures.registryCredential(Credential.keyHash(drepHash))).orElseThrow();
    assertTrue(drep.contains("\"registered\":true"), drep);
    assertTrue(drep.contains("\"vote\":\"YES\""), drep);
    assertTrue(drep.contains("\"votingPower\":null"), drep); // stubbed

    String proposals = api.proposals();
    assertTrue(proposals.contains("\"actionType\":\"InfoAction\""), proposals);
    assertTrue(proposals.contains("\"deposit\":1000000"), proposals);
    assertTrue(proposals.contains("\"yes\":1"), proposals);
    assertTrue(proposals.contains("\"abstain\":1"), proposals);

    // Unknown DRep → empty.
    assertTrue(api.drep(Fixtures.registryCredential(Credential.keyHash(new byte[28]))).isEmpty());
  }

  @Test
  void networkStateFromPots() {
    ScanNetworkApi api = new ScanNetworkApi(accounting(), null);
    String s = api.state();
    assertTrue(s.contains("\"reserves\":2000"), s);
    assertTrue(s.contains("\"treasury\":5000"), s);
    assertTrue(s.contains("\"circulatingSupply\":" + (MAX_SUPPLY - 2_000L)), s);

    // Without accounting the pots fields are stubbed; protocol params are stubbed without pparams.
    ScanNetworkApi none = new ScanNetworkApi(null, null);
    assertTrue(none.state().contains("\"reserves\":null"));
    assertTrue(none.protocolParameters().contains("\"minFeeA\":null"));
  }

  @Test
  void epochActiveStakeFromDistribution() {
    LedgerAccountingProjection acct = accounting();
    ScanEpochApi api = new ScanEpochApi(acct);
    // The mark (currentEpoch + 1) holds the live delegated stake.
    String e = api.epoch(acct.currentEpoch() + 1);
    assertTrue(e.contains("\"activeStake\":9000000"), e);
    assertTrue(e.contains("\"poolCount\":1"), e);
    assertTrue(e.contains("\"blockCount\":null"), e); // aggregates stubbed
    // current() reports the ledger's epoch.
    assertTrue(api.current().contains("\"epoch\":" + acct.currentEpoch()));
    // No accounting → active stake stubbed.
    assertTrue(new ScanEpochApi(null).epoch(42).contains("\"activeStake\":null"));
  }

  @Test
  void routesResolve() throws Exception {
    HttpClient client = HttpClient.newHttpClient();
    LedgerAccountingProjection acct = accounting();
    try (CardanoscanHttpServer s =
        new CardanoscanHttpServer(
            new InMemoryIndex(), null, govLedger(), acct, null, 0, null, 100)) {
      String base = "http://127.0.0.1:" + s.start(0);
      assertTrue(
          get(client, base, "/api/v1/governance/dRep/list").contains(HEX.formatHex(drepHash)));
      // '#' is a URL fragment separator — percent-encode it so it reaches the path (the server
      // decodes).
      assertTrue(
          get(client, base, "/govAction/" + actionId.replace("#", "%23"))
              .contains("\"actionType\":\"InfoAction\""));
      assertTrue(get(client, base, "/api/v1/network/state").contains("\"reserves\":2000"));
      assertTrue(get(client, base, "/epoch/latest").contains("\"epoch\":"));
      assertEquals(200, status(client, base, "/api/v1/network/protocolParams"));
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
