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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.NonSegregatedBlockBody;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression L-GOV: <b>governance must follow the chain bean actually follows</b> — Dijkstra
 * ranking blocks in every body shape, and the transaction closure of a certified Endorser Block.
 *
 * <p>{@code GovernanceTracker.applyBlock} gated on {@code BlockView.isConway()} and then decoded
 * {@code ConwayBlockBody.decode(block.bodySegments())}. After the Conway→Dijkstra fork — which
 * magic-164 is past (W36) — that returns before folding anything, so every ranking-block proposal,
 * vote and DRep certificate was skipped while the UTxO and CertState folds kept advancing, and a
 * certified EB's governance had no route into this sink at all. {@code GovernanceEnactor} ratifies
 * from this live {@code GovState}, so a post-fork ParameterChange or HardForkInitiation could never
 * enact, and the pparams / committee state the node serves described the Conway tip.
 *
 * <p><b>The trap this pins.</b> Flipping the gate to {@code isParsed()} is NOT the fix. A CIP-176
 * Dijkstra body is ONE {@code block_body} element, so {@code ConwayBlockBody.decode(segments)}
 * indexes segment 1 and throws — a flipped gate over that decode wedges the follow loop, and behind
 * a catch it folds nothing while looking fixed. {@link #theNaiveEraFlipFoldsNothing} runs the naive
 * implementation inline and shows it tables nothing; every test here would still fail with it. The
 * fix is {@link ConwayShapedBody#of}, the seam the UTxO and σ folds already use.
 */
final class Regression_lgov_governance_follows_dijkstra_and_certified_ebs {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final byte[] EMPTY_WITNESS_SET = new CborWriter().writeMapHeader(0).toByteArray();

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, filled(32, (int) (slot & 0xFF)));
  }

  // ---- bodies ----------------------------------------------------------------------------------

  /**
   * {@code transaction_body { 0: inputs, 20: proposal_procedures [ [deposit, reward, [6], anchor] ]
   * }} — one InfoAction proposal. The deposit distinguishes otherwise-identical bodies, so each
   * yields its own tx id and therefore its own {@code GovActionId}.
   */
  private static byte[] proposalBody(long deposit) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0) // inputs
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2) // fee
        .writeUInt(0)
        .writeUInt(20)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(deposit)
        .writeBytes(filled(29, 0xE0)) // reward_account
        .writeArrayHeader(1)
        .writeUInt(6) // gov_action = InfoAction
        .writeArrayHeader(2)
        .writeText("u") // anchor url: Url is text (BaseTypes.hs:679-686)
        .writeBytes(filled(32, 2)) // anchor
        .toByteArray();
  }

  /**
   * {@code transaction_body { 0: inputs, 1: [], 2: 0, 4: certificates [ (9, stake_credential, drep)
   * ] }}.
   */
  private static byte[] voteDelegationBody(byte[] staker, byte[] dRep) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2) // fee
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(9) // vote_deleg_cert
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(staker)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(dRep)
        .toByteArray();
  }

  /**
   * {@code transaction_body { 0: inputs, 19: voting_procedures { [2, voterHash]: { [txId, idx]:
   * [vote, nil] } } }} — one DRep-key vote on an existing gov-action id.
   */
  private static byte[] voteBody(byte[] actionTxId, int actionIndex, byte[] voterHash) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2) // fee
        .writeUInt(0)
        .writeUInt(19)
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeUInt(2) // voter tag: DREP_KEY
        .writeBytes(voterHash)
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeBytes(actionTxId)
        .writeUInt(actionIndex)
        .writeArrayHeader(2)
        .writeUInt(0) // Vote.NO
        .writeNull()
        .toByteArray();
  }

  // ---- blocks ----------------------------------------------------------------------------------

  /** A 10-field Praos header, the layout Conway and Dijkstra share. */
  private static byte[] praosHeader(long slot) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1) // block_number
        .writeUInt(slot)
        .writeNull() // prev_hash
        .writeBytes(filled(32, 0xC0)) // issuer_vkey
        .writeBytes(filled(32, 0x22)) // vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44)) // vrf_cert
        .writeUInt(0) // block_body_size
        .writeBytes(filled(32, 0x00)) // block_body_hash
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66)) // operational_cert
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0) // protocol_version
        .writeBytes(filled(448, 0x77)) // body_signature (kes)
        .toByteArray();
  }

  /**
   * The shape the respun magic-164 net forges: {@code [8, [header, block_body]]} — arm 8, ONE body
   * element, {@code prototype-2026w36} {@code block_transaction}s carrying their own {@code
   * is_valid} (cardano-ledger {@code 1587f21a}, {@code dijkstra.cddl:5-9}).
   */
  private static byte[] dijkstraCip176Block(long slot, List<byte[]> bodies, List<Boolean> valid) {
    java.util.List<byte[]> txs = new java.util.ArrayList<>();
    for (int i = 0; i < bodies.size(); i++) {
      txs.add(
          NonSegregatedBlockBody.blockTransaction(
              bodies.get(i), EMPTY_WITNESS_SET, null, valid.get(i)));
    }
    byte[] blockBody = NonSegregatedBlockBody.assembleW36(txs, Optional.empty(), Optional.empty());
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8) // Dijkstra cardanoBlock arm
        .writeArrayHeader(2)
        .writeEncoded(praosHeader(slot))
        .writeEncoded(blockBody)
        .toByteArray();
  }

  /** The legacy segregated Dijkstra ranking block: arm 8, header + six segments. */
  private static byte[] dijkstraSegregatedBlock(long slot, byte[]... bodies) {
    CborWriter txSeg = new CborWriter().writeArrayHeader(bodies.length);
    for (byte[] b : bodies) {
      txSeg.writeEncoded(b);
    }
    CborWriter witSeg = new CborWriter().writeArrayHeader(bodies.length);
    for (int i = 0; i < bodies.length; i++) {
      witSeg.writeEncoded(EMPTY_WITNESS_SET);
    }
    byte[] emptyArray = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8)
        .writeArrayHeader(7)
        .writeEncoded(praosHeader(slot))
        .writeEncoded(txSeg.toByteArray())
        .writeEncoded(witSeg.toByteArray())
        .writeEncoded(emptyMap)
        .writeEncoded(emptyArray)
        .writeNull() // leios_cert
        .writeNull() // peras_cert
        .toByteArray();
  }

  /** A Conway block: arm 7, header + the four segregated-witness segments. */
  private static byte[] conwayBlock(long slot, byte[]... bodies) {
    CborWriter txSeg = new CborWriter().writeArrayHeader(bodies.length);
    for (byte[] b : bodies) {
      txSeg.writeEncoded(b);
    }
    CborWriter witSeg = new CborWriter().writeArrayHeader(bodies.length);
    for (int i = 0; i < bodies.length; i++) {
      witSeg.writeEncoded(EMPTY_WITNESS_SET);
    }
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(7) // Conway cardanoBlock arm
        .writeArrayHeader(5)
        .writeEncoded(praosHeader(slot))
        .writeEncoded(txSeg.toByteArray())
        .writeEncoded(witSeg.toByteArray())
        .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
        .writeEncoded(new CborWriter().writeArrayHeader(0).toByteArray())
        .toByteArray();
  }

  /**
   * One EB closure entry in the wire form the Leios EB layer diffuses: a standalone Conway
   * transaction {@code [body, witness_set, is_valid, auxiliary_data]}.
   */
  private static byte[] standaloneTx(byte[] body, boolean valid) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(EMPTY_WITNESS_SET)
        .writeBool(valid)
        .writeNull()
        .toByteArray();
  }

  private static Governance.GovActionId actionOf(byte[] body, int index) {
    return new Governance.GovActionId(ConwayTx.txId(body), index);
  }

  // ---- (−) the era gate: a Dijkstra ranking block's governance was skipped ----------------------

  /**
   * (−→+) The CIP-176 case, and the whole trap in one test. With the Conway-only gate this tabled
   * nothing. With the naive {@code isParsed()} flip it still tables nothing (or wedges) — which is
   * exactly what the first assertion pins: the naive decode THROWS on this body.
   */
  @Test
  void aDijkstraCip176RankingBlockTablesItsProposal() {
    byte[] body = proposalBody(1_000_000L);
    byte[] block = dijkstraCip176Block(853_600L, List.of(body), List.of(true));

    BlockView view = BlockView.decode(block);
    assertTrue(view.isDijkstra(), "arm 8");
    assertFalse(view.isConway(), "…so the old gate returned before folding anything");
    assertTrue(
        view.isNonSegregatedDijkstra(), "one block_body element — the respun magic-164 wire");

    // THE TRAP: the decode the old code used cannot read this body at all, so a bare era-gate flip
    // either wedges the follow loop or silently folds nothing behind a catch.
    assertThrows(
        RuntimeException.class,
        () -> ConwayBlockBody.decode(view.bodySegments()),
        "ConwayBlockBody.decode(segments) must still refuse a one-element CIP-176 body — if this"
            + " ever stops throwing, the naive-flip discriminator below is no longer a test");

    GovernanceTracker t = new GovernanceTracker();
    t.applyBlock(point(853_600L), block); // must not throw

    assertEquals(1, t.govState().tabledCount(), "the proposal is tabled");
    assertTrue(
        t.govState().proposal(actionOf(body, 0)).isPresent(),
        "…under the BODY's own gov action id (txId, 0)");
    assertEquals(
        0,
        t.droppedTxCount(),
        "and it was FOLDED, not swallowed — a drop here is the swallowed-exception shape of the"
            + " naive flip wearing the fix's clothes");
  }

  /**
   * The naive fix, executed. This is the implementation the review warned about — gate on {@code
   * isParsed()}, keep {@code ConwayBlockBody.decode(block.bodySegments())}, contain the throw the
   * way the tracker contains a per-transaction decode failure. It tables nothing, so every (+)
   * assertion in this class fails under it. Running it here is what makes "we did not merely appear
   * to fix this" checkable rather than asserted.
   */
  @Test
  void theNaiveEraFlipFoldsNothing() {
    byte[] body = proposalBody(1_000_000L);
    BlockView view = BlockView.decode(dijkstraCip176Block(853_600L, List.of(body), List.of(true)));

    GovState naive = GovState.EMPTY;
    boolean swallowed = false;
    if (view.isParsed()) { // the naive flip
      try {
        ConwayBlockBody decoded = ConwayBlockBody.decode(view.bodySegments());
        for (ConwayBlockBody.BlockTransaction bt : decoded.transactions()) {
          naive =
              naive.applyTx(ConwayTx.txId(bt.bodyBytes()), Governance.fromTxBody(bt.bodyBytes()));
        }
      } catch (RuntimeException swallowedAsASkip) {
        swallowed = true;
      }
    }
    assertTrue(swallowed, "the naive decode throws on a CIP-176 body");
    assertEquals(0, naive.tabledCount(), "…so the naive flip tables NOTHING — the bug, unchanged");

    // The seam that does work, over the identical bytes.
    GovState fixed = GovState.EMPTY;
    for (ConwayBlockBody.BlockTransaction bt : ConwayShapedBody.of(view).transactions()) {
      fixed = fixed.applyTx(ConwayTx.txId(bt.bodyBytes()), Governance.fromTxBody(bt.bodyBytes()));
    }
    assertEquals(1, fixed.tabledCount(), "ConwayShapedBody.of reads the same block correctly");
  }

  /** (−→+) The legacy six-segment Dijkstra ranking block: skipped by the era gate alone. */
  @Test
  void aLegacySegregatedDijkstraRankingBlockTablesItsProposal() {
    byte[] body = proposalBody(2_000_000L);
    GovernanceTracker t = new GovernanceTracker();
    t.applyBlock(point(900_000L), dijkstraSegregatedBlock(900_000L, body));

    assertEquals(1, t.govState().tabledCount());
    assertTrue(t.govState().proposal(actionOf(body, 0)).isPresent());
    assertEquals(0, t.droppedTxCount());
  }

  /** (−→+) DRep vote-delegation certificates on a Dijkstra ranking block were skipped too. */
  @Test
  void aDijkstraRankingBlockRecordsVoteDelegations() {
    byte[] staker = filled(28, 0xB1);
    byte[] dRep = filled(28, 0xB2);
    GovernanceTracker t = new GovernanceTracker();
    t.applyBlock(
        point(853_700L),
        dijkstraCip176Block(853_700L, List.of(voteDelegationBody(staker, dRep)), List.of(true)));

    assertTrue(
        t.delegationState().delegationOf(Credential.keyHash(staker)).isPresent(),
        "a DRep delegation on a Dijkstra RB must reach the vote-delegation view");
  }

  /** (+) A Conway block still folds exactly as it did — the era gate widened, it did not move. */
  @Test
  void aConwayBlockStillFoldsAsBefore() {
    byte[] body = proposalBody(3_000_000L);
    GovernanceTracker t = new GovernanceTracker();
    t.applyBlock(point(500L), conwayBlock(500L, body));

    assertEquals(1, t.govState().tabledCount());
    assertTrue(t.govState().proposal(actionOf(body, 0)).isPresent());
    assertEquals(0, t.droppedTxCount());
  }

  /** (+) A pre-Conway / unparsed era is still skipped — the gate did not become "fold anything". */
  @Test
  void anUnparsedEraIsStillSkipped() {
    byte[] babbage =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(6) // Babbage — an era bean does not parse here
            .writeArrayHeader(1)
            .writeArrayHeader(0)
            .toByteArray();
    GovernanceTracker t = new GovernanceTracker();
    t.applyBlock(point(10L), babbage);

    assertEquals(0, t.govState().tabledCount());
    assertEquals(0, t.droppedTxCount());
  }

  // ---- (−) the certified-EB closure never reached this fold ------------------------------------

  /**
   * (−→+) A quorum-certified Endorser Block's governance. The closure arrives as standalone Conway
   * transactions, which the old fold had no route for at all: {@code BlockSink}'s default {@code
   * applyCertifiedBlock} → 3-arg apply → 2-arg apply DROPPED the closure argument.
   */
  @Test
  void aCertifiedEndorserBlocksProposalAndVoteAreFolded() {
    byte[] proposal = proposalBody(4_000_000L);
    byte[] voter = filled(28, 0xD1);
    byte[] vote = voteBody(ConwayTx.txId(proposal), 0, voter);

    GovernanceTracker t = new GovernanceTracker();
    t.applyCertifiedBlock(
        point(853_800L),
        dijkstraCip176Block(853_800L, List.of(), List.of()), // an empty-bodied certifying RB
        List.of(standaloneTx(proposal, true), standaloneTx(vote, true)));

    assertEquals(1, t.govState().tabledCount(), "the EB-carried proposal is tabled");
    assertTrue(t.govState().proposal(actionOf(proposal, 0)).isPresent());
    assertEquals(
        1,
        t.govState().votesFor(actionOf(proposal, 0)).size(),
        "…and the EB-carried vote is recorded against it");
    assertEquals(0, t.droppedTxCount());
  }

  /** (+) An EB entry the block marked phase-2-invalid moves collateral only — never governance. */
  @Test
  void aPhase2InvalidEndorserBlockEntryTablesNothing() {
    byte[] proposal = proposalBody(5_000_000L);
    GovernanceTracker t = new GovernanceTracker();
    t.applyCertifiedBlock(
        point(853_900L),
        dijkstraCip176Block(853_900L, List.of(), List.of()),
        List.of(standaloneTx(proposal, false)));

    assertEquals(0, t.govState().tabledCount(), "is_valid=false ⇒ the body's effects do not apply");
    assertEquals(0, t.droppedTxCount(), "…and that is a rule, not a decode failure");
  }

  /** (+) A phase-2-invalid RANKING-block transaction is likewise not folded. */
  @Test
  void aPhase2InvalidRankingBlockTransactionTablesNothing() {
    byte[] proposal = proposalBody(5_500_000L);
    GovernanceTracker t = new GovernanceTracker();
    t.applyBlock(point(854_000L), dijkstraCip176Block(854_000L, List.of(proposal), List.of(false)));

    assertEquals(0, t.govState().tabledCount());
  }

  // ---- rollback: RB and EB governance unwind as ONE block --------------------------------------

  /**
   * (−→+) A reorg must unwind an EB-tabled proposal exactly as it unwinds an RB-tabled one. The EB
   * closure is folded INSIDE the same checkpoint as the RB's own transactions, so one {@code
   * rollbackTo} reverses both — a governance view that cannot unwind a reorg is a different bug,
   * not a fix.
   */
  @Test
  void aReorgUnwindsBothRankingBlockAndEndorserBlockGovernance() {
    byte[] rbProposal = proposalBody(6_000_000L);
    byte[] ebProposal = proposalBody(7_000_000L);

    GovernanceTracker t = new GovernanceTracker();
    t.applyBlock(
        point(1_000L), dijkstraCip176Block(1_000L, List.of(proposalBody(1L)), List.of(true)));
    assertEquals(1, t.govState().tabledCount(), "the surviving block below the fork point");

    t.applyCertifiedBlock(
        point(2_000L),
        dijkstraCip176Block(2_000L, List.of(rbProposal), List.of(true)),
        List.of(standaloneTx(ebProposal, true)));
    assertEquals(3, t.govState().tabledCount(), "RB proposal + EB proposal both tabled");
    assertTrue(t.govState().proposal(actionOf(rbProposal, 0)).isPresent());
    assertTrue(t.govState().proposal(actionOf(ebProposal, 0)).isPresent());

    t.rollbackTo(point(1_000L));

    assertEquals(1, t.govState().tabledCount(), "the whole block — RB and EB — is unwound");
    assertFalse(t.govState().proposal(actionOf(rbProposal, 0)).isPresent());
    assertFalse(
        t.govState().proposal(actionOf(ebProposal, 0)).isPresent(),
        "the EB-carried proposal must unwind with the block that certified it, or a reorg leaves"
            + " governance describing a chain that no longer exists");
    assertTrue(
        t.govState().proposal(actionOf(proposalBody(1L), 0)).isPresent(),
        "…and nothing below the fork point is touched");
  }

  /** (+) Re-applying the same block after a rollback re-tables it once, not twice. */
  @Test
  void reapplyAfterRollbackIsExact() {
    byte[] rbProposal = proposalBody(8_000_000L);
    byte[] ebProposal = proposalBody(9_000_000L);
    byte[] block = dijkstraCip176Block(2_000L, List.of(rbProposal), List.of(true));
    List<byte[]> closure = List.of(standaloneTx(ebProposal, true));

    GovernanceTracker t = new GovernanceTracker();
    t.applyBlock(point(1_000L), dijkstraCip176Block(1_000L, List.of(), List.of()));
    t.applyCertifiedBlock(point(2_000L), block, closure);
    t.rollbackTo(point(1_000L));
    t.applyCertifiedBlock(point(2_000L), block, closure);

    assertEquals(2, t.govState().tabledCount(), "exactly the two proposals, folded once each");
    assertTrue(t.govState().proposal(actionOf(rbProposal, 0)).isPresent());
    assertTrue(t.govState().proposal(actionOf(ebProposal, 0)).isPresent());
  }

  /** (+) The per-point idempotency guard still holds with a closure attached. */
  @Test
  void aReDeliveredBlockDoesNotDoubleFoldItsEndorserBlock() {
    byte[] ebProposal = proposalBody(10_000_000L);
    byte[] block = dijkstraCip176Block(3_000L, List.of(), List.of());
    List<byte[]> closure = List.of(standaloneTx(ebProposal, true));

    GovernanceTracker t = new GovernanceTracker();
    t.applyCertifiedBlock(point(3_000L), block, closure);
    t.applyCertifiedBlock(point(3_000L), block, closure); // catch-up → live overlap re-delivery

    assertEquals(1, t.govState().tabledCount());
    assertEquals(0, t.droppedTxCount());
  }

  /** (+) A malformed EB entry is counted, never thrown — the follow loop must not stall on it. */
  @Test
  void aMalformedEndorserBlockEntryIsCountedNotThrown() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyCertifiedBlock(
        point(4_000L),
        dijkstraCip176Block(4_000L, List.of(), List.of()),
        List.of(new byte[] {0x01})); // a bare uint: neither a body map nor a transaction array

    assertEquals(0, t.govState().tabledCount());
    assertTrue(t.droppedTxCount() > 0, "the hole is counted, not silent");
  }
}
