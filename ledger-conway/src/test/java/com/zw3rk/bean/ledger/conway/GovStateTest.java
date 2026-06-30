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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.TxGovernance;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Increment 2: folding per-tx governance into the accumulating {@link GovState}. */
final class GovStateTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static ProposalProcedure info(long deposit) {
    return new ProposalProcedure(deposit, filled(29, 0xE0), new GovAction.InfoAction());
  }

  @Test
  void tablesProposalsByTxIdAndIndex() {
    byte[] txId = filled(32, 0x01);
    ProposalProcedure p0 = info(1_000_000L);
    ProposalProcedure p1 =
        new ProposalProcedure(
            2_000_000L,
            filled(29, 0xE1),
            new GovAction.HardForkInitiation(Optional.empty(), new ProtocolVersion(11, 0)));

    GovState gs = GovState.EMPTY.applyTx(txId, new TxGovernance(List.of(p0, p1), Map.of()));

    assertEquals(2, gs.tabledCount());
    assertEquals(1_000_000L, gs.proposal(new GovActionId(txId, 0)).orElseThrow().deposit());
    assertInstanceOf(
        GovAction.HardForkInitiation.class,
        gs.proposal(new GovActionId(txId, 1)).orElseThrow().action());
  }

  @Test
  void recordsAndOverwritesVotes() {
    byte[] txId = filled(32, 0x01);
    GovActionId id = new GovActionId(txId, 0);
    Voter drep = new Voter(Role.DREP_KEY, filled(28, 0xAB));

    GovState gs =
        GovState.EMPTY.applyTx(
            txId, new TxGovernance(List.of(info(1_000_000L)), Map.of(drep, Map.of(id, Vote.YES))));
    assertEquals(Vote.YES, gs.votesFor(id).get(drep));

    // A later tx in which the same DRep changes its vote — the latest wins.
    gs =
        gs.applyTx(
            filled(32, 0x02), new TxGovernance(List.of(), Map.of(drep, Map.of(id, Vote.NO))));
    assertEquals(Vote.NO, gs.votesFor(id).get(drep));
    assertEquals(1, gs.tabledCount()); // the second tx tabled nothing
  }

  @Test
  void applyTxIsFunctional() {
    GovState gs0 = GovState.EMPTY;
    GovState gs1 = gs0.applyTx(filled(32, 0x01), new TxGovernance(List.of(info(1L)), Map.of()));
    assertEquals(0, gs0.tabledCount(), "original GovState unchanged");
    assertEquals(1, gs1.tabledCount());
    // An empty TxGovernance is a no-op (same instance).
    assertTrue(gs1 == gs1.applyTx(filled(32, 0x02), TxGovernance.EMPTY));
  }

  @Test
  void votesAreCopyOnWriteAcrossApplyTx() {
    // Structural sharing in applyTx must be copy-on-write: a later tx voting on an already-tabled
    // action must not mutate the earlier GovState's (shared) inner vote map.
    byte[] txId = filled(32, 0x01);
    GovActionId id = new GovActionId(txId, 0);
    Voter d1 = new Voter(Role.DREP_KEY, filled(28, 0xA1));
    Voter d2 = new Voter(Role.DREP_KEY, filled(28, 0xA2));

    GovState gs1 =
        GovState.EMPTY.applyTx(
            txId, new TxGovernance(List.of(info(1L)), Map.of(d1, Map.of(id, Vote.YES))));
    GovState gs2 =
        gs1.applyTx(filled(32, 0x02), new TxGovernance(List.of(), Map.of(d2, Map.of(id, Vote.NO))));

    assertEquals(1, gs1.votesFor(id).size(), "earlier state's votes unchanged by the later tx");
    assertEquals(Vote.YES, gs1.votesFor(id).get(d1));
    assertEquals(2, gs2.votesFor(id).size(), "new state has both voters");
    assertEquals(Vote.NO, gs2.votesFor(id).get(d2));
  }

  @Test
  void removeProposalsDropsTabledAndVotes() {
    byte[] tx1 = filled(32, 0x01);
    byte[] tx2 = filled(32, 0x02);
    GovActionId id1 = new GovActionId(tx1, 0);
    GovActionId id2 = new GovActionId(tx2, 0);
    Voter d = new Voter(Role.DREP_KEY, filled(28, 0xAB));

    GovState gs =
        GovState.EMPTY
            .applyTx(tx1, new TxGovernance(List.of(info(1L)), Map.of(d, Map.of(id1, Vote.YES))))
            .applyTx(tx2, new TxGovernance(List.of(info(2L)), Map.of(d, Map.of(id2, Vote.YES))));
    assertEquals(2, gs.tabledCount());

    GovState pruned = gs.removeProposals(List.of(id1));
    assertEquals(1, pruned.tabledCount());
    assertTrue(pruned.proposal(id1).isEmpty(), "removed proposal dropped");
    assertTrue(pruned.votesFor(id1).isEmpty(), "its accumulated votes dropped too");
    assertEquals(Vote.YES, pruned.votesFor(id2).get(d), "the other proposal's votes kept");
    assertEquals(2, gs.tabledCount(), "original GovState unchanged (functional)");
    assertTrue(pruned == pruned.removeProposals(List.of()), "empty removal is a no-op");
  }

  @Test
  void applyAllEqualsSequentialApplyTx() {
    byte[] tx1 = filled(32, 0x01);
    byte[] tx2 = filled(32, 0x02);
    GovActionId id1 = new GovActionId(tx1, 0);
    Voter d1 = new Voter(Role.DREP_KEY, filled(28, 0xA1));
    Voter d2 = new Voter(Role.DREP_KEY, filled(28, 0xA2));

    // Per-tx folding vs one batched fold of the same two txs — must be result-identical.
    GovState seq =
        GovState.EMPTY
            .applyTx(tx1, new TxGovernance(List.of(info(1L)), Map.of(d1, Map.of(id1, Vote.YES))))
            .applyTx(tx2, new TxGovernance(List.of(), Map.of(d2, Map.of(id1, Vote.NO))));
    GovState batch =
        GovState.EMPTY.applyAll(
            List.of(
                new GovState.TxGov(
                    tx1, new TxGovernance(List.of(info(1L)), Map.of(d1, Map.of(id1, Vote.YES)))),
                new GovState.TxGov(
                    tx2, new TxGovernance(List.of(), Map.of(d2, Map.of(id1, Vote.NO))))));

    assertEquals(seq.tabledCount(), batch.tabledCount());
    assertEquals(seq.votesFor(id1), batch.votesFor(id1));
    assertEquals(Vote.YES, batch.votesFor(id1).get(d1));
    assertEquals(Vote.NO, batch.votesFor(id1).get(d2));
    assertTrue(GovState.EMPTY == GovState.EMPTY.applyAll(List.of()), "empty batch is a no-op");
  }

  @Test
  void compactVotesPreservesLatestVotes() {
    byte[] tx1 = filled(32, 0x01);
    byte[] tx2 = filled(32, 0x02);
    byte[] tx3 = filled(32, 0x03);
    GovActionId id = new GovActionId(tx1, 0);
    Voter d1 = new Voter(Role.DREP_KEY, filled(28, 0xA1));
    Voter d2 = new Voter(Role.DREP_KEY, filled(28, 0xA2));

    GovState gs =
        GovState.EMPTY
            .applyTx(tx1, new TxGovernance(List.of(info(1L)), Map.of(d1, Map.of(id, Vote.YES))))
            .applyTx(tx2, new TxGovernance(List.of(), Map.of(d2, Map.of(id, Vote.NO))))
            .applyTx(tx3, new TxGovernance(List.of(), Map.of(d1, Map.of(id, Vote.ABSTAIN))));
    GovState compacted = gs.compactVotes();

    assertEquals(gs.votesFor(id), compacted.votesFor(id));
    assertEquals(Vote.ABSTAIN, compacted.votesFor(id).get(d1), "latest vote wins");
    assertEquals(Vote.NO, compacted.votesFor(id).get(d2));
  }

  @Test
  void fromTxBodyExtractsGovernanceAndSkipsOtherKeys() {
    byte[] txId = filled(32, 0xCD);
    // transaction_body { 0: [], 2: fee, 19: voting_procedures, 20: proposal_procedures }
    CborWriter w =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs (skipped)
            .writeUInt(2)
            .writeUInt(170_000L) // fee (skipped)
            // key 19: voting_procedures { voter => { gov_action_id => [vote, nil] } }
            .writeUInt(19)
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(2) // DRep key voter
            .writeBytes(filled(28, 0xAB))
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeBytes(txId)
            .writeUInt(0) // gov_action_id
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeNull() // [Yes, nil]
            // key 20: proposal_procedures [ [deposit, reward_account, [6], anchor] ]
            .writeUInt(20)
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(1_000_000L)
            .writeBytes(filled(29, 0xE0))
            .writeArrayHeader(1)
            .writeUInt(6); // gov_action InfoAction
    w.writeArrayHeader(2).writeBytes(filled(8, 1)).writeBytes(filled(32, 2)); // anchor

    TxGovernance g = Governance.fromTxBody(w.toByteArray());
    assertEquals(1, g.proposals().size());
    assertInstanceOf(GovAction.InfoAction.class, g.proposals().get(0).action());
    assertEquals(1, g.votes().size());
    assertEquals(
        Vote.YES,
        g.votes().get(new Voter(Role.DREP_KEY, filled(28, 0xAB))).get(new GovActionId(txId, 0)));
  }

  // ---- residual 2: per-proposal GovActionState meta (proposedIn/expiresAfter/verbatim procedure) --

  @Test
  void recordsProposalMetaForByteExactGovActionState() {
    byte[] txId = filled(32, 0x09);
    GovActionId id = new GovActionId(txId, 0);
    byte[] rawProcedure =
        new CborWriter()
            .writeArrayHeader(4)
            .writeUInt(1_000_000L)
            .writeBytes(filled(29, 0xE0))
            .writeArrayHeader(1)
            .writeUInt(6)
            .writeNull()
            .toByteArray();
    long proposedIn = 305;
    long lifetime = 30;
    GovState gs =
        GovState.EMPTY.applyAll(
            List.of(
                new GovState.TxGov(
                    txId,
                    new TxGovernance(List.of(info(1_000_000L)), Map.of()),
                    List.of(rawProcedure),
                    proposedIn,
                    lifetime)));
    GovState.ProposalMeta meta = gs.proposalMeta(id).orElseThrow();
    assertEquals(proposedIn, meta.proposedIn(), "gasProposedIn = the tabling epoch");
    assertEquals(proposedIn + lifetime, meta.expiresAfter(), "gasExpiresAfter = proposedIn+lifetime");
    org.junit.jupiter.api.Assertions.assertArrayEquals(rawProcedure, meta.rawProcedure());
    assertEquals(List.of(id), gs.postSnapshotProposalIds());
  }

  @Test
  void legacyApplyTxRecordsNoMeta() {
    // The meta-less applyTx (and seeded()) must record no ProposalMeta — snapshot/legacy proposals
    // are served verbatim, not re-serialised from this state.
    byte[] txId = filled(32, 0x0A);
    GovState gs = GovState.EMPTY.applyTx(txId, new TxGovernance(List.of(info(1L)), Map.of()));
    assertTrue(gs.proposalMeta(new GovActionId(txId, 0)).isEmpty());
    assertTrue(gs.postSnapshotProposalIds().isEmpty());
  }

  @Test
  void removeProposalsDropsMeta() {
    byte[] txId = filled(32, 0x0B);
    GovActionId id = new GovActionId(txId, 0);
    byte[] rawProcedure = new CborWriter().writeArrayHeader(0).toByteArray();
    GovState gs =
        GovState.EMPTY.applyAll(
            List.of(
                new GovState.TxGov(
                    txId, new TxGovernance(List.of(info(1L)), Map.of()), List.of(rawProcedure), 1, 1)));
    assertTrue(gs.proposalMeta(id).isPresent());
    GovState removed = gs.removeProposals(List.of(id));
    assertTrue(removed.proposalMeta(id).isEmpty(), "meta dropped with the enacted/expired proposal");
    assertTrue(removed.postSnapshotProposalIds().isEmpty());
  }
}
