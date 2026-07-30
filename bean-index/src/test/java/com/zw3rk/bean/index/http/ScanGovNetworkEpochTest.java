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
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.TxGovernance;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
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
  private static final long EPOCH_SLOTS = 86_400L;
  private static final String BYRON_GENESIS =
      """
      {
        "protocolConsts": { "protocolMagic": 2 },
        "nonAvvmBalances": {},
        "avvmDistr": {}
      }
      """;

  private final byte[] drepHash = Fixtures.hash28(0x44);
  private final byte[] poolA = Fixtures.hash28(0x0B);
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

  /** Public from-genesis accounting parked at epoch 301. */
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
    accounting.apply(
        new IngestBlock(
            new IndexPoint(301L * EPOCH_SLOTS, Fixtures.hash32(0xA1)), 0L, List.of(), 0, 0));
    return accounting;
  }

  private static String resource(String name) {
    try (var in = ScanGovNetworkEpochTest.class.getResourceAsStream(name)) {
      if (in == null) {
        throw new IllegalStateException("missing test resource " + name);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException failure) {
      throw new IllegalStateException("cannot read test resource " + name, failure);
    }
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
    LedgerAccountingProjection accounting = accounting();
    ScanNetworkApi api = new ScanNetworkApi(accounting);
    String s = api.state();
    var pots = accounting.pots().orElseThrow();
    assertTrue(s.contains("\"reserves\":" + pots.reserves()), s);
    assertTrue(s.contains("\"treasury\":" + pots.treasury()), s);
    assertTrue(s.contains("\"circulatingSupply\":" + accounting.circulation().orElseThrow()), s);

    // Without accounting the pots fields are stubbed; protocol params are stubbed without pparams.
    ScanNetworkApi none = new ScanNetworkApi(null);
    assertTrue(none.state().contains("\"reserves\":null"));
    assertTrue(none.protocolParameters().contains("\"minFeeA\":null"));
  }

  @Test
  void epochCurrentAndAbsentAccountingShapesRemainStable() {
    LedgerAccountingProjection acct = accounting();
    ScanEpochApi api = new ScanEpochApi(acct);
    String e = api.epoch(acct.currentEpoch());
    assertTrue(e.contains("\"isCurrent\":true"), e);
    assertTrue(e.contains("\"blockCount\":null"), e);
    assertTrue(api.current().contains("\"epoch\":" + acct.currentEpoch()));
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
      assertTrue(
          get(client, base, "/api/v1/network/state")
              .contains("\"reserves\":" + acct.pots().orElseThrow().reserves()));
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
