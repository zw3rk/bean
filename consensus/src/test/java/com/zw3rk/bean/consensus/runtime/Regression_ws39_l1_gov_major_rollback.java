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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * WS37 L1, governance half. The major-10 crossing arrives from the RATIFY sink after the crossing
 * block N is committed. Upstream runs HARDFORK inside that boundary's EPOCH transition
 * (cardano-ledger {@code a8202cd7f3} {@code Conway/Rules/Epoch.hs:371-375}, {@code
 * Conway/Rules/HardFork.hs:74-76}), so the migration and the major belong to block N:
 *
 * <ul>
 *   <li>a rollback TO N keeps them;
 *   <li>a rollback BELOW N restores the bootstrap-phase sets and major 9, so the re-folded chain
 *       uses the PV9 rule again ({@code Conway/Rules/Deleg.hs:291,366-368}) and migrates again when
 *       it re-crosses.
 * </ul>
 */
final class Regression_ws39_l1_gov_major_rollback {

  private static final byte[] STAKER = filled(28, 0x11);
  private static final byte[] D1 = filled(28, 0x21);
  private static final byte[] D2 = filled(28, 0x22);
  private static final LedgerPoint P10 = new LedgerPoint(10, filled(32, 0x01));
  private static final LedgerPoint P20 = new LedgerPoint(20, filled(32, 0x02));
  private static final LedgerPoint P30 = new LedgerPoint(30, filled(32, 0x03));

  /** S → D1 at block 10, S → D2 at block 20 (PV9 keeps S in D1), the crossing after block 20. */
  private static GovernanceTracker crossedAfterBlock20() {
    GovernanceTracker tracker = new GovernanceTracker();
    tracker.applyTxBody(certs(regDRep(D1), regDRep(D2), voteDeleg(STAKER, D1)));
    tracker.commitCheckpoint(P10);
    tracker.applyTxBody(certs(voteDeleg(STAKER, D2)));
    tracker.commitCheckpoint(P20);
    assertTrue(
        tracker.delegationState().delegatorsOf(key(D1)).contains(key(STAKER)),
        "fixture: the PV9 re-delegation leaves S in D1's set");
    // The monitor's sink, after the boundary block 20 is committed.
    tracker.setProtocolMajor(VoteDelegationState.POST_BOOTSTRAP_MAJOR);
    assertFalse(
        tracker.delegationState().delegatorsOf(key(D1)).contains(key(STAKER)),
        "fixture: the crossing rebuilds the sets from the account map");
    tracker.commitCheckpoint(P30); // the next block, with no delegation of its own
    return tracker;
  }

  @Test
  void aRollbackToTheCrossingBlockKeepsTheMigration() {
    GovernanceTracker tracker = crossedAfterBlock20();

    tracker.rollbackTo(P20);

    assertFalse(
        tracker.delegationState().delegatorsOf(key(D1)).contains(key(STAKER)),
        "block 20 carried the crossing, so a rollback to 20 keeps the migrated sets");
    assertEquals(
        VoteDelegationState.POST_BOOTSTRAP_MAJOR, tracker.delegationState().enactedMajor());
  }

  @Test
  void aRollbackBelowTheCrossingBlockRestoresTheBootstrapSetsAndMajor() {
    GovernanceTracker tracker = crossedAfterBlock20();

    tracker.rollbackTo(P10);

    assertEquals(
        VoteDelegationState.CONWAY_GENESIS_MAJOR,
        tracker.delegationState().enactedMajor(),
        "the major the crossing replaced comes back with the block that carried it");
    assertEquals(
        new DRep.Credentialed(key(D1)),
        tracker.delegationState().delegationOf(key(STAKER)).orElseThrow());
    // The re-folded block 20 must use the PV9 rule again: S stays in D1's set.
    tracker.applyTxBody(certs(voteDeleg(STAKER, D2)));
    tracker.commitCheckpoint(new LedgerPoint(20, filled(32, 0x04)));
    assertTrue(
        tracker.delegationState().delegatorsOf(key(D1)).contains(key(STAKER)),
        "below the crossing the tracker folds with the bootstrap rule (Deleg.hs:366-368)");
  }

  private static byte[] certs(CborWriter... certs) {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(0);
    w.writeUInt(4).writeArrayHeader(certs.length);
    for (CborWriter c : certs) {
      w.writeEncoded(c.toByteArray());
    }
    return w.toByteArray();
  }

  /** {@code reg_drep_cert = (16, drep_credential, coin, anchor / nil)}. */
  private static CborWriter regDRep(byte[] drep) {
    CborWriter w = new CborWriter().writeArrayHeader(4).writeUInt(16);
    credential(w, drep);
    return w.writeUInt(2_000_000L).writeNull();
  }

  /** {@code vote_deleg_cert = (9, stake_credential, drep)}. */
  private static CborWriter voteDeleg(byte[] staker, byte[] drep) {
    CborWriter w = new CborWriter().writeArrayHeader(3).writeUInt(9);
    credential(w, staker);
    return credential(w, drep);
  }

  private static CborWriter credential(CborWriter w, byte[] keyHash) {
    return w.writeArrayHeader(2).writeUInt(0).writeBytes(keyHash);
  }

  private static Credential key(byte[] hash) {
    return Credential.keyHash(hash);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
