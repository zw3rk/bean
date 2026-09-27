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
 * Regression (L-TRACK, 09-18 register): {@code LedgerStateTracker}'s idempotency guard mirrored
 * only the same-slot half of {@code SnapshotUtxoLsm.applyDiff}'s DEF-3 check. A block at an
 * <em>earlier</em> slot was skipped whatever its hash, so a block the tracker never folded (a
 * fork's block arriving without the {@code rollbackTo} that must precede it) was dropped silently.
 * Its certificates, withdrawals and stake flow were then lost from σ for good while the chain moved
 * on. The UTxO LSM fails loud on exactly this ({@code
 * Regression_novel_earlier_slot_block_is_not_silently_dropped}).
 *
 * <p>The tracker already keeps the evidence: the per-block undo journal holds a frame for every
 * block folded in the last {@code k}. Strictly above the oldest frame, absence from the journal
 * proves novelty. At or below it, re-delivery and novelty look the same, so those stay skipped.
 */
final class Regression_l_track_novel_earlier_slot_fail_loud {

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

  private static final LedgerPoint P100 = new LedgerPoint(100, filled(32, 0xA1));
  private static final LedgerPoint P200 = new LedgerPoint(200, filled(32, 0xA2));
  private static final LedgerPoint P300 = new LedgerPoint(300, filled(32, 0xA3));

  private static byte[][] canonicalBlocks() {
    return new byte[][] {
      dijkstraBlock(100, filled(32, 0xC0)),
      dijkstraBlock(200, filled(32, 0xC1)),
      dijkstraBlock(300, filled(32, 0xC2))
    };
  }

  /** A journaling tracker (a schedule enables the undo log) that has folded 100, 200 and 300. */
  private static LedgerStateTracker trackerAt300(byte[][] blocks) {
    LedgerStateTracker t =
        new LedgerStateTracker(new LedgerState(), EpochSchedule.forNetwork("preview"));
    t.applyBlock(P100, blocks[0]);
    t.applyBlock(P200, blocks[1]);
    t.applyBlock(P300, blocks[2]);
    return t;
  }

  /**
   * (−) A block at an earlier slot, inside the journal window, that the tracker never folded must
   * fail loud, not be skipped with its delegation lost.
   */
  @Test
  void novelEarlierSlotInsideJournalWindowFailsLoud() {
    LedgerStateTracker t = trackerAt300(canonicalBlocks());
    byte[] staker = filled(28, 0xB1);
    byte[] pool = filled(28, 0xAA);
    LedgerPoint novel = new LedgerPoint(250, filled(32, 0x0E)); // never applied, inside window

    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () ->
                t.applyBlock(
                    novel, dijkstraBlock(250, filled(32, 0xC3), delegationBody(staker, pool))));
    assertTrue(e.getMessage().contains("never applied"), e.getMessage());
    assertEquals(
        Optional.empty(),
        t.ledgerState().delegatedPool(Credential.keyHash(staker)),
        "the refused block folded nothing");
    assertEquals(Optional.of(P300), t.trackerPoint(), "the applied point is unchanged");
  }

  /** (−) The same for a novel block at the slot of a folded block but with another hash. */
  @Test
  void novelBlockAtAFoldedSlotWithAnotherHashFailsLoud() {
    LedgerStateTracker t = trackerAt300(canonicalBlocks());
    assertThrows(
        IllegalStateException.class,
        () ->
            t.applyBlock(
                new LedgerPoint(200, filled(32, 0x0F)), dijkstraBlock(200, filled(32, 0xC4))));
    assertEquals(Optional.of(P300), t.trackerPoint());
  }

  /** (+) Re-delivery of blocks the tracker DID fold stays silently tolerated (the G1 overlap). */
  @Test
  void redeliveryOfFoldedBlocksStaysTolerated() {
    byte[][] blocks = canonicalBlocks();
    LedgerStateTracker t = trackerAt300(blocks);
    assertDoesNotThrow(() -> t.applyBlock(P200, blocks[1]));
    assertDoesNotThrow(() -> t.applyBlock(P100, blocks[0]));
    assertDoesNotThrow(() -> t.applyBlock(P300, blocks[2]));
    assertEquals(Optional.of(P300), t.trackerPoint());
  }

  /**
   * (+) At or below the oldest journal frame the evidence is gone: another block there stays
   * skipped, so deep catch-up re-delivery never becomes a crash loop.
   */
  @Test
  void atOrBelowTheOldestFrameStaysSkipped() {
    LedgerStateTracker t = trackerAt300(canonicalBlocks());
    assertDoesNotThrow(
        () ->
            t.applyBlock(
                new LedgerPoint(50, filled(32, 0x10)), dijkstraBlock(50, filled(32, 0xC5))));
    assertDoesNotThrow(
        () ->
            t.applyBlock(
                new LedgerPoint(100, filled(32, 0x11)), dijkstraBlock(100, filled(32, 0xC6))));
    assertEquals(Optional.of(P300), t.trackerPoint());
  }

  /**
   * (+) The legitimate fork switch: rollbackTo the ancestor first, then the fork's block folds at a
   * slot below the pre-rollback tip.
   */
  @Test
  void rollbackThenForkBlockFoldsNormally() {
    LedgerStateTracker t = trackerAt300(canonicalBlocks());
    t.rollbackTo(P200);
    byte[] staker = filled(28, 0xB2);
    byte[] pool = filled(28, 0xBB);
    LedgerPoint fork = new LedgerPoint(250, filled(32, 0x12));
    assertDoesNotThrow(
        () ->
            t.applyBlock(fork, dijkstraBlock(250, filled(32, 0xC7), delegationBody(staker, pool))));
    assertEquals(
        Optional.of(HexFormat.of().formatHex(pool)),
        t.ledgerState().delegatedPool(Credential.keyHash(staker)));
    assertEquals(Optional.of(fork), t.trackerPoint());
  }

  /** (+) Without a journal (no schedule) there is no evidence, so the old skip is kept. */
  @Test
  void withoutJournalEarlierSlotsStaySkipped() {
    LedgerStateTracker t = new LedgerStateTracker();
    t.applyBlock(P100, dijkstraBlock(100, filled(32, 0xC0)));
    t.applyBlock(P300, dijkstraBlock(300, filled(32, 0xC2)));
    assertDoesNotThrow(
        () ->
            t.applyBlock(
                new LedgerPoint(200, filled(32, 0x13)), dijkstraBlock(200, filled(32, 0xC8))));
    assertEquals(Optional.of(P300), t.trackerPoint());
  }
}
