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

import static com.zw3rk.bean.node.Ws39SettledFixtures.filled;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * WS95 (owner approval 2026-10-02: unconditional closure placement). WS94 placed a certified
 * Endorser Block closure in the parent's epoch only when a caller armed the epoch tick ({@code
 * GovernanceTracker#foldAtTick}); a direct fold kept the closure after the block's own transactions
 * in the block's epoch. The rule is upstream's for every application of a CertRB: the closure goes
 * onto the parent's UNTICKED state, then the CertRB is {@code tickThenApply}-ed
 * (ouroboros-consensus {@code 27fa649} {@code Storage/LedgerDB/Forker.hs:651-662}; the replay of a
 * stored block does the same, {@code :574-594}). The closure runs LEDGER under {@code mkMempoolEnv
 * nes (tip slot of the parent)} ({@code Shelley/Ledger/Leios.hs:187}): {@code ledgerEpochNo =
 * Nothing} and the unticked {@code curPParams} (cardano-ledger {@code d93c6546} {@code
 * Shelley/API/Mempool.hs:363-376}), so the epoch is the parent slot's ({@code
 * Dijkstra/Rules/Ledger.hs:416}) and GOV stamps that epoch and that epoch's lifetime ({@code
 * Conway/Rules/Gov.hs:401-417,561-563}).
 */
final class Regression_ws95_direct_governance_fold_places_the_closure_before_the_tick {

  private static final long EPOCH = 86_400L; // preview's linear schedule

  /** (+) A direct fold of a block opening epoch 1 puts its closure's proposal in epoch 0. */
  @Test
  void aDirectFoldPutsABoundaryClosureInTheParentsEpoch() {
    AtomicLong lifetime = new AtomicLong(100);
    GovernanceTracker gov = tracker(lifetime);
    var parent = SyntheticLeiosBlocks.v2Block(1, 10L, filled(32, 1), null, false, null, List.of());
    gov.applyBlock(new LedgerPoint(10L, parent.headerHash()), parent.block());

    byte[] proposal = infoProposalTx(0x21);
    var crossing =
        SyntheticLeiosBlocks.v2Block(
            2, EPOCH + 5, parent.headerHash(), null, false, null, List.of());
    gov.applyBlock(
        new LedgerPoint(EPOCH + 5, crossing.headerHash()),
        crossing.block(),
        List.of(standaloneTx(proposal)));

    GovState.ProposalMeta meta = gov.govState().proposalMeta(idOf(proposal)).orElseThrow();
    assertEquals(0, meta.proposedIn(), "gasProposedIn = the parent's epoch");
    assertEquals(100, meta.expiresAfter(), "gasExpiresAfter = the parent's epoch + lifetime");
  }

  /** (−) A closure certified inside an epoch belongs to that epoch. */
  @Test
  void aDirectFoldInsideAnEpochKeepsThatEpoch() {
    AtomicLong lifetime = new AtomicLong(100);
    GovernanceTracker gov = tracker(lifetime);
    var parent =
        SyntheticLeiosBlocks.v2Block(1, EPOCH + 5, filled(32, 1), null, false, null, List.of());
    gov.applyBlock(new LedgerPoint(EPOCH + 5, parent.headerHash()), parent.block());

    byte[] proposal = infoProposalTx(0x22);
    var cert =
        SyntheticLeiosBlocks.v2Block(
            2, EPOCH + 10, parent.headerHash(), null, false, null, List.of());
    gov.applyBlock(
        new LedgerPoint(EPOCH + 10, cert.headerHash()),
        cert.block(),
        List.of(standaloneTx(proposal)));

    GovState.ProposalMeta meta = gov.govState().proposalMeta(idOf(proposal)).orElseThrow();
    assertEquals(1, meta.proposedIn());
    assertEquals(101, meta.expiresAfter());
  }

  private static GovernanceTracker tracker(AtomicLong lifetime) {
    return new GovernanceTracker(
        GovState.EMPTY,
        VoteDelegationState.EMPTY,
        EpochSchedule.forNetwork("preview")::epochOf,
        lifetime::get);
  }

  private static Governance.GovActionId idOf(byte[] body) {
    return new Governance.GovActionId(ConwayTx.txId(body), 0);
  }

  /** {@code { 0: [], 1: [], 2: 0, 20: [ info_action proposal ] }}, anchor varied by {@code tag}. */
  static byte[] infoProposalTx(int tag) {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    System.arraycopy(filled(28, 0x11), 0, rewardAccount, 1, 28);
    CborWriter w = new CborWriter().writeMapHeader(4);
    w.writeUInt(0).writeArrayHeader(0).writeUInt(1).writeArrayHeader(0).writeUInt(2).writeUInt(0);
    w.writeUInt(20).writeArrayHeader(1);
    w.writeArrayHeader(4)
        .writeUInt(100_000_000_000L)
        .writeBytes(rewardAccount)
        .writeArrayHeader(1)
        .writeUInt(6) // info_action
        .writeArrayHeader(2)
        .writeBytes(filled(8, tag))
        .writeBytes(filled(32, tag));
    return w.toByteArray();
  }

  /** The EB wire form: a standalone transaction {@code [body, wits, is_valid, aux]}. */
  static byte[] standaloneTx(byte[] body) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }
}
