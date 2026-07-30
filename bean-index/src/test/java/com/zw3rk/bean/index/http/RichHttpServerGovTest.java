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
import com.zw3rk.bean.index.LedgerProjection;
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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Koios-parity governance routes ({@code /gov/*}) served from {@link LedgerProjection} (WS-2).
 * Seeds a pool + DRep registration, an InfoAction proposal, and a DRep/CC/SPO vote on it, then
 * exercises proposal_list (with embedded votes + tally), vote_list, drep_list/info/metadata,
 * drep_votes, committee_votes, and pool_votes. Negative: unknown drep/pool 404, malformed hash 400.
 */
final class RichHttpServerGovTest {

  private static final HexFormat HEX = HexFormat.of();

  private final byte[] drepHash = Fixtures.hash28(0x44);
  private final byte[] ccHash = Fixtures.hash28(0x55);
  private final byte[] poolId = Fixtures.hash28(0x0B);
  private String propTxHex;

  private RichHttpServer server;
  private String base;
  private HttpClient client;

  private Cert.PoolRegister poolReg() {
    byte[] reward = new byte[29];
    reward[0] = (byte) 0xE0;
    return new Cert.PoolRegister(
        poolId,
        Fixtures.hash32(0x0C),
        new Cert.PoolRegister.MetadataRef("https://pool.example/m.json", Fixtures.hash32(0x0F)),
        1_000_000L,
        340L,
        0.03,
        reward,
        List.of(),
        List.of());
  }

  @BeforeEach
  void setUp() throws Exception {
    LedgerProjection ledger = new LedgerProjection();

    // Block 1: register the pool + the DRep (with a metadata anchor).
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
                            poolReg(),
                            new Cert.RegDRep(
                                Credential.keyHash(drepHash),
                                500_000L,
                                Optional.of(drepAnchor))))))));

    // Block 2: table an InfoAction proposal. Its GovActionId comes from the exact body hash.
    Cert.Anchor propAnchor = new Cert.Anchor("https://prop.example/why", Fixtures.hash32(0x77));
    ProposalProcedure prop =
        new ProposalProcedure(
            1_000_000L,
            Fixtures.bytes(29, 0xE0),
            new GovAction.InfoAction(),
            Optional.of(propAnchor));
    Transaction propTx = Fixtures.txGov(0x30, new TxGovernance(List.of(prop), Map.of()));
    ledger.apply(
        new IngestBlock(Fixtures.point(200, 0xB2), 2, List.of(Fixtures.btxStateEvents(propTx))));
    var projectedAction = ledger.governance().tabledProposals().keySet().iterator().next();
    propTxHex = HEX.formatHex(projectedAction.txId());

    // Block 3: a DRep (yes), CC (no), and SPO (abstain) vote on that proposal.
    GovActionId action = new GovActionId(projectedAction.txId(), projectedAction.index());
    Map<Voter, Map<GovActionId, Vote>> votes =
        Map.of(
            new Voter(Role.DREP_KEY, drepHash), Map.of(action, Vote.YES),
            new Voter(Role.CC_HOT_KEY, ccHash), Map.of(action, Vote.NO),
            new Voter(Role.POOL_KEY, poolId), Map.of(action, Vote.ABSTAIN));
    Transaction voteTx = Fixtures.txGov(0x31, new TxGovernance(List.of(), votes));
    ledger.apply(
        new IngestBlock(Fixtures.point(300, 0xC3), 3, List.of(Fixtures.btxStateEvents(voteTx))));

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
  void proposalListHasActionAnchorAndTally() throws Exception {
    HttpResponse<String> r = get("/gov/proposals");
    assertEquals(200, r.statusCode());
    String b = r.body();
    assertTrue(b.contains("\"proposal_id\":\"" + propTxHex + "#0\""), b);
    assertTrue(b.contains("\"type\":\"info_action\""), b);
    assertTrue(b.contains("https://prop.example/why"), b);
    assertTrue(b.contains("\"deposit\":1000000"), b);
    // DREP yes, CC no, SPO abstain → 1/1/1.
    assertTrue(b.contains("\"yes\":1"), b);
    assertTrue(b.contains("\"no\":1"), b);
    assertTrue(b.contains("\"abstain\":1"), b);
  }

  @Test
  void voteListHasAllThreeVotes() throws Exception {
    String b = get("/gov/votes").body();
    assertTrue(b.contains("\"voter_role\":\"drep_key\""), b);
    assertTrue(b.contains("\"voter_role\":\"cc_hot_key\""), b);
    assertTrue(b.contains("\"voter_role\":\"pool_key\""), b);
    assertTrue(b.contains("\"vote\":\"yes\""), b);
    assertTrue(b.contains("\"vote\":\"abstain\""), b);
  }

  @Test
  void drepListAndInfoAndMetadata() throws Exception {
    String list = get("/gov/dreps").body();
    assertTrue(list.contains(HEX.formatHex(drepHash)), list);
    assertTrue(list.contains("https://drep.example/meta"), list);

    HttpResponse<String> info = get("/gov/dreps/" + HEX.formatHex(drepHash));
    assertEquals(200, info.statusCode());
    assertTrue(info.body().contains("\"registered\":true"), info.body());
    assertTrue(info.body().contains("https://drep.example/meta"), info.body());
  }

  @Test
  void drepVotesCommitteeVotesPoolVotes() throws Exception {
    String drepVotes = get("/gov/dreps/" + HEX.formatHex(drepHash) + "/votes").body();
    assertTrue(drepVotes.contains("\"vote\":\"yes\""), drepVotes);
    assertEquals(1, count(drepVotes, "\"vote\""), drepVotes);

    String cc = get("/gov/committee/votes").body();
    assertTrue(cc.contains("\"vote\":\"no\""), cc);
    assertEquals(1, count(cc, "\"vote\""), cc);

    String poolVotes = get("/gov/pool-votes/" + HEX.formatHex(poolId)).body();
    assertTrue(poolVotes.contains("\"vote\":\"abstain\""), poolVotes);
  }

  @Test
  void unknownDrepAndPoolAre404() throws Exception {
    assertEquals(404, get("/gov/dreps/" + "00".repeat(28)).statusCode());
    assertEquals(404, get("/gov/dreps/" + "00".repeat(28) + "/votes").statusCode());
    assertEquals(404, get("/gov/pool-votes/" + "00".repeat(28)).statusCode());
  }

  @Test
  void malformedDrepHashIs400() throws Exception {
    assertEquals(400, get("/gov/dreps/nothex").statusCode());
  }

  private static int count(String haystack, String needle) {
    int n = 0;
    for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) {
      n++;
    }
    return n;
  }
}
