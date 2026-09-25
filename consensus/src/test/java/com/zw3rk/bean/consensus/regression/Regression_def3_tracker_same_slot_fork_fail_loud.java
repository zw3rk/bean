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
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression (DEF-3 defensive mirror): {@code LedgerStateTracker}'s per-point idempotency guard is
 * <b>hash-blind</b> — {@code point.slot() <= currentPoint.slot()} — so a DIFFERENT block at the
 * CURRENT slot with no intervening {@code rollbackTo} was <b>silently skipped</b>, exactly the
 * anomaly {@code SnapshotUtxoLsm.applyDiff}'s DEF-3 guard fails loud on. The two sinks sit behind
 * the same composite and see the same point stream; a same-slot fork folded without a switch must
 * alarm in both, not leave σ/CertState silently on the losing block while the UTxO sink throws.
 *
 * <p><b>Reachability.</b> The legitimate path never gets here: a fork switch always calls {@code
 * rollbackTo} first (the reorg coordinator's switchToFork), which moves {@code currentPoint} below
 * the slot before the fork's blocks re-apply. What DOES reach the guard routinely is the
 * catch-up→live overlap / batch re-fetch re-delivering blocks already folded — the SAME points.
 * That tolerance is load-bearing and must survive: only the {@code slot == current && !equals}
 * corner is anomalous.
 */
final class Regression_def3_tracker_same_slot_fork_fail_loud {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** transaction_body { 0: inputs, 1: [], 2: 0, 4: certificates [ (2, [0, staker], poolId) ] }. */
  private static byte[] delegationBody(byte[] staker, byte[] poolId) {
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
        .writeUInt(2) // stake_delegation
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(staker)
        .writeBytes(poolId)
        .toByteArray();
  }

  /**
   * A Dijkstra (arm-8) ranking block wrapping the given tx bodies — the same minimal applyable
   * fixture the other tracker regressions build.
   */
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
            .writeBytes(filled(32, 0x33)) // 5 vrf_cert = [output, proof]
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

  /**
   * (−) The defect: a DIFFERENT block at the current slot with no intervening rollbackTo must fail
   * loud (mirroring SnapshotUtxoLsm's DEF-3), not be silently skipped — a silent skip leaves
   * σ/CertState on the losing side of a same-slot fork with nothing alarming.
   */
  @Test
  void sameSlotDifferentHashWithNoRollbackFailsLoud() {
    LedgerStateTracker t = new LedgerStateTracker();
    byte[] stakerA = filled(28, 0xB1);
    byte[] poolA = filled(28, 0xAA);
    LedgerPoint pointA = new LedgerPoint(SLOT, filled(32, 0xA1));
    t.applyBlock(pointA, dijkstraBlock(SLOT, filled(32, 0xC0), delegationBody(stakerA, poolA)));

    byte[] stakerB = filled(28, 0xB2);
    byte[] poolB = filled(28, 0xBB);
    LedgerPoint pointB = new LedgerPoint(SLOT, filled(32, 0xA2)); // same slot, DIFFERENT hash
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () ->
                t.applyBlock(
                    pointB, dijkstraBlock(SLOT, filled(32, 0xC1), delegationBody(stakerB, poolB))));
    assertTrue(e.getMessage().contains("no intervening rollbackTo"), e.getMessage());

    // The anomalous block folded nothing and the tracker still stands at the first block.
    assertEquals(
        Optional.empty(),
        t.ledgerState().delegatedPool(Credential.keyHash(stakerB)),
        "the refused fork block must not have folded");
    assertEquals(Optional.of(pointA), t.trackerPoint(), "the applied point must be unchanged");
  }

  /**
   * (+) Idempotent re-delivery of the SAME block — the catch-up→live overlap / batch re-fetch path
   * — must stay tolerated (silently skipped). This tolerance is load-bearing: catch-up re-delivers
   * blocks routinely (#G1).
   */
  @Test
  void idempotentSameBlockRedeliveryStaysTolerated() {
    LedgerStateTracker t = new LedgerStateTracker();
    byte[] staker = filled(28, 0xB1);
    byte[] pool = filled(28, 0xAA);
    LedgerPoint point = new LedgerPoint(SLOT, filled(32, 0xA1));
    byte[] block = dijkstraBlock(SLOT, filled(32, 0xC0), delegationBody(staker, pool));

    t.applyBlock(point, block);
    assertDoesNotThrow(() -> t.applyBlock(point, block), "same point re-delivery is idempotent");

    assertEquals(
        Optional.of(HexFormat.of().formatHex(pool)),
        t.ledgerState().delegatedPool(Credential.keyHash(staker)),
        "the fold applied exactly once");
    assertEquals(Optional.of(point), t.trackerPoint());
  }

  /**
   * (+) A re-delivered EARLIER slot — a different hash is irrelevant below the current slot; the
   * whole overlap window re-arrives on reconnect and every block in it must be skipped silently.
   */
  @Test
  void earlierSlotRedeliveryStaysToleratedRegardlessOfHash() {
    LedgerStateTracker t = new LedgerStateTracker();
    LedgerPoint tip = new LedgerPoint(SLOT, filled(32, 0xA1));
    t.applyBlock(tip, dijkstraBlock(SLOT, filled(32, 0xC0)));

    assertDoesNotThrow(
        () ->
            t.applyBlock(
                new LedgerPoint(SLOT - 50, filled(32, 0x0E)),
                dijkstraBlock(SLOT - 50, filled(32, 0xC2))),
        "an earlier slot is legitimate re-delivery, whatever its hash");
    assertEquals(Optional.of(tip), t.trackerPoint(), "a skipped earlier block moves nothing");
  }

  /**
   * (+) The legitimate fork-switch path: rollbackTo(ancestor) FIRST, then the fork's same-slot
   * block folds normally — the guard must only bite when the switch is missing.
   */
  @Test
  void rollbackThenSameSlotDifferentHashFoldsNormally() {
    // A schedule-bearing constructor enables the undo journal, so the rollback genuinely reverses
    // block A's fold before block B re-applies (the reorg coordinator's switchToFork sequence).
    LedgerStateTracker t =
        new LedgerStateTracker(new LedgerState(), EpochSchedule.forNetwork("preview"));
    byte[] stakerA = filled(28, 0xB1);
    byte[] poolA = filled(28, 0xAA);
    t.applyBlock(
        new LedgerPoint(SLOT, filled(32, 0xA1)),
        dijkstraBlock(SLOT, filled(32, 0xC0), delegationBody(stakerA, poolA)));

    t.rollbackTo(new LedgerPoint(SLOT - 50, filled(32, 0x05))); // the fork's common ancestor

    byte[] stakerB = filled(28, 0xB2);
    byte[] poolB = filled(28, 0xBB);
    LedgerPoint pointB = new LedgerPoint(SLOT, filled(32, 0xA2));
    assertDoesNotThrow(
        () ->
            t.applyBlock(
                pointB, dijkstraBlock(SLOT, filled(32, 0xC1), delegationBody(stakerB, poolB))),
        "after a rollback the same-slot fork block is a normal forward fold");

    assertEquals(
        Optional.of(HexFormat.of().formatHex(poolB)),
        t.ledgerState().delegatedPool(Credential.keyHash(stakerB)),
        "the fork block's delegation folded");
    assertEquals(
        Optional.empty(),
        t.ledgerState().delegatedPool(Credential.keyHash(stakerA)),
        "the rolled-back block's delegation was reversed");
    assertEquals(Optional.of(pointB), t.trackerPoint());
  }
}
