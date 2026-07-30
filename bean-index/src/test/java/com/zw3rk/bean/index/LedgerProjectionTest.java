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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Tier-2 ledger projection: pools, delegations, DReps, governance + rollback (rules 4/8). */
final class LedgerProjectionTest {

  private final byte[] poolId = Fixtures.hash28(0x0B);
  private final byte[] vrf = Fixtures.hash32(0x0C);
  private final Credential drep = Credential.keyHash(Fixtures.hash28(0x0D));
  private final Credential staker = Credential.keyHash(Fixtures.hash28(0x0E));
  private final String poolHex = HexFormat.of().formatHex(poolId);

  private LedgerProjection withRegistrations() {
    LedgerProjection p = new LedgerProjection();
    p.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(
                        0x10,
                        List.of(
                            new Cert.PoolRegister(poolId, vrf),
                            new Cert.RegDRep(drep, 500L),
                            new Cert.DelegStaking(staker, new Cert.Delegatee.Stake(poolId))))))));
    return p;
  }

  private LedgerProjection withFullState() {
    Cert.PoolRegister.MetadataRef poolMeta =
        new Cert.PoolRegister.MetadataRef("https://pool.example/meta.json", Fixtures.hash32(0x0F));
    Cert.PoolRegister poolRegistration =
        new Cert.PoolRegister(
            poolId,
            vrf,
            poolMeta,
            1_000_000L,
            340L,
            0.03,
            Fixtures.bytes(29, 0x44),
            List.of(Fixtures.hash28(0x77)),
            List.of("relay.example"));

    Cert.Anchor drepAnchor =
        new Cert.Anchor("https://drep.example/meta.json", Fixtures.hash32(0x21));
    Cert.Anchor proposalAnchor =
        new Cert.Anchor("https://prop.example/rationale", Fixtures.hash32(0x22));
    Cert.Anchor constitutionAnchor =
        new Cert.Anchor("https://const.example/doc", Fixtures.hash32(0x23));
    Cert.Anchor voteAnchor = new Cert.Anchor("https://vote.example/why", Fixtures.hash32(0x24));
    Governance.GovAction.NewConstitution constitution =
        new Governance.GovAction.NewConstitution(
            Optional.empty(), Optional.empty(), Optional.of(constitutionAnchor));
    Governance.ProposalProcedure proposal =
        new Governance.ProposalProcedure(
            1_000_000L,
            Fixtures.bytes(29, 0xE0),
            new Governance.GovAction.InfoAction(),
            Optional.of(proposalAnchor));
    Governance.ProposalProcedure constitutionProposal =
        new Governance.ProposalProcedure(
            2_000_000L, Fixtures.bytes(29, 0xE1), constitution, Optional.empty());
    Governance.Voter voter = new Governance.Voter(Governance.Role.DREP_KEY, Fixtures.hash28(0x44));
    Governance.GovActionId actionId = new Governance.GovActionId(Fixtures.txId(0x30), 0);
    Transaction govTx =
        Fixtures.txGov(
            0x30,
            new Governance.TxGovernance(
                List.of(proposal, constitutionProposal),
                Map.of(voter, Map.of(actionId, Governance.Vote.YES)),
                Map.of(voter, Map.of(actionId, voteAnchor))));

    LedgerProjection p = new LedgerProjection();
    p.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(
                        0x10,
                        List.of(
                            poolRegistration,
                            new Cert.RegDRep(drep, 500L, Optional.of(drepAnchor)),
                            new Cert.DelegStaking(staker, new Cert.Delegatee.Stake(poolId))))),
                Fixtures.btxStateEvents(govTx))));
    return p;
  }

  @Test
  void tracksPoolsDelegationsAndDReps() {
    LedgerProjection p = withRegistrations();
    assertEquals(1, p.registeredPoolCount());
    assertTrue(p.isRegisteredPool(poolId));
    assertArrayEquals(vrf, p.poolVrf(poolId).orElseThrow());
    assertEquals(1, p.drepCount());
    assertTrue(p.isRegisteredDRep(neutral(drep)));
    assertEquals(1, p.delegatorCount());
    assertArrayEquals(poolId, p.delegationOf(neutral(staker)).orElseThrow());
    assertEquals(LedgerProjection.GovernanceState.EMPTY, p.governance());
  }

  @Test
  void batchesGovernanceFoldPerBlockAndRollsBack() {
    LedgerProjection p = new LedgerProjection();
    Governance.ProposalProcedure proposal =
        new Governance.ProposalProcedure(
            1_000_000L, Fixtures.bytes(29, 0xE0), new Governance.GovAction.InfoAction());
    Governance.GovActionId actionId = new Governance.GovActionId(Fixtures.txId(0x30), 0);
    Governance.Voter d1 = new Governance.Voter(Governance.Role.DREP_KEY, Fixtures.hash28(0x31));
    Governance.Voter d2 = new Governance.Voter(Governance.Role.DREP_KEY, Fixtures.hash28(0x32));
    Transaction proposeAndVote =
        Fixtures.txGov(
            0x30,
            new Governance.TxGovernance(
                List.of(proposal), Map.of(d1, Map.of(actionId, Governance.Vote.YES))));
    Transaction vote =
        Fixtures.txGov(
            0x31,
            new Governance.TxGovernance(
                List.of(), Map.of(d2, Map.of(actionId, Governance.Vote.NO))));

    p.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(Fixtures.btxStateEvents(proposeAndVote), Fixtures.btxStateEvents(vote))));

    assertEquals(1, p.tabledProposalCount());
    assertEquals(2, p.governance().votesFor(neutral(actionId)).size());
    assertEquals(
        com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Vote.YES,
        p.governance().votesFor(neutral(actionId)).get(neutral(d1)));
    assertEquals(
        com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Vote.NO,
        p.governance().votesFor(neutral(actionId)).get(neutral(d2)));

    p.rollbackToOrigin();
    assertEquals(LedgerProjection.GovernanceState.EMPTY, p.governance());
    assertEquals(0, p.tabledProposalCount());
  }

  @Test
  void retirementAndDeregistrationThenRollback() {
    LedgerProjection p = withRegistrations();
    p.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(
                        0x20,
                        List.of(
                            new Cert.PoolRetire(poolId, 300L), new Cert.UnRegDRep(drep, 500L)))))));
    assertEquals(0, p.registeredPoolCount());
    assertFalse(p.isRegisteredDRep(neutral(drep)));

    // Roll back block 2: pool re-registered, DRep re-registered.
    p.rollbackTo(Fixtures.point(100, 0xA1));
    assertEquals(1, p.registeredPoolCount());
    assertTrue(p.isRegisteredDRep(neutral(drep)));
    assertArrayEquals(poolId, p.delegationOf(neutral(staker)).orElseThrow());

    p.rollbackToOrigin();
    assertEquals(0, p.registeredPoolCount());
    assertEquals(0, p.delegatorCount());
    assertEquals(0, p.drepCount());
    assertTrue(p.tip().isEmpty());
  }

  @Test
  void tracksPoolMetadataAnchorAcrossRetireAndRollback() {
    byte[] hash = Fixtures.hash32(0x0F);
    Cert.PoolRegister.MetadataRef ref =
        new Cert.PoolRegister.MetadataRef("https://pool.example/meta.json", hash);
    LedgerProjection p = new LedgerProjection();
    p.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(0x10, List.of(new Cert.PoolRegister(poolId, vrf, ref)))))));
    assertEquals("https://pool.example/meta.json", p.poolMetadata(poolId).orElseThrow().url());
    assertArrayEquals(hash, p.poolMetadata(poolId).orElseThrow().hash());

    // Retire clears the anchor; rolling back the retirement restores it.
    p.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(0x20, List.of(new Cert.PoolRetire(poolId, 300L)))))));
    assertTrue(p.poolMetadata(poolId).isEmpty(), "retirement clears the metadata anchor");
    p.rollbackTo(Fixtures.point(100, 0xA1));
    assertEquals(
        "https://pool.example/meta.json",
        p.poolMetadata(poolId).orElseThrow().url(),
        "rollback restores the anchor");

    assertTrue(new LedgerProjection().poolMetadata(poolId).isEmpty(), "unknown pool → no anchor");
  }

  @Test
  void seedPoolMetadataSeedsAnchorsAndTipThenApplyContinues() {
    Cert.PoolRegister.MetadataRef ref =
        new Cert.PoolRegister.MetadataRef("https://snapshot-pool/meta.json", Fixtures.hash32(0x0F));
    String poolHex = HexFormat.of().formatHex(poolId);
    LedgerProjection p = new LedgerProjection();
    IndexPoint snap = Fixtures.point(5_000, 0xEE);

    // Settled seed from a snapshot's pool set: the anchor is present and the tip is set, with no
    // undo entry (a rollback into the prefix is refused).
    p.seedPoolMetadata(
        Map.of(
            poolHex,
            new com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Anchor(
                ref.url(), ref.hash())),
        snap);
    assertEquals(1, p.poolAnchors().size());
    assertEquals("https://snapshot-pool/meta.json", p.poolMetadata(poolId).orElseThrow().url());
    assertEquals(snap, p.tip().orElseThrow(), "seed sets the tip");

    // A later block folds the post-snapshot tail on top of the seeded prefix.
    p.apply(
        new IngestBlock(
            Fixtures.point(6_000, 0xB6),
            1,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(0x30, List.of(new Cert.RegDRep(drep, 500L)))))));
    assertEquals(6_000, p.tip().orElseThrow().slot());
    assertEquals(1, p.poolAnchors().size(), "the seeded pool anchor survives a follow-on apply");
  }

  @Test
  void snapshotRoundTripsAllProjectedState() {
    LedgerProjection p = withFullState();

    LedgerProjection restored = new LedgerProjection();
    restored.restore(p.snapshot());

    assertEquals(p.tip(), restored.tip());
    assertEquals(1, restored.registeredPoolCount());
    assertArrayEquals(vrf, restored.poolVrf(poolId).orElseThrow());
    assertEquals(
        "https://pool.example/meta.json", restored.poolMetadata(poolId).orElseThrow().url());
    assertEquals(1_000_000L, restored.poolParams().get(poolHex).pledge());
    assertArrayEquals(poolId, restored.delegationOf(neutral(staker)).orElseThrow());
    assertEquals(1, restored.delegations().size());
    assertTrue(restored.isRegisteredDRep(neutral(drep)));
    assertEquals(1, restored.dreps().size());
    assertEquals("https://drep.example/meta.json", restored.drepAnchors().get(neutral(drep)).url());
    assertEquals(2, restored.proposalAnchors().size() + restored.constitutionAnchors().size());
    assertEquals(1, restored.voteAnchors().size());
    assertEquals(2, restored.tabledProposalCount());

    Governance.GovActionId actionId = new Governance.GovActionId(Fixtures.txId(0x30), 0);
    Governance.Voter voter = new Governance.Voter(Governance.Role.DREP_KEY, Fixtures.hash28(0x44));
    assertEquals(
        com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Vote.YES,
        restored.governance().votesFor(neutral(actionId)).get(neutral(voter)));
    assertEquals(1, restored.governance().votes().size());
  }

  @Test
  void restoredSnapshotStartsWithEmptyRollbackJournal() {
    LedgerProjection p = withFullState();
    IndexPoint baseline = p.tip().orElseThrow();

    LedgerProjection restored = new LedgerProjection();
    restored.restore(p.snapshot());
    restored.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(0x20, List.of(new Cert.UnRegDRep(drep, 500L)))))));

    restored.rollbackTo(baseline);
    assertTrue(restored.isRegisteredDRep(neutral(drep)));
    assertThrows(
        IllegalArgumentException.class, () -> restored.rollbackTo(Fixtures.point(50, 0x50)));
    assertTrue(restored.isRegisteredDRep(neutral(drep)));
  }

  @Test
  void snapshotAndBulkGettersDefensivelyCopyByteArrays() {
    LedgerProjection p = withFullState();
    LedgerProjection.Snapshot snapshot = p.snapshot();

    snapshot.pools().get(poolHex)[0] ^= 0x7F;
    p.poolVrfs().get(poolHex)[1] ^= 0x7F;
    p.delegations().get(neutral(staker))[0] ^= 0x7F;
    p.dreps().iterator().next().hash()[0] ^= 0x7F;

    LedgerProjection.PoolParams params = p.poolParams().get(poolHex);
    params.rewardAccount()[0] ^= 0x7F;
    params.owners().get(0)[0] ^= 0x7F;

    assertArrayEquals(vrf, p.poolVrf(poolId).orElseThrow());
    assertArrayEquals(poolId, p.delegationOf(neutral(staker)).orElseThrow());
    assertTrue(p.isRegisteredDRep(neutral(drep)));
    assertArrayEquals(Fixtures.bytes(29, 0x44), p.poolParams().get(poolHex).rewardAccount());
    assertArrayEquals(Fixtures.hash28(0x77), p.poolParams().get(poolHex).owners().get(0));
  }

  @Test
  void invalidTransactionAppliesNoCertificates() {
    LedgerProjection p = new LedgerProjection();
    p.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(0x10, List.of(new Cert.PoolRegister(poolId, vrf))),
                    Fixtures.emptyWits(),
                    null,
                    false))));
    assertEquals(0, p.registeredPoolCount(), "phase-2-failed tx registers no pool");
  }

  private static com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Credential
      neutral(Credential credential) {
    return new com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Credential(
        credential.isScript(), credential.hash());
  }

  private static com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.ActionId neutral(
      Governance.GovActionId actionId) {
    return new com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.ActionId(
        actionId.txId(), actionId.index());
  }

  private static com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Voter neutral(
      Governance.Voter voter) {
    return new com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Voter(
        com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Role.valueOf(
            voter.role().name()),
        voter.hash());
  }
}
