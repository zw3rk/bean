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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression <b>N11</b>: a rollback of exactly as many blocks as the tracker keeps undo records for
 * must leave the governance, DRep-delegation and committee hot-key state of the block it rolls back
 * to.
 *
 * <p>The tracker keeps one undo record per block, at most {@code maxHistory} of them (production:
 * 2160, the mainnet and preprod {@code k}). Once more blocks than that are folded, the records are
 * those of the newest {@code maxHistory} blocks, and the oldest of them holds the values its block
 * replaced: undoing all of them gives the state of the block {@code maxHistory} below the tip.
 * {@code rollbackTo} undid them all, then found no record left and replaced the result with the
 * state the node booted from. The blocks of the new fork were folded onto that.
 *
 * <p><b>Haskell rule.</b> The ledger has no rollback operation: the state at a block is {@code
 * applyBlock} folded up to that block (cardano-ledger {@code a8202cd7f3} {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Validation.hs:107-141}; {@code
 * cardano-ledger-conway-1.22.1.0} {@code :59-94}). That state holds the governance state ({@code
 * utxosGovState}, {@code eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/Types.hs:202} in
 * both) and, in {@code lsCertState} ({@code :450}; {@code :456}), the DRep delegations and the
 * committee hot keys. {@code securityParameter} is the "Maximum number of blocks we are allowed to
 * roll back" ({@code libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:780-781}; {@code
 * :731-732}), so a rollback of exactly {@code k} blocks is inside the bound. The consensus layer
 * keeps the anchor's state for it: {@code rollbackN n} succeeds for every {@code n <= maxRollback}
 * (ouroboros-consensus {@code 7db3f7c0} {@code
 * ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/V2/LedgerSeq.hs:404-412,
 * 462-466}).
 *
 * <p>The oracle is a second tracker that folds the surviving blocks straight through and is never
 * rolled back. The history depth here is small for speed; production passes 2160 to the same
 * constructor.
 */
final class Regression_n11_rollback_of_k_blocks_restores_the_anchor_state {

  /** Undo records the tracker under test keeps. */
  private static final int K = 6;

  /** Blocks folded before the rollback: more than {@code K}, so the oldest records are gone. */
  private static final int BLOCKS = K + 4;

  /** The history depth of the straight-fold oracle: more than it ever folds. */
  private static final int DEEP = 2160;

  private static final byte[] STAKER = filled(28, 0xA1);
  private static final byte[] COLD = filled(28, 0xC0);

  // ── the three rollback depths ───────────────────────────────────────────────────────────────

  /**
   * (−) The defect. The target is the block exactly {@code K} below the tip: every undo record is
   * above it, and together they restore it. Before the fix the tracker held the boot state instead
   * (one proposal, the boot delegation, the boot hot key), and the fork's first block was folded
   * onto that.
   */
  @Test
  void aRollbackOfExactlyKBlocksLeavesTheStateOfThatBlock() {
    List<byte[]> bodies = bodies(BLOCKS);
    GovernanceTracker tracker = seededTracker(bodies, K);
    fold(tracker, bodies, BLOCKS);
    assertEquals(0, tracker.droppedTxCount(), "the fixture blocks fold whole");
    assertEquals(1 + BLOCKS, tracker.govState().tabledCount(), "one proposal per block and boot");
    int anchor = BLOCKS - K;

    tracker.rollbackTo(point(anchor));

    GovernanceTracker straight = seededTracker(bodies, DEEP);
    fold(straight, bodies, anchor);
    String at = "after a rollback of exactly " + K + " blocks, to block " + anchor;
    assertEquals(
        Optional.of(drep(anchor)),
        tracker.delegationState().delegationOf(Credential.keyHash(STAKER)),
        "the staker's DRep is the one block " + anchor + " delegated to, " + at);
    assertEquals(
        Optional.of(Credential.keyHash(hot(anchor))),
        hotOf(tracker),
        "the committee hot key is the one block " + anchor + " authorized, " + at);
    assertEquals(
        1 + anchor, tracker.govState().tabledCount(), "the boot proposal and one per block, " + at);
    assertSameState(straight, tracker, at);

    // The new fork's first block is folded onto the state the rollback left.
    LedgerPoint forkPoint = new LedgerPoint(slot(anchor) + 5, filled(32, 0xF0));
    byte[] forkBlock = conwayBlock(forkPoint.slot(), body(900, bodies.get(anchor)));
    tracker.applyBlock(forkPoint, forkBlock);
    straight.applyBlock(forkPoint, forkBlock);
    assertSameState(straight, tracker, "after the first block of the new fork");
  }

  /**
   * (+) The valid neighbour: one block less deep, the target still has its own undo record. Exact
   * before the fix and after it.
   */
  @Test
  void aRollbackOfOneBlockLessLeavesTheStateOfThatBlock() {
    List<byte[]> bodies = bodies(BLOCKS);
    GovernanceTracker tracker = seededTracker(bodies, K);
    fold(tracker, bodies, BLOCKS);
    int target = BLOCKS - K + 1;

    tracker.rollbackTo(point(target));

    GovernanceTracker straight = seededTracker(bodies, DEEP);
    fold(straight, bodies, target);
    assertSameState(straight, tracker, "after a rollback of " + (K - 1) + " blocks");
  }

  /**
   * Unchanged: one block deeper than {@code K} is below everything the undo records reach (the
   * record of the block above the target is gone), so the tracker still restores its boot state.
   * With {@code K} the network's {@code k}, the chain store refuses a rollback that deep ({@code
   * ChainDb.rollbackDepthExceedsK}) unless it is a trusted deep re-anchor.
   */
  @Test
  void aRollbackOfOneBlockMoreStillRestoresTheBootState() {
    List<byte[]> bodies = bodies(BLOCKS);
    GovernanceTracker tracker = seededTracker(bodies, K);
    fold(tracker, bodies, BLOCKS);

    tracker.rollbackTo(point(BLOCKS - K - 1));

    assertSameState(
        seededTracker(bodies, DEEP), tracker, "after a rollback of " + (K + 1) + " blocks");
  }

  // ── the comparison ──────────────────────────────────────────────────────────────────────────

  /** Everything the tracker owns: governance, vote delegation, committee hot keys. */
  private static void assertSameState(
      GovernanceTracker expected, GovernanceTracker actual, String at) {
    GovState gov = expected.govState();
    VoteDelegationState delegation = expected.delegationState();
    assertEquals(
        List.copyOf(gov.tabledProposals().keySet()),
        List.copyOf(actual.govState().tabledProposals().keySet()),
        "tabled proposals, in tabling order, " + at);
    assertEquals(gov.votes(), actual.govState().votes(), "votes " + at);
    assertEquals(
        delegation.delegations(), actual.delegationState().delegations(), "delegations " + at);
    assertEquals(
        delegation.registeredDReps(),
        actual.delegationState().registeredDReps(),
        "registered DReps " + at);
    assertEquals(
        delegation.drepDelegs(), actual.delegationState().drepDelegs(), "DRep member sets " + at);
    assertEquals(
        expected.committeeHotAuthorizations(),
        actual.committeeHotAuthorizations(),
        "committee hot keys " + at);
    // The checkpoint also carries each proposal's content and its proposed-in and expiry epochs.
    assertArrayEquals(checkpoint(expected), checkpoint(actual), "checkpoint bytes " + at);
  }

  private static byte[] checkpoint(GovernanceTracker tracker) {
    return GovStateCheckpointCodec.encode(tracker.govState(), tracker.delegationState());
  }

  private static Optional<Credential> hotOf(GovernanceTracker tracker) {
    return tracker
        .committeeHotAuthorizations()
        .getOrDefault(Credential.keyHash(COLD), Optional.empty());
  }

  // ── the chain ───────────────────────────────────────────────────────────────────────────────

  /**
   * A tracker booted from the state after block 0 (a non-empty seed, as a snapshot boot has): one
   * tabled proposal, the staker delegated to DRep 0, the cold credential authorized to hot key 0.
   */
  private static GovernanceTracker seededTracker(List<byte[]> bodies, int historyDepth) {
    GovernanceTracker boot = metaTracker(GovState.EMPTY, VoteDelegationState.EMPTY, DEEP);
    boot.applyBlock(point(0), conwayBlock(slot(0), bodies.get(0)));
    GovernanceTracker tracker = metaTracker(boot.govState(), boot.delegationState(), historyDepth);
    tracker.seedCommitteeHotAuthorizations(boot.committeeHotAuthorizations());
    return tracker;
  }

  /** With the proposal meta capture on, as the node builds its tracker. */
  private static GovernanceTracker metaTracker(
      GovState gov, VoteDelegationState delegation, int historyDepth) {
    return new GovernanceTracker(gov, delegation, historyDepth, slot -> slot / 50, () -> 6L);
  }

  /** Fold blocks 1 to {@code upTo}. */
  private static void fold(GovernanceTracker tracker, List<byte[]> bodies, int upTo) {
    for (int i = 1; i <= upTo; i++) {
      tracker.applyBlock(point(i), conwayBlock(slot(i), bodies.get(i)));
    }
  }

  /** The transaction body of each block 0 to {@code count}; each votes on the one before it. */
  private static List<byte[]> bodies(int count) {
    List<byte[]> bodies = new ArrayList<>();
    for (int i = 0; i <= count; i++) {
      bodies.add(body(i, i == 0 ? null : bodies.get(i - 1)));
    }
    return bodies;
  }

  private static long slot(int block) {
    return 1000 + 10L * block;
  }

  private static LedgerPoint point(int block) {
    return new LedgerPoint(slot(block), indexed(32, block));
  }

  private static DelegationCerts.DRep drep(int block) {
    return new DelegationCerts.DRep.Credentialed(Credential.keyHash(drepHash(block)));
  }

  private static byte[] drepHash(int block) {
    return indexed(28, 0x0D00_0000 + block);
  }

  private static byte[] hot(int block) {
    return indexed(28, 0x0C00_0000 + block);
  }

  // ── wire fixtures ───────────────────────────────────────────────────────────────────────────

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** An {@code n}-byte array with {@code i} in its leading bytes: distinct per {@code i}. */
  private static byte[] indexed(int n, int i) {
    byte[] a = new byte[n];
    a[0] = (byte) (i >>> 24);
    a[1] = (byte) (i >>> 16);
    a[2] = (byte) (i >>> 8);
    a[3] = (byte) i;
    return a;
  }

  private static CborWriter keyCredential(CborWriter w, byte[] keyHash) {
    return w.writeArrayHeader(2).writeUInt(0).writeBytes(keyHash);
  }

  /**
   * Block {@code i}'s only transaction: it registers DRep {@code i}, moves the staker's vote
   * delegation to it, rebinds the committee cold credential to hot key {@code i}, tables one
   * proposal and (when {@code voteOn} is given) has DRep {@code i} vote on {@code voteOn}'s
   * proposal. So the staker's DRep, the hot key and the proposal set differ at every block.
   *
   * <p>{@code transaction_body { 0: [], 1: [], 2: 0, 4: [reg_drep_cert, vote_deleg_cert,
   * auth_committee_hot_cert] [, 19: voting_procedures], 20: [proposal_procedure] }}.
   */
  private static byte[] body(int i, byte[] voteOn) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(voteOn == null ? 5 : 6)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs
            .writeUInt(1)
            .writeArrayHeader(0) // outputs
            .writeUInt(2)
            .writeUInt(0) // fee
            .writeUInt(4)
            .writeArrayHeader(3);
    // reg_drep_cert = (16, drep_credential, coin, anchor / nil)
    keyCredential(w.writeArrayHeader(4).writeUInt(16), drepHash(i)).writeUInt(1).writeNull();
    // vote_deleg_cert = (9, stake_credential, drep)
    keyCredential(keyCredential(w.writeArrayHeader(3).writeUInt(9), STAKER), drepHash(i));
    // auth_committee_hot_cert = (14, committee_cold_credential, committee_hot_credential)
    keyCredential(keyCredential(w.writeArrayHeader(3).writeUInt(14), COLD), hot(i));
    if (voteOn != null) {
      // voting_procedures = { voter => { gov_action_id => voting_procedure } }
      w.writeUInt(19)
          .writeMapHeader(1)
          .writeArrayHeader(2)
          .writeUInt(2) // voter: DRep key hash
          .writeBytes(drepHash(i))
          .writeMapHeader(1)
          .writeArrayHeader(2)
          .writeBytes(ConwayTx.txId(voteOn))
          .writeUInt(0)
          .writeArrayHeader(2)
          .writeUInt(1) // yes
          .writeNull();
    }
    // proposal_procedure = [deposit, reward_account, gov_action, anchor]
    return w.writeUInt(20)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(1_000_000L + i)
        .writeBytes(filled(29, 0xE0))
        .writeArrayHeader(1)
        .writeUInt(6) // info_action
        .writeArrayHeader(2)
        .writeText("u")
        .writeBytes(filled(32, 2))
        .toByteArray();
  }

  /** A Conway block: [7, [header, bodies, witness sets, auxiliary data, invalid]]. */
  private static byte[] conwayBlock(long slot, byte[] txBody) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(header(slot))
        .writeArrayHeader(1)
        .writeEncoded(txBody)
        .writeArrayHeader(1)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  /** A 10-field Praos header. The tracker reads the block's point from its caller, not from it. */
  private static byte[] header(long slot) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(slot)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeArrayHeader(4)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448])
        .toByteArray();
  }
}
