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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.FromGenesisEpochNonce;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression #198 — the leios/magic-164 epoch-17 η divergence (0/187 forged blocks adopted from the
 * 16→17 boundary, slot 1468800).
 *
 * <p><b>The live shape.</b> The from-genesis producer forges with {@link FromGenesisEpochNonce},
 * whose fold was <em>forward-only</em>: {@code rollbackTo} was a no-op and {@code applyBlock}
 * skipped any block at or before the last folded slot. On a reorg <b>inside the candidate window</b>
 * (before the ⌈4k/f⌉ randomness-stabilisation freeze) that combination corrupts the next epoch's η
 * two ways at once: the LOSING branch's already-folded VRF contributions are never unwound, and the
 * WINNING branch's blocks at slots ≤ the losing tip are silently dropped by the idempotency guard.
 * The frozen candidate then differs from the network's, so <em>every</em> VRF proof bean computes
 * for the next epoch is invalid against the network's η — a 100% adoption wipeout starting exactly
 * at the boundary, while bean stays self-consistent (its validators track the canonical chain
 * correctly via the rollback-correct {@code PeerHeaderValidator}s). On 2026-07-17 the live node had
 * 14 such reorgs (and 63 forged-then-orphaned own blocks) inside epoch 17's candidate window
 * [1382400, 1434240); its η₁₇ {@code f3615e0d…} diverged from the canonical refold
 * {@code 48432345…} (etaRefold harness; η₁₄–η₁₆ reproduced byte-exact) and the network orphaned
 * all 187+ post-boundary forges.
 *
 * <p><b>The contract under test.</b> {@code rollbackTo} must restore the fold to the state at the
 * rollback point (the {@code ReorgCoordinator} then re-applies the winning branch), exactly like
 * {@code PeerHeaderValidator#rollbackTo} — so a reorg + branch re-apply yields the same η as a
 * straight-line fold of the winning chain.
 */
final class Regression_198_leios_ep17_eta_reorg_candidate_window {

  /** A 64-byte VRF output (OutputVRF is exactly 64 bytes from decoder version 12). */
  private static byte[] vrf64(int b) {
    byte[] a = new byte[64];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }


  // Small synthetic consensus params (mirrors SyntheticLeiosEtaReorgFoldTest): epoch = [0,100),
  // 4k/f window = 16 ⇒ the epoch-0 candidate freezes at slot 84. All folded slots stay < 84, so
  // every contribution below lands in the epoch-1 η.
  private static final long EPOCH_LENGTH = 100;
  private static final long K = 2;
  private static final double F = 0.5;
  private static final byte[] ETA0 = filled(0xE0);

  private static final byte[] OUT_A = vrf64(0x01);
  private static final byte[] OUT_B = vrf64(0x02);
  private static final byte[] OUT_X1 = vrf64(0x11); // losing branch (folded live, then reorged out)
  private static final byte[] OUT_X2 = vrf64(0x12);
  private static final byte[] OUT_C1 = vrf64(0x21); // winning branch — overlapping (lower) slots
  private static final byte[] OUT_C2 = vrf64(0x22);
  private static final byte[] OUT_C3 = vrf64(0x23);
  private static final byte[] OUT_D = vrf64(0x31); // first epoch-1 block (ticks the boundary)

  private static byte[] filled(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static FromGenesisEpochNonce engine() {
    return new FromGenesisEpochNonce(
        ETA0, EpochSchedule.fromGenesis(EPOCH_LENGTH), K, F, () -> -1L);
  }

  /** A Dijkstra (arm-8) ranking block with a 10-field Praos header (VRF cert at field 5). */
  private static byte[] dijkstraBlock(long slot, byte[] vrfOutput) {
    CborWriter hb =
        new CborWriter().writeArrayHeader(2).writeArrayHeader(10).writeUInt(0).writeUInt(slot);
    hb.writeNull(); // prev-hash null ⇒ lab stays neutral; the η under test is the candidate fold
    hb.writeBytes(fill(32, 0xC0))
        .writeBytes(fill(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(vrfOutput)
        .writeBytes(fill(80, 0x44))
        .writeUInt(0)
        .writeBytes(fill(32, 0x00))
        .writeArrayHeader(4)
        .writeBytes(fill(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(fill(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0);
    byte[] header = hb.writeBytes(fill(448, 0x77)).toByteArray();
    byte[] emptyArr = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8)
        .writeArrayHeader(7)
        .writeEncoded(header)
        .writeEncoded(emptyArr)
        .writeEncoded(emptyArr)
        .writeEncoded(emptyMap)
        .writeEncoded(emptyArr)
        .writeNull()
        .writeNull()
        .toByteArray();
  }

  private static LedgerPoint fold(FromGenesisEpochNonce e, long slot, byte[] vrfOutput) {
    byte[] block = dijkstraBlock(slot, vrfOutput);
    LedgerPoint p = new LedgerPoint(slot, Blake2b.hash256(block));
    e.applyBlock(p, block);
    return p;
  }

  /**
   * The live corruption shape: a reorg inside the candidate window whose winning branch has blocks
   * at slots ≤ the losing branch's tip. After {@code rollbackTo}(ancestor) + branch re-apply (the
   * {@code ReorgCoordinator} contract), the epoch-1 η must equal the straight-line fold of the
   * winning chain — i.e. the losing branch's contributions are unwound and the winning branch's
   * overlapping-slot blocks are folded, not skipped.
   */
  @Test
  void reorgInsideCandidateWindowYieldsTheWinningChainsEta() {
    // The node's path: canonical prefix, a losing branch, the reorg, the winning branch, the tick.
    FromGenesisEpochNonce live = engine();
    fold(live, 10, OUT_A);
    LedgerPoint ancestor = fold(live, 30, OUT_B); // the reorg's common ancestor
    fold(live, 50, OUT_X1); // losing branch — folded live…
    fold(live, 60, OUT_X2); // …to tip slot 60
    live.rollbackTo(ancestor); // ReorgCoordinator: roll the sinks back to the ancestor…
    fold(live, 40, OUT_C1); // …then re-apply the winning branch (40, 55 ≤ losing tip 60!)
    fold(live, 55, OUT_C2);
    fold(live, 70, OUT_C3);
    fold(live, 110, OUT_D); // first epoch-1 block ⇒ tickEpoch

    // Ground truth: the same winning chain folded straight-line (no reorg ever happened).
    FromGenesisEpochNonce canonical = engine();
    fold(canonical, 10, OUT_A);
    fold(canonical, 30, OUT_B);
    fold(canonical, 40, OUT_C1);
    fold(canonical, 55, OUT_C2);
    fold(canonical, 70, OUT_C3);
    fold(canonical, 110, OUT_D);

    assertEquals(1, live.currentEpoch());
    assertEquals(1, canonical.currentEpoch());
    assertArrayEquals(
        canonical.forEpoch(1),
        live.forEpoch(1),
        "after a reorg + branch re-apply the η must equal the winning chain's straight-line fold"
            + " (losing contributions unwound, overlapping-slot winners folded)");
  }

  /**
   * The idempotency guard must still hold <em>without</em> an intervening rollback: a duplicate /
   * out-of-order re-delivery (catch-up→live overlap) must not double-fold — the original #119
   * guarantee this fix must not regress.
   */
  @Test
  void duplicateRedeliveryWithoutRollbackIsStillSkipped() {
    FromGenesisEpochNonce e = engine();
    fold(e, 10, OUT_A);
    fold(e, 30, OUT_B);
    fold(e, 110, OUT_D); // ticks to epoch 1
    byte[] eta1 = e.forEpoch(1).clone();

    fold(e, 30, OUT_B); // duplicate ⇒ skipped
    fold(e, 10, OUT_A); // out-of-order ⇒ skipped
    fold(e, 110, OUT_D); // duplicate boundary block ⇒ skipped

    assertEquals(1, e.currentEpoch());
    assertArrayEquals(eta1, e.forEpoch(1), "duplicates without a rollback never double-fold");
  }
}
