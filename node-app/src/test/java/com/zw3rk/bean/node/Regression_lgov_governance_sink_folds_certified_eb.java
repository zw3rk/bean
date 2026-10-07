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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression L-GOV (the wiring half): the governance fold must sit <b>behind the same certified-EB
 * decorator as the UTxO and σ folds</b>, not beside it.
 *
 * <p>Teaching {@link GovernanceTracker} to fold an EB closure is only half the fix. A certified
 * EB's transactions never travel in the ranking block's body: {@code EbFoldingBlockSink} resolves
 * them at the certifying RB and hands them to its delegate through {@code applyCertifiedBlock}.
 * {@code NodeBootstrap.composeFollowSink} received the governance tracker BARE, so nothing ever
 * called that overload on it — every proposal, vote and DRep certificate carried by a certified
 * Endorser Block was invisible to the view {@code GovernanceEnactor} ratifies from and the node
 * serves, even after the era gate was widened. {@code FullNodeMain} now wraps it exactly as it
 * wraps the σ tracker, at its existing position in the fan-out order.
 *
 * <p>{@link #aBareGovernanceTrackerNeverSeesTheCertifiedClosure} is the (−) twin: it drives the
 * identical blocks straight into the tracker and shows the closure is simply not there. That is the
 * shape of the bug, and the reason the wrapper — not just the tracker — is the fix.
 */
final class Regression_lgov_governance_sink_folds_certified_eb {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final byte[] EMPTY_WITNESS_SET = new CborWriter().writeMapHeader(0).toByteArray();

  /** {@code transaction_body { 0: inputs, 20: proposal_procedures [ InfoAction ] }}. */
  private static byte[] proposalBody(long deposit) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(20)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(deposit)
        .writeBytes(filled(29, 0xE0))
        .writeArrayHeader(1)
        .writeUInt(6) // InfoAction
        .writeArrayHeader(2)
        .writeBytes(filled(8, 1))
        .writeBytes(filled(32, 2))
        .toByteArray();
  }

  /** The EB wire form: a standalone Conway transaction {@code [body, wits, is_valid, aux]}. */
  private static byte[] standaloneTx(byte[] body) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(EMPTY_WITNESS_SET)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static LedgerPoint at(long slot, byte[] hash) {
    return new LedgerPoint(slot, hash);
  }

  private static Governance.GovActionId actionOf(byte[] body) {
    return new Governance.GovActionId(ConwayTx.txId(body), 0);
  }

  private static final byte[] ANNOUNCED_EB = filled(32, 0x0E);
  private static final long ANNOUNCE_SLOT = 100L;

  private static SyntheticLeiosBlocks.Built announcer() {
    return SyntheticLeiosBlocks.v2Block(
        1,
        ANNOUNCE_SLOT,
        filled(32, 1),
        SyntheticLeiosBlocks.announcement(ANNOUNCED_EB, 1082),
        false,
        null,
        List.of());
  }

  private static SyntheticLeiosBlocks.Built certRb(byte[] prevHash) {
    return SyntheticLeiosBlocks.v2Block(
        2, 111, prevHash, null, true, SyntheticLeiosBlocks.wellFormedCertificate(), List.of());
  }

  /** (+) The composition FullNodeMain builds: the EB's proposal reaches the governance view. */
  @Test
  void theEbWrappedGovernanceSinkFoldsACertifiedEbsProposal() {
    byte[] proposal = proposalBody(1_000_000L);
    List<byte[]> closure = List.of(standaloneTx(proposal));

    GovernanceTracker governance = new GovernanceTracker();
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            governance,
            (slot, ebHash) -> slot == ANNOUNCE_SLOT ? Optional.of(closure) : Optional.empty());

    SyntheticLeiosBlocks.Built announce = announcer();
    sink.applyBlock(at(ANNOUNCE_SLOT, announce.headerHash()), announce.block());
    assertEquals(
        0,
        governance.govState().tabledCount(),
        "an announced-but-uncertified EB must not table anything — the certificate is what folds");

    SyntheticLeiosBlocks.Built cert = certRb(announce.headerHash());
    sink.applyBlock(at(111, cert.headerHash()), cert.block());

    assertEquals(1, governance.govState().tabledCount(), "the certified EB's proposal is tabled");
    assertTrue(governance.govState().proposal(actionOf(proposal)).isPresent());
    assertEquals(0, governance.droppedTxCount(), "…folded, not counted as a hole");
  }

  /**
   * (−) The shipped wiring before this fix: the same blocks, straight into the tracker. Nothing
   * resolves the closure, so nothing of the certified EB is in the governance view. This is what
   * every magic-164 certified EB did to the served proposal/committee state.
   */
  @Test
  void aBareGovernanceTrackerNeverSeesTheCertifiedClosure() {
    byte[] proposal = proposalBody(1_000_000L);

    GovernanceTracker governance = new GovernanceTracker();
    SyntheticLeiosBlocks.Built announce = announcer();
    governance.applyBlock(at(ANNOUNCE_SLOT, announce.headerHash()), announce.block());
    SyntheticLeiosBlocks.Built cert = certRb(announce.headerHash());
    governance.applyBlock(at(111, cert.headerHash()), cert.block());

    assertEquals(
        0,
        governance.govState().tabledCount(),
        "unwrapped, the tracker is handed empty ranking-block bodies and nothing else");
    assertFalse(governance.govState().proposal(actionOf(proposal)).isPresent());
  }

  /** (+) A rollback through the decorator unwinds the EB-tabled proposal with its block. */
  @Test
  void aRollbackThroughTheDecoratorUnwindsTheCertifiedEbsProposal() {
    byte[] proposal = proposalBody(2_000_000L);
    List<byte[]> closure = List.of(standaloneTx(proposal));

    GovernanceTracker governance = new GovernanceTracker();
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            governance,
            (slot, ebHash) -> slot == ANNOUNCE_SLOT ? Optional.of(closure) : Optional.empty());

    SyntheticLeiosBlocks.Built announce = announcer();
    sink.applyBlock(at(ANNOUNCE_SLOT, announce.headerHash()), announce.block());
    SyntheticLeiosBlocks.Built cert = certRb(announce.headerHash());
    sink.applyBlock(at(111, cert.headerHash()), cert.block());
    assertEquals(1, governance.govState().tabledCount());

    sink.rollbackTo(at(ANNOUNCE_SLOT, announce.headerHash()));

    assertEquals(
        0,
        governance.govState().tabledCount(),
        "the EB-carried proposal unwinds with the block that certified it");
  }
}
