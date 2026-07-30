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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.anchor.AnchorFeed;
import com.zw3rk.bean.index.anchor.AnchorResolver;
import com.zw3rk.bean.index.anchor.MetadataArchive;
import com.zw3rk.bean.index.anchor.MetadataArchive.AnchorRecord;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Workstream E end-to-end for governance: proposal-rationale, constitution-document and
 * vote-rationale anchors flow {@link LedgerProjection} → {@link AnchorFeed#govAnchors} → archive
 * rows, and a rollback clears them (rollback-aware).
 */
final class GovAnchorFeedTest {

  private static final byte[] RWD = Fixtures.bytes(29, 0xE0);

  @Test
  void governanceAnchorsFlowFromProjectionToArchive() {
    byte[] doc = "{\"body\":{\"title\":\"raise k\"}}".getBytes(StandardCharsets.UTF_8);
    Cert.Anchor propAnchor =
        new Cert.Anchor("https://prop.example/rationale", Blake2b.hash256(doc));
    Governance.ProposalProcedure prop =
        new Governance.ProposalProcedure(
            1_000_000L, RWD, new Governance.GovAction.InfoAction(), Optional.of(propAnchor));

    Cert.Anchor constAnchor = new Cert.Anchor("https://const.example/doc", Fixtures.hash32(0x22));
    Governance.GovAction.NewConstitution nc =
        new Governance.GovAction.NewConstitution(
            Optional.empty(), Optional.empty(), Optional.of(constAnchor));
    Governance.ProposalProcedure constProp =
        new Governance.ProposalProcedure(2_000_000L, RWD, nc, Optional.empty());

    Governance.Voter voter = new Governance.Voter(Governance.Role.DREP_KEY, Fixtures.hash28(0x44));
    Governance.GovActionId actionId = new Governance.GovActionId(Fixtures.txId(0x99), 0);
    Cert.Anchor voteAnchor = new Cert.Anchor("https://vote.example/why", Fixtures.hash32(0x33));

    Governance.TxGovernance gov =
        new Governance.TxGovernance(
            List.of(prop, constProp),
            Map.of(voter, Map.of(actionId, Governance.Vote.YES)),
            Map.of(voter, Map.of(actionId, voteAnchor)));
    Transaction tx = Fixtures.txGov(0x30, gov);

    LedgerProjection proj = new LedgerProjection();
    proj.apply(new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of(Fixtures.btxStateEvents(tx))));

    List<AnchorRecord> govAnchors = AnchorFeed.govAnchors(proj, "preview");
    assertEquals(3, govAnchors.size(), "proposal + constitution + vote anchors");
    Map<String, AnchorRecord> byKind =
        govAnchors.stream().collect(Collectors.toMap(AnchorRecord::kind, r -> r));
    String txHex =
        HexFormat.of()
            .formatHex(proj.governance().tabledProposals().keySet().iterator().next().txId());

    assertEquals(txHex + "#0", byKind.get("gov_action").subjectId());
    assertEquals("https://prop.example/rationale", byKind.get("gov_action").url());
    assertEquals(
        txHex + "#1", byKind.get("constitution").subjectId(), "constitution keyed by its proposal");
    assertEquals("https://const.example/doc", byKind.get("constitution").url());
    assertEquals("https://vote.example/why", byKind.get("vote").url());
    assertEquals(3, AnchorFeed.all(proj, "preview").size(), "all() unions every kind");

    // End-to-end: archive the proposal anchor (the fetcher returns the doc whose hash matches).
    Map<String, byte[]> stored = new HashMap<>();
    MetadataArchive archive =
        new MetadataArchive(
            (url, hash) -> new AnchorResolver.Result(AnchorResolver.Verdict.OK, doc), stored::put);
    MetadataArchive.ArchiveRow row = archive.archive(byKind.get("gov_action"), 1L);
    assertEquals("OK", row.hashVerified());
    assertEquals("gov_action", row.anchorKind());
    assertArrayEquals(doc, stored.get(row.r2ObjectKey()), "verified proposal rationale archived");

    // Rollback-aware: rolling back to origin clears the captured gov anchors.
    proj.rollbackToOrigin();
    assertTrue(AnchorFeed.govAnchors(proj, "preview").isEmpty(), "rollback clears gov anchors");
  }
}
