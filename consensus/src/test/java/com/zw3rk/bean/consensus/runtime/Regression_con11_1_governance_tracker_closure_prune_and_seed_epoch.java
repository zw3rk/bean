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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Regression for CON11-1, in two halves.
 *
 * <p>(a) The epoch-boundary committee prune exempted every credential the crossing block touched —
 * including pre-tick Endorser-Block-closure authorizations — while upstream prunes every non-member
 * key ({@code Conway/Rules/Epoch.hs:423-427}). (-) a pre-tick closure authorization for a
 * non-member is now pruned; (+) a post-tick ranking-block authorization and member keys are
 * preserved, and a rollback below the block restores the pre-block authorizations.
 *
 * <p>(b) Right after seeding, the first fold attributed the pre-tick closure to the incoming child
 * block's epoch instead of the seeded parent epoch. (+) a tracker seeded with {@code seedPoint} (or
 * carrying a snapshot pulser) folds its first boundary-crossing closure in the seeded parent epoch;
 * without a seed the block's own epoch still applies.
 */
final class Regression_con11_1_governance_tracker_closure_prune_and_seed_epoch {

  private static final byte[] MEMBER = filled(28, 0xA0);
  private static final byte[] MEMBER_HOT = filled(28, 0xA1);
  private static final byte[] PRE_COLD = filled(28, 0xB0);
  private static final byte[] PRE_HOT = filled(28, 0xB1);
  private static final byte[] POST_COLD = filled(28, 0xC0);
  private static final byte[] POST_HOT = filled(28, 0xC1);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, filled(32, (int) slot));
  }

  private static CborWriter credential(CborWriter w, byte[] keyHash) {
    return w.writeArrayHeader(2).writeUInt(0).writeBytes(keyHash);
  }

  /** {@code transaction_body { 0: inputs, 1: outputs, 2: fee, 4: [ (14, cold, hot) ] }}. */
  private static byte[] authorize(byte[] cold, byte[] hot) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(0);
    w.writeUInt(4).writeArrayHeader(1).writeArrayHeader(3).writeUInt(14);
    credential(w, cold);
    credential(w, hot);
    return w.toByteArray();
  }

  /** A Conway block carrying the given ranking-block bodies: {@code [7, [header, ...]]}. */
  private static byte[] conwayBlock(byte[]... txBodies) {
    CborWriter b =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header())
            .writeArrayHeader(txBodies.length);
    for (byte[] body : txBodies) {
      b.writeEncoded(body);
    }
    b.writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      b.writeMapHeader(0);
    }
    return b.writeMapHeader(0).writeArrayHeader(0).toByteArray();
  }

  private static byte[] header() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(1)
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

  /** {@code transaction_body { 0: [], 1: [], 2: 0, 20: [info_action proposal] }}. */
  private static byte[] infoProposalBody() {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(20)
            .writeArrayHeader(1);
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    w.writeArrayHeader(4).writeUInt(100L).writeBytes(rewardAccount);
    w.writeArrayHeader(1).writeUInt(6);
    w.writeArrayHeader(2).writeText("u").writeBytes(filled(32, 2));
    return w.toByteArray();
  }

  private static GovernanceTracker tracker() {
    return new GovernanceTracker(
        GovState.EMPTY, VoteDelegationState.EMPTY, 100, slot -> slot / 50, () -> 6L);
  }

  private static Optional<Credential> hotOf(GovernanceTracker t, byte[] cold) {
    return t.committeeHotAuthorizations().getOrDefault(Credential.keyHash(cold), Optional.empty());
  }

  @Test
  void preTickClosureAuthorizationIsPrunedWhilePostTickIsPreserved() {
    GovernanceTracker t = tracker();
    t.seedCommitteeHotAuthorizations(
        Map.of(Credential.keyHash(MEMBER), Optional.of(Credential.keyHash(MEMBER_HOT))));
    LedgerPoint p1 = point(100);
    t.applyBlock(
        p1, conwayBlock(authorize(POST_COLD, POST_HOT)), List.of(authorize(PRE_COLD, PRE_HOT)));

    assertEquals(Optional.of(Credential.keyHash(PRE_HOT)), hotOf(t, PRE_COLD));
    assertEquals(Optional.of(Credential.keyHash(POST_HOT)), hotOf(t, POST_COLD));

    Set<Credential> removed = t.pruneCommitteeHotKeys(p1, Set.of(Credential.keyHash(MEMBER)));
    assertTrue(
        removed.contains(Credential.keyHash(PRE_COLD)),
        "a pre-tick closure authorization for a non-member must not survive the boundary prune");
    assertEquals(
        Optional.of(Credential.keyHash(POST_HOT)),
        hotOf(t, POST_COLD),
        "a post-tick ranking-block authorization is exempt from the prune");
    assertEquals(
        Optional.of(Credential.keyHash(MEMBER_HOT)),
        hotOf(t, MEMBER),
        "a member key is exempt from the prune");
  }

  @Test
  void rollbackBelowABoundaryPruneRestoresThePreBlockAuthorizations() {
    GovernanceTracker t = tracker();
    t.seedCommitteeHotAuthorizations(
        Map.of(Credential.keyHash(MEMBER), Optional.of(Credential.keyHash(MEMBER_HOT))));
    LedgerPoint p1 = point(100);
    t.applyBlock(
        p1, conwayBlock(authorize(POST_COLD, POST_HOT)), List.of(authorize(PRE_COLD, PRE_HOT)));
    t.pruneCommitteeHotKeys(p1, Set.of(Credential.keyHash(MEMBER)));

    t.rollbackTo(point(0));
    assertEquals(
        Map.of(Credential.keyHash(MEMBER), Optional.of(Credential.keyHash(MEMBER_HOT))),
        t.committeeHotAuthorizations(),
        "rolling back below the block restores the seeded member key and drops both folds");
  }

  @Test
  void seededTrackerFoldsItsFirstClosureInTheSeededParentEpoch() {
    GovernanceTracker t = tracker();
    // Seed slot 49 (epoch 0); the child block sits at slot 150 (epoch 3).
    t.seedPoint(new LedgerPoint(49, new byte[32]));
    byte[] closure = infoProposalBody();
    t.applyBlock(point(150), conwayBlock(), List.of(closure));
    GovActionId id = new GovActionId(ConwayTx.txId(closure), 0);
    assertEquals(
        0L,
        t.govState().proposalMeta(id).orElseThrow().proposedIn(),
        "the first closure after a seed is attributed to the seeded parent epoch");
  }

  @Test
  void snapshotPulserSeedAttributesTheFirstClosureToThePulserEpoch() {
    GovernanceTracker t = tracker();
    byte[] closure = infoProposalBody();
    GovActionId id = new GovActionId(ConwayTx.txId(closure), 0);
    t.seedSnapshotPulser(0L, Map.of(id, new byte[] {0x01}));
    t.applyBlock(point(150), conwayBlock(), List.of(closure));
    assertEquals(
        0L,
        t.govState().proposalMeta(id).orElseThrow().proposedIn(),
        "a carried pulser epoch stands in for the seeded parent epoch");
  }

  @Test
  void unseededTrackerFoldsItsFirstClosureInTheBlockEpoch() {
    GovernanceTracker t = tracker();
    byte[] closure = infoProposalBody();
    t.applyBlock(point(150), conwayBlock(), List.of(closure));
    GovActionId id = new GovActionId(ConwayTx.txId(closure), 0);
    assertEquals(
        3L,
        t.govState().proposalMeta(id).orElseThrow().proposedIn(),
        "with no seed the block's own epoch still applies");
  }
}
