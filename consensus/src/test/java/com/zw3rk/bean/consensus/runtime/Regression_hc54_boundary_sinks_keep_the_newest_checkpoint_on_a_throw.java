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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.lang.reflect.Field;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * HC54 — {@code pruneRatified} and {@code setProtocolMajor} unlinked the newest checkpoint ({@code
 * history.removeLast()}) before work that can throw and re-added it only after. A throw in that
 * window dropped the boundary block's whole undo delta, so a later {@code rollbackTo} below the
 * block could no longer undo it. They now stage against the checkpoint in place and swap it only on
 * success, like {@code unwindPendingChanges}.
 *
 * <p>The throw is injected by sealing one undo map of the newest checkpoint (reflection; the
 * production failure would be any runtime fault inside the window).
 */
final class Regression_hc54_boundary_sinks_keep_the_newest_checkpoint_on_a_throw {

  private static LedgerPoint point(long slot) {
    byte[] hash = new byte[32];
    hash[0] = (byte) slot;
    return new LedgerPoint(slot, hash);
  }

  @SuppressWarnings("unchecked")
  private static Deque<Object> history(GovernanceTracker t) throws ReflectiveOperationException {
    Field f = GovernanceTracker.class.getDeclaredField("history");
    f.setAccessible(true);
    return (Deque<Object>) f.get(t);
  }

  /** Replace the newest checkpoint with a copy whose {@code component} map is unmodifiable. */
  private static void sealNewest(GovernanceTracker t, String component)
      throws ReflectiveOperationException {
    Deque<Object> history = history(t);
    Object newest = history.peekLast();
    Class<?> type = newest.getClass();
    RecordComponent[] components = type.getRecordComponents();
    List<Object> values = new ArrayList<>();
    Class<?>[] types = new Class<?>[components.length];
    for (int i = 0; i < components.length; i++) {
      components[i].getAccessor().setAccessible(true);
      Object v = components[i].getAccessor().invoke(newest);
      if (components[i].getName().equals(component)) {
        v = Collections.unmodifiableMap((Map<?, ?>) v);
      }
      values.add(v);
      types[i] = components[i].getType();
    }
    var ctor = type.getDeclaredConstructor(types);
    ctor.setAccessible(true);
    history.removeLast();
    history.addLast(ctor.newInstance(values.toArray()));
  }

  @Test
  void aThrowInsidePruneRatifiedKeepsTheBlocksUndo() throws Exception {
    // (−) before: the checkpoint at 20 was gone, so rolling back to 10 left the proposal tabled.
    byte[] tx = parameterChangeBody(146);
    GovActionId id = new GovActionId(ConwayTx.txId(tx), 0);
    GovernanceTracker t = new GovernanceTracker();
    t.applyBlock(point(10), conwayBlock());
    t.applyBlock(point(20), conwayBlock(tx));
    assertTrue(t.govState().tabledProposals().containsKey(id));
    int depth = history(t).size();

    sealNewest(t, "priorTabled");
    assertThrows(
        UnsupportedOperationException.class,
        () -> t.pruneRatified(point(20), List.of(id), List.of()));
    assertEquals(depth, history(t).size(), "the newest checkpoint survives the throw");

    t.rollbackTo(point(10));
    assertTrue(t.govState().tabledProposals().isEmpty(), "the block's tabling is still undone");
  }

  @Test
  void aThrowInsideTheMajor10MigrationKeepsTheBlocksUndo() throws Exception {
    // (−) before: the same loss through setProtocolMajor's window.
    byte[] tx = parameterChangeBody(146);
    GovActionId id = new GovActionId(ConwayTx.txId(tx), 0);
    byte[] staker = fill(28, 0x71);
    GovernanceTracker t =
        new GovernanceTracker(
            GovState.EMPTY,
            VoteDelegationState.ofDelegations(
                Map.of(Credential.keyHash(staker), new DelegationCerts.DRep.Abstain())),
            16);
    t.applyBlock(point(10), conwayBlock());
    t.applyBlock(point(20), conwayBlock(tx));
    int depth = history(t).size();

    sealNewest(t, "priorDelegations");
    assertThrows(UnsupportedOperationException.class, () -> t.setProtocolMajor(10));
    assertEquals(depth, history(t).size(), "the newest checkpoint survives the throw");

    t.rollbackTo(point(10));
    assertTrue(t.govState().tabledProposals().isEmpty(), "the block's tabling is still undone");
  }

  @Test
  void theSinksStillFoldIntoTheNewestCheckpointOnSuccess() {
    // (+) control: a successful prune joins the boundary block's checkpoint, so a rollback to the
    // block before it brings the pruned proposal back.
    byte[] tx = parameterChangeBody(146);
    GovActionId id = new GovActionId(ConwayTx.txId(tx), 0);
    GovernanceTracker t = new GovernanceTracker();
    t.applyBlock(point(10), conwayBlock(tx));
    t.applyBlock(point(20), conwayBlock());
    assertEquals(java.util.Set.of(id), t.pruneRatified(point(20), List.of(id), List.of()));
    t.setProtocolMajor(10);
    assertTrue(t.govState().tabledProposals().isEmpty(), "pruned at the boundary block");
    t.rollbackTo(point(10));
    assertTrue(
        t.govState().tabledProposals().containsKey(id), "a rollback below the prune restores it");
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** {@code protocol_param_update = { 28: committeeMaxTermLength }}. */
  private static byte[] update(long maxTerm) {
    return new CborWriter().writeMapHeader(1).writeUInt(28).writeUInt(maxTerm).toByteArray();
  }

  /**
   * {@code transaction_body { 0: [], 1: [], 2: 0, 20: [proposal_procedure] }} with one {@code
   * parameter_change_action = [0, gov_action_id / nil, protocol_param_update, policy_hash / nil]}.
   */
  private static byte[] parameterChangeBody(long maxTerm) {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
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
    w.writeArrayHeader(4).writeUInt(100L).writeBytes(rewardAccount);
    w.writeArrayHeader(4).writeUInt(0).writeNull().writeEncoded(update(maxTerm)).writeNull();
    w.writeArrayHeader(2).writeText("u").writeBytes(fill(32, 1));
    return w.toByteArray();
  }

  /** A Conway block: {@code [7, [header, bodies, witness sets, auxiliary data, invalid]]}. */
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
