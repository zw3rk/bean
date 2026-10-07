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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression (K-GOVGUARD): {@code GovernanceTracker}'s per-point idempotency guard was <b>slot
 * only</b> — {@code point.slot() <= currentPoint.slot() -> return} — so a DIFFERENT block at the
 * CURRENT slot with no intervening {@code rollbackTo} was silently skipped, leaving the served
 * governance view (and every enactment ratified from it) on the losing side of a same-slot fork
 * with nothing alarming.
 *
 * <p>This is the residual named by L-GOV, which is otherwise fixed (7f26c82f2). The two sibling
 * sinks already fail loud on exactly this corner: {@code LedgerStateTracker} (DEF-3 mirror) and
 * {@code SnapshotUtxoLsm.applyDiff} (the original DEF-3). All three sit behind the same {@code
 * CompositeBlockSink} and see the same point stream, so a same-slot fork folded without a switch
 * must alarm in all three or the composite's rollback contract is decided by whichever sink happens
 * to notice.
 *
 * <p><b>Why a slot-only guard is the shape that has already cost this project.</b> G1: the follow
 * loop re-delivers blocks (catch-up→live overlap, batch re-fetch) and the nonce fold double-counted
 * them; three duplicates in one epoch's candidate window made η wrong for the next epoch and the
 * live producer forged nothing. The fix was a per-point guard mirroring {@code
 * LedgerStateTracker}'s. A slot-only test tolerates the re-delivery it must tolerate, but it cannot
 * tell re-delivery from two DISTINCT blocks at one slot — so it also tolerates the one case that is
 * not re-delivery at all.
 *
 * <p><b>Reachability.</b> The legitimate fork switch always calls {@code rollbackTo} first (the
 * reorg coordinator's switchToFork), which moves {@code currentPoint} below the slot before the
 * fork's blocks re-apply. What reaches the guard routinely is same-point re-delivery — that
 * tolerance is load-bearing and must survive untouched.
 */
final class Regression_k_govguard_same_slot_fork_fail_loud {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * transaction_body { 0: inputs, 1: [], 2: 0, 4: certificates [ (9, stake_credential, drep) ] }.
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
        .writeBytes(staker) // stake_credential = [0, key-hash]
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(dRep) // drep = [0, key-hash]
        .toByteArray();
  }

  /** A Dijkstra (arm-8) ranking block wrapping the given tx bodies (cf. the DEF-3 regression). */
  private static byte[] dijkstraBlock(long slot, byte[] issuerVkey, byte[]... txBodies) {
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2) // header = [header_body, body_signature]
            .writeArrayHeader(10) // header_body (10-field Praos layout, shared with Conway)
            .writeUInt(1) // 0 block_number
            .writeUInt(slot) // 1 slot
            .writeNull() // 2 prev_hash
            .writeBytes(issuerVkey) // 3 issuer_vkey
            .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
            .writeArrayHeader(2)
            .writeBytes(filled(64, 0x33)) // 5 vrf_cert = [output, proof]
            .writeBytes(filled(80, 0x44))
            .writeUInt(0) // 6 block_body_size
            .writeBytes(filled(32, 0x00)) // 7 block_body_hash
            .writeArrayHeader(4)
            .writeBytes(filled(32, 0x55))
            .writeUInt(0) // 8 operational_cert = [hot_vkey, counter, kes_period, sigma]
            .writeUInt(0)
            .writeBytes(filled(64, 0x66))
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0) // 9 protocol_version = [major, minor]
            .writeBytes(filled(448, 0x77)) // body_signature (kes_signature)
            .toByteArray();
    CborWriter txSeg = new CborWriter().writeArrayHeader(txBodies.length);
    for (byte[] b : txBodies) {
      txSeg.writeEncoded(b);
    }
    // transaction_witness_sets: one empty witness set per body (b == w, D-BVEC).
    CborWriter witSeg = new CborWriter().writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      witSeg.writeMapHeader(0);
    }
    byte[] emptyArray = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8) // Dijkstra cardanoBlock union arm
        .writeArrayHeader(7) // header + six segregated-witness body segments
        .writeEncoded(header)
        .writeEncoded(txSeg.toByteArray()) // 0 transaction_bodies
        .writeEncoded(witSeg.toByteArray()) // 1 transaction_witness_sets
        .writeEncoded(emptyMap) // 2 auxiliary_data_set
        .writeEncoded(emptyArray) // 3 invalid_transactions
        .writeNull() // 4 leios_cert (StrictMaybe = null)
        .writeNull() // 5 peras_cert (StrictMaybe = null)
        .toByteArray();
  }

  private static final long SLOT = 100L;

  private static Optional<DelegationCerts.DRep> delegatedDRep(GovernanceTracker t, byte[] staker) {
    return t.delegationState().delegationOf(Credential.keyHash(staker));
  }

  /**
   * (−) The defect: a DIFFERENT block at the current slot with no intervening rollbackTo must fail
   * loud, mirroring LedgerStateTracker and SnapshotUtxoLsm, not be silently skipped.
   */
  @Test
  void sameSlotDifferentHashWithNoRollbackFailsLoud() {
    GovernanceTracker t = new GovernanceTracker();
    byte[] stakerA = filled(28, 0xB1);
    byte[] dRepA = filled(28, 0xAA);
    LedgerPoint pointA = new LedgerPoint(SLOT, filled(32, 0xA1));
    t.applyBlock(pointA, dijkstraBlock(SLOT, filled(32, 0xC0), voteDelegationBody(stakerA, dRepA)));

    byte[] stakerB = filled(28, 0xB2);
    byte[] dRepB = filled(28, 0xBB);
    LedgerPoint pointB = new LedgerPoint(SLOT, filled(32, 0xA2)); // same slot, DIFFERENT hash
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () ->
                t.applyBlock(
                    pointB,
                    dijkstraBlock(SLOT, filled(32, 0xC1), voteDelegationBody(stakerB, dRepB))));
    assertTrue(e.getMessage().contains("no intervening rollbackTo"), e.getMessage());

    assertEquals(
        Optional.empty(),
        delegatedDRep(t, stakerB),
        "the refused fork block must not have folded");
    assertTrue(delegatedDRep(t, stakerA).isPresent(), "the first block's fold still stands");
  }

  /**
   * (+) Idempotent re-delivery of the SAME block — the catch-up→live overlap / batch re-fetch path
   * — must stay tolerated (silently skipped). This tolerance is load-bearing (G1).
   */
  @Test
  void idempotentSameBlockRedeliveryStaysTolerated() {
    GovernanceTracker t = new GovernanceTracker();
    byte[] staker = filled(28, 0xB1);
    byte[] dRep = filled(28, 0xAA);
    LedgerPoint point = new LedgerPoint(SLOT, filled(32, 0xA1));
    byte[] block = dijkstraBlock(SLOT, filled(32, 0xC0), voteDelegationBody(staker, dRep));

    t.applyBlock(point, block);
    assertDoesNotThrow(() -> t.applyBlock(point, block), "same point re-delivery is idempotent");

    assertEquals(
        Optional.of(new DelegationCerts.DRep.Credentialed(Credential.keyHash(dRep))),
        delegatedDRep(t, staker),
        "the fold applied exactly once");
  }

  /**
   * (+) A re-delivered EARLIER slot: the whole overlap window re-arrives on reconnect and every
   * block in it must be skipped silently, whatever its hash.
   */
  @Test
  void earlierSlotRedeliveryStaysToleratedRegardlessOfHash() {
    GovernanceTracker t = new GovernanceTracker();
    byte[] staker = filled(28, 0xB1);
    byte[] dRep = filled(28, 0xAA);
    t.applyBlock(
        new LedgerPoint(SLOT, filled(32, 0xA1)),
        dijkstraBlock(SLOT, filled(32, 0xC0), voteDelegationBody(staker, dRep)));

    byte[] earlierStaker = filled(28, 0xB9);
    assertDoesNotThrow(
        () ->
            t.applyBlock(
                new LedgerPoint(SLOT - 50, filled(32, 0x0E)),
                dijkstraBlock(
                    SLOT - 50, filled(32, 0xC2), voteDelegationBody(earlierStaker, dRep))),
        "an earlier slot is legitimate re-delivery, whatever its hash");
    assertEquals(
        Optional.empty(), delegatedDRep(t, earlierStaker), "a skipped earlier block folds nothing");
  }

  /**
   * (+) The legitimate fork-switch path: rollbackTo(ancestor) FIRST, then the fork's same-slot
   * block folds normally — the guard must only bite when the switch is missing.
   */
  @Test
  void rollbackThenSameSlotDifferentHashFoldsNormally() {
    GovernanceTracker t = new GovernanceTracker();
    byte[] stakerA = filled(28, 0xB1);
    byte[] dRepA = filled(28, 0xAA);
    t.applyBlock(
        new LedgerPoint(SLOT, filled(32, 0xA1)),
        dijkstraBlock(SLOT, filled(32, 0xC0), voteDelegationBody(stakerA, dRepA)));

    t.rollbackTo(new LedgerPoint(SLOT - 50, filled(32, 0x05))); // the fork's common ancestor

    byte[] stakerB = filled(28, 0xB2);
    byte[] dRepB = filled(28, 0xBB);
    LedgerPoint pointB = new LedgerPoint(SLOT, filled(32, 0xA2));
    assertDoesNotThrow(
        () ->
            t.applyBlock(
                pointB, dijkstraBlock(SLOT, filled(32, 0xC1), voteDelegationBody(stakerB, dRepB))),
        "after a rollback the same-slot fork block is a normal forward fold");

    assertEquals(
        Optional.of(new DelegationCerts.DRep.Credentialed(Credential.keyHash(dRepB))),
        delegatedDRep(t, stakerB),
        "the fork block's vote delegation folded");
    assertEquals(
        Optional.empty(),
        delegatedDRep(t, stakerA),
        "the rolled-back block's vote delegation was reversed");
  }
}
