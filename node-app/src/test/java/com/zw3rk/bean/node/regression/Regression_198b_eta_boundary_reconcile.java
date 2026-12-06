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
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.FromGenesisEpochNonce;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression #198b — the magic-164 118→119 η wipeout: <b>0 of 41 forged blocks adopted</b> across
 * epochs 119-121, while the very same node followed the canonical chain perfectly and its Leios
 * votes were accepted throughout.
 *
 * <p><b>Why it is invisible and total.</b> The producer's VRF proofs are computed against η. No
 * bean follow-path layer validates an incoming header's VRF (the live posture is {@code header:
 * … OFF (not wired — no validation)}), so a drifted η costs nothing locally — bean keeps following
 * the network — while every peer rejects 100% of our forges. Votes are unaffected because they ride
 * the BLS committee, not the VRF. The live evidence: forged FIRST at the contested height in 32 of
 * 41 cases (by up to +59 slots) and still orphaned every time; pool {@code blocks_epoch} pinned at
 * 0 against a {@code blocks_total} of 274-291; and a clean from-genesis refold of the SAME local
 * chain produced η₁₂₂ {@code 4175ed8e…} where the live fold had {@code 5b7770dc…}.
 *
 * <p><b>The contract under test.</b> The incremental fold is an optimisation; the straight-line
 * fold of the chain bean has actually adopted is the definition. At every epoch rollover the engine
 * must recompute η from the store and serve THAT — so any incremental drift, whatever its
 * mechanism, is corrected before it can invalidate an epoch of forges. #198 fixed one such
 * mechanism (a no-op {@code rollbackTo}); this pins the outcome rather than the mechanism, because
 * the live recurrence happened with that fix present and no undo-log warning fired.
 */
final class Regression_198b_eta_boundary_reconcile {

  /** A 64-byte VRF output (OutputVRF is exactly 64 bytes from decoder version 12). */
  private static byte[] vrf64(int b) {
    byte[] a = new byte[64];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }


  // Mirrors FromGenesisEpochNonceTest: epoch = [0,100), ceil(4k/f) = 16 ⇒ epoch-0's candidate
  // freezes at slot >= 84, so a slot-60 contribution still lands in the epoch-1 η.
  private static final long EPOCH_LENGTH = 100;
  private static final long K = 2;
  private static final double F = 0.5;
  private static final byte[] ETA0 = filled(0xE0);

  private static final byte[] OUT_A = vrf64(0x01); // canonical, epoch 0
  private static final byte[] OUT_B = vrf64(0x02); // canonical, epoch 0
  private static final byte[] OUT_PHANTOM = vrf64(0x77); // folded live, never on the canonical chain
  private static final byte[] OUT_D = vrf64(0x31); // canonical, first epoch-1 block (ticks over)

  @Test
  void aBoundaryRollingOverRefoldsEtaFromTheCanonicalChain(@TempDir Path dir) {
    // The boundary reconciliation runs on a background thread by default now (P3-B, covered by
    // FromGenesisEpochNonceAsyncReconcileTest). This test's oracle is the synchronous rollover:
    // η read right after the boundary block already equals the straight-line fold. Pin that mode
    // for this test only.
    String async = FromGenesisEpochNonce.BOUNDARY_RECONCILE_ASYNC_PROPERTY;
    String asyncBefore = System.getProperty(async);
    System.setProperty(async, "false");
    try {
      boundaryRolloverRefoldsEta(dir);
    } finally {
      if (asyncBefore == null) {
        System.clearProperty(async);
      } else {
        System.setProperty(async, asyncBefore);
      }
    }
  }

  private void boundaryRolloverRefoldsEta(Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      addStored(db, 0, 10, block(10, OUT_A));
      addStored(db, 1, 50, block(50, OUT_B));

      FromGenesisEpochNonce live = engine(db);
      live.rebuild(db); // boot: store-exact, epoch 0

      // The drift: a contribution folded live that the canonical chain does not carry. This is the
      // OBSERVED failure shape (live fold != store fold) reproduced directly; #198's reorg path is
      // one way to get here, and the live recurrence proves it is not the only one.
      live.applyBlock(point(60, OUT_PHANTOM), block(60, OUT_PHANTOM));

      // The first epoch-1 block arrives on the canonical chain and ticks the boundary.
      addStored(db, 2, 110, block(110, OUT_D));
      live.applyBlock(point(110, OUT_D), block(110, OUT_D));

      byte[] canonical = straightLineEta(db);
      assertArrayEquals(
          canonical,
          live.forEpoch(1),
          "at the epoch rollover η must equal a straight-line fold of the canonical chain");
    }
  }

  @Test
  void withoutTheReconciliationTheDriftSurvivesTheBoundary(@TempDir Path dir) {
    // The red half: pins that the drift is real and that the rollover refold is what heals it —
    // otherwise this test would pass for the wrong reason on a fold that never drifted at all.
    String prev = System.getProperty(FromGenesisEpochNonce.BOUNDARY_RECONCILE_PROPERTY);
    System.setProperty(FromGenesisEpochNonce.BOUNDARY_RECONCILE_PROPERTY, "false");
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      addStored(db, 0, 10, block(10, OUT_A));
      addStored(db, 1, 50, block(50, OUT_B));

      FromGenesisEpochNonce live = engine(db);
      live.rebuild(db);
      live.applyBlock(point(60, OUT_PHANTOM), block(60, OUT_PHANTOM));

      addStored(db, 2, 110, block(110, OUT_D));
      live.applyBlock(point(110, OUT_D), block(110, OUT_D));

      assertFalse(
          Arrays.equals(straightLineEta(db), live.forEpoch(1)),
          "opted out, the drifted η survives the boundary — the 0-of-41 live shape");
    } finally {
      if (prev == null) {
        System.clearProperty(FromGenesisEpochNonce.BOUNDARY_RECONCILE_PROPERTY);
      } else {
        System.setProperty(FromGenesisEpochNonce.BOUNDARY_RECONCILE_PROPERTY, prev);
      }
    }
  }

  /** η₁ as a fresh engine folds the store end to end — the definition the producer must forge with. */
  private static byte[] straightLineEta(ChainDb db) {
    FromGenesisEpochNonce oracle = engine(db);
    oracle.rebuild(db);
    return oracle.forEpoch(1);
  }

  private static FromGenesisEpochNonce engine(ChainDb db) {
    return new FromGenesisEpochNonce(
        ETA0,
        EpochSchedule.fromGenesis(EPOCH_LENGTH),
        K,
        F,
        () -> db.tip().map(b -> b.slotNo()).orElse(-1L));
  }

  private static LedgerPoint point(long slot, byte[] out) {
    return new LedgerPoint(slot, Blake2b.hash256(block(slot, out)));
  }

  private static void addStored(ChainDb db, long blockNo, long slot, byte[] body) {
    byte[] hash = Blake2b.hash256(body);
    byte[] prev = blockNo == 0 ? new byte[0] : db.tip().orElseThrow().hash();
    db.addBlock(new ChainDb.Block(blockNo, slot, hash, prev, new byte[] {(byte) blockNo}, body));
  }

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

  /** A Dijkstra (arm-8) ranking block with a 10-field Praos header carrying the given VRF output. */
  private static byte[] block(long slot, byte[] vrfOutput) {
    CborWriter hb =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(0) // 0 block_number
            .writeUInt(slot); // 1 slot
    hb.writeNull(); // 2 prev_hash
    hb.writeBytes(fill(32, 0xC0)) // 3 issuer_vkey
        .writeBytes(fill(32, 0x22)) // 4 vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(vrfOutput) // 5 vrf_cert = [output(32), proof(80)]
        .writeBytes(fill(80, 0x44))
        .writeUInt(0) // 6 block_body_size
        .writeBytes(fill(32, 0x00)) // 7 block_body_hash
        .writeArrayHeader(4)
        .writeBytes(fill(32, 0x55)) // 8 operational_cert
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(fill(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0); // 9 protocol_version
    byte[] header = hb.writeBytes(fill(448, 0x77)).toByteArray();
    byte[] emptyArr = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8) // Dijkstra cardanoBlock union arm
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
}
