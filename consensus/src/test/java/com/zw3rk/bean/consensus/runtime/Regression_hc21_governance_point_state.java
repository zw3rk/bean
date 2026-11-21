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
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * HC21: {@link GovernanceTracker#pointState} gives the governance at a past point (proposals,
 * votes, DRep activity and vote delegations) exactly as {@code govState()}/{@code
 * delegationState()} gave it when the tracker was there, at every retained point and at the
 * history floor, and the values it hands out stay exact after the tracker rolls back past them.
 */
final class Regression_hc21_governance_point_state {

  private static final byte[] D = fill(28, 0xD1);
  private static final byte[] E = fill(28, 0xE1);
  private static final byte[] PROPOSALS = infoActionsTx(1, 2);
  private static final GovActionId P = new GovActionId(ConwayTx.txId(PROPOSALS), 0);

  private static String encode(GovernanceTracker.PointState s) {
    return HexFormat.of().formatHex(GovStateCheckpointCodec.encode(s.govState(), s.delegationState()));
  }

  private static String live(GovernanceTracker t) {
    return HexFormat.of().formatHex(GovStateCheckpointCodec.encode(t.govState(), t.delegationState()));
  }

  @Test
  void everyRetainedPointAndTheFloorReadAsTheyWereAndSurviveARollback() {
    GovernanceTracker t =
        new GovernanceTracker(
            com.zw3rk.bean.ledger.conway.GovState.EMPTY,
            com.zw3rk.bean.ledger.conway.VoteDelegationState.EMPTY,
            3);
    Map<LedgerPoint, String> recorded = new LinkedHashMap<>();
    t.applyBlock(point(10), conwayBlock(PROPOSALS, registerTx(2, D, E)));
    recorded.put(point(10), live(t));
    t.applyBlock(point(20), conwayBlock(voteTx(3, 2, D, 1, P)));
    recorded.put(point(20), live(t));
    t.applyBlock(point(30), conwayBlock(voteTx(4, 2, E, 0, P)));
    recorded.put(point(30), live(t));
    t.applyBlock(point(40), conwayBlock(unregisterTx(5, D)));
    recorded.put(point(40), live(t));
    // The history keeps 3 checkpoints (20, 30, 40); 10 is the floor.
    for (Map.Entry<LedgerPoint, String> e : recorded.entrySet()) {
      assertEquals(e.getValue(), encode(t.pointState(e.getKey()).orElseThrow()), "at " + e.getKey());
    }
    assertTrue(t.pointState(point(5)).isEmpty(), "below the floor");
    assertTrue(t.pointState(point(25)).isEmpty(), "not a folded point");
    GovernanceTracker.PointState at30 = t.pointState(point(30)).orElseThrow();
    t.rollbackTo(point(20));
    t.applyBlock(other(30), conwayBlock(voteTx(6, 2, E, 1, P)));
    assertEquals(recorded.get(point(30)), encode(at30), "a held value does not move");
    assertEquals(recorded.get(point(20)), encode(t.pointState(point(20)).orElseThrow()));
    assertTrue(t.pointState(point(30)).isEmpty(), "the orphaned point is not on the chain");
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
    return credential(w.writeArrayHeader(3).writeUInt(17), drep).writeUInt(2_000_000L).toByteArray();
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
