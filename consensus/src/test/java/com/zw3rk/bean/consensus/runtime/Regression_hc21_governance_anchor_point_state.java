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
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * HC21: the governance at the point a tracker was seeded at (the snapshot or resume point, which is
 * also the ledger journal's anchor and so the oldest point a LocalStateQuery can acquire) reads as
 * the seed state until the history drops a checkpoint and the floor rises above it. Without the
 * anchor the tracker cannot name that point, and an ImmutableTip acquire in the first k blocks
 * after a boot fails closed, where upstream never fails it (V2.hs:613-643).
 */
final class Regression_hc21_governance_anchor_point_state {

  private static final byte[] D = fill(28, 0xD1);
  private static final byte[] E = fill(28, 0xE1);
  private static final byte[] PROPOSALS = infoActionsTx(1, 2);
  private static final GovActionId P = new GovActionId(ConwayTx.txId(PROPOSALS), 0);

  private static String encode(GovernanceTracker.PointState s) {
    return HexFormat.of()
        .formatHex(GovStateCheckpointCodec.encode(s.govState(), s.delegationState()));
  }

  private static String live(GovernanceTracker t) {
    return HexFormat.of()
        .formatHex(GovStateCheckpointCodec.encode(t.govState(), t.delegationState()));
  }

  private static GovernanceTracker seededAt5() {
    GovernanceTracker t =
        new GovernanceTracker(
            com.zw3rk.bean.ledger.conway.GovState.EMPTY,
            com.zw3rk.bean.ledger.conway.VoteDelegationState.EMPTY,
            3);
    t.applyBlock(point(1), conwayBlock(PROPOSALS, registerTx(2, D, E)));
    // A seed that already holds governance: a tracker restored from the state at point 1.
    return new GovernanceTracker(t.govState(), t.delegationState(), 3);
  }

  @Test
  void theSeedPointReadsAsTheSeedUntilTheFloorPassesIt() {
    GovernanceTracker t = seededAt5();
    t.seedPointStateAnchor(point(5));
    String seed = live(t);
    assertEquals(seed, encode(t.pointState(point(5)).orElseThrow()), "before any fold");
    t.applyBlock(point(10), conwayBlock(voteTx(3, 2, D, 1, P)));
    t.applyBlock(point(20), conwayBlock(voteTx(4, 2, E, 0, P)));
    t.applyBlock(point(30), conwayBlock(unregisterTx(5, D)));
    // Three checkpoints (10, 20, 30), none dropped: the anchor is the state below the oldest.
    assertEquals(seed, encode(t.pointState(point(5)).orElseThrow()), "with the history full");
    assertTrue(t.pointState(other(5)).isEmpty(), "another hash at the anchor's slot");
    t.applyBlock(point(40), conwayBlock(voteTx(6, 2, E, 1, P)));
    // 10 dropped: the floor is 10, and the anchor lies below everything the deltas reach.
    assertTrue(t.pointState(point(5)).isEmpty(), "below the floor");
    assertTrue(t.pointState(point(10)).isPresent(), "the floor");
  }

  @Test
  void theAnchorSurvivesARollbackToIt() {
    GovernanceTracker t = seededAt5();
    t.seedPointStateAnchor(point(5));
    String seed = live(t);
    t.applyBlock(point(10), conwayBlock(voteTx(3, 2, D, 1, P)));
    t.applyBlock(point(20), conwayBlock(voteTx(4, 2, E, 0, P)));
    GovernanceTracker.PointState held = t.pointState(point(5)).orElseThrow();
    t.rollbackTo(point(5));
    assertEquals(seed, live(t), "the rollback restores the seed");
    assertEquals(seed, encode(t.pointState(point(5)).orElseThrow()), "after the rollback");
    t.applyBlock(other(10), conwayBlock(voteTx(7, 2, E, 1, P)));
    assertEquals(seed, encode(t.pointState(point(5)).orElseThrow()), "on the new branch");
    assertEquals(seed, encode(held), "a held value does not move");
  }

  @Test
  void anUnanchoredTrackerOrALateAnchorNamesNoSeedPoint() {
    GovernanceTracker t = seededAt5();
    t.applyBlock(point(10), conwayBlock(voteTx(3, 2, D, 1, P)));
    assertTrue(t.pointState(point(5)).isEmpty(), "no anchor seeded");
    t.seedPointStateAnchor(point(5)); // after a fold: ignored, the seed is no longer the live state
    assertTrue(t.pointState(point(5)).isEmpty(), "a late anchor is ignored");
  }

  private static LedgerPoint point(long slot) {
    byte[] hash = new byte[32];
    hash[0] = (byte) slot;
    return new LedgerPoint(slot, hash);
  }

  private static LedgerPoint other(long slot) {
    byte[] hash = new byte[32];
    hash[0] = (byte) slot;
    hash[1] = 1;
    return new LedgerPoint(slot, hash);
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static CborWriter body(long fee, int extraKeys) {
    return new CborWriter()
        .writeMapHeader(3 + extraKeys)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(fee);
  }

  private static CborWriter credential(CborWriter w, byte[] keyHash) {
    return w.writeArrayHeader(2).writeUInt(0).writeBytes(keyHash);
  }

  private static byte[] registerTx(long fee, byte[]... dreps) {
    CborWriter w = body(fee, 1).writeUInt(4).writeArrayHeader(dreps.length);
    for (byte[] drep : dreps) {
      credential(w.writeArrayHeader(4).writeUInt(16), drep).writeUInt(2_000_000L).writeNull();
    }
    return w.toByteArray();
  }

  private static byte[] unregisterTx(long fee, byte[] drep) {
    CborWriter w = body(fee, 1).writeUInt(4).writeArrayHeader(1);
    return credential(w.writeArrayHeader(3).writeUInt(17), drep)
        .writeUInt(2_000_000L)
        .toByteArray();
  }

  private static byte[] voteTx(long fee, int role, byte[] voter, int vote, GovActionId action) {
    CborWriter w = body(fee, 1).writeUInt(19);
    w.writeMapHeader(1).writeArrayHeader(2).writeUInt(role).writeBytes(voter);
    w.writeMapHeader(1);
    w.writeArrayHeader(2).writeBytes(action.txId()).writeUInt(action.index());
    w.writeArrayHeader(2).writeUInt(vote).writeNull();
    return w.toByteArray();
  }

  private static byte[] infoActionsTx(long fee, int n) {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    CborWriter w = body(fee, 1).writeUInt(20).writeArrayHeader(n);
    for (int i = 0; i < n; i++) {
      w.writeArrayHeader(4).writeUInt(100L).writeBytes(rewardAccount);
      w.writeArrayHeader(1).writeUInt(6);
      w.writeArrayHeader(2).writeText("u" + i).writeBytes(fill(32, i + 1));
    }
    return w.toByteArray();
  }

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
}
