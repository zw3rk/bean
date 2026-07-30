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

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.index.anchor.AnchorFeed;
import com.zw3rk.bean.index.anchor.MetadataArchive.AnchorRecord;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

final class BlockAnchorFeedTest {

  private static final byte[] RWD = Fixtures.bytes(29, 0xE0);

  @Test
  void extractsOnlyCurrentBlockValidTransactionAnchors() {
    Cert.PoolRegister.MetadataRef poolRef =
        new Cert.PoolRegister.MetadataRef("https://pool.example/meta.json", Fixtures.hash32(0x11));
    Credential drep = Credential.keyHash(Fixtures.hash28(0x22));
    Cert.Anchor drepAnchor =
        new Cert.Anchor("https://drep.example/meta.json", Fixtures.hash32(0x23));
    Cert.Anchor proposalAnchor =
        new Cert.Anchor("https://proposal.example/rationale", Fixtures.hash32(0x24));
    Cert.Anchor constitutionAnchor =
        new Cert.Anchor("https://constitution.example/doc", Fixtures.hash32(0x25));
    Cert.Anchor voteAnchor = new Cert.Anchor("https://vote.example/why", Fixtures.hash32(0x26));

    Governance.GovAction.NewConstitution newConstitution =
        new Governance.GovAction.NewConstitution(
            Optional.empty(), Optional.empty(), Optional.of(constitutionAnchor));
    Governance.ProposalProcedure proposal =
        new Governance.ProposalProcedure(
            1_000_000L, RWD, newConstitution, Optional.of(proposalAnchor));
    Governance.Voter voter = new Governance.Voter(Governance.Role.DREP_KEY, Fixtures.hash28(0x44));
    Governance.GovActionId actionId = new Governance.GovActionId(Fixtures.txId(0x99), 3);
    Governance.TxGovernance governance =
        new Governance.TxGovernance(
            List.of(proposal),
            Map.of(voter, Map.of(actionId, Governance.Vote.YES)),
            Map.of(voter, Map.of(actionId, voteAnchor)));

    IngestBlock block =
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(
                        0x10,
                        List.of(
                            new Cert.PoolRegister(
                                Fixtures.hash28(0x0B), Fixtures.hash32(0x0C), poolRef),
                            new Cert.RegDRep(drep, 500L, Optional.of(drepAnchor))))),
                Fixtures.btxStateEvents(Fixtures.txGov(0x30, governance)),
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(
                        0x40,
                        List.of(
                            new Cert.PoolRegister(
                                Fixtures.hash28(0x55),
                                Fixtures.hash32(0x56),
                                new Cert.PoolRegister.MetadataRef(
                                    "https://invalid.example/meta.json", Fixtures.hash32(0x57))))),
                    Fixtures.emptyWits(),
                    null,
                    false)));

    List<AnchorRecord> anchors = AnchorFeed.blockAnchors(block, "preview");

    assertEquals(5, anchors.size(), "pool + DRep + proposal + constitution + vote");
    Map<String, AnchorRecord> byKind =
        anchors.stream().collect(Collectors.toMap(AnchorRecord::kind, r -> r));
    assertEquals("https://pool.example/meta.json", byKind.get("pool").url());
    assertEquals("key:" + HexFormat.of().formatHex(drep.hash()), byKind.get("drep").subjectId());
    assertEquals("https://proposal.example/rationale", byKind.get("gov_action").url());
    assertEquals("https://constitution.example/doc", byKind.get("constitution").url());
    assertEquals(
        HexFormat.of().formatHex(voter.hash())
            + "@"
            + HexFormat.of().formatHex(actionId.txId())
            + "#3",
        byKind.get("vote").subjectId());
  }
}
