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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.FromGenesisCertStateReplay;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (#117): a from-genesis node's staking-ledger tracker is seeded at GENESIS, but the
 * durable UTxO overlay makes the live follow RESUME FROM THE TIP — so the tracker, a follow {@code
 * BlockSink}, only ever sees blocks from the resume point forward and NEVER folds the historical
 * pool-registration / stake-delegation certs (registered tens of thousands of blocks back). The
 * result was every pool reading {@code registered=false} / σ=0, so a from-genesis producer was
 * never VRF-elected and could not register pools / compute σ live.
 *
 * <p>This test reproduces the bug — a tracker fed ONLY the resume-tail blocks (the live follow's
 * view) does not see the historical pool — and proves {@link FromGenesisCertStateReplay#rebuild}
 * fixes it: replaying the local durable chain genesis→tip on boot registers the pool. It also pins
 * the idempotency contract: re-applying the resume tail after the rebuild does not double-fold.
 */
final class Regression_117_from_genesis_certstate_not_rebuilt_on_resume {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** pool_registration cert body (type 3) — the cert that makes a pool VRF-electable. */
  private static byte[] poolRegBody(byte[] poolId, byte[] vrf) {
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
        .writeArrayHeader(10)
        .writeUInt(3)
        .writeBytes(poolId)
        .writeBytes(vrf)
        .writeUInt(0)
        .writeUInt(170_000_000L)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(1)
        .writeBytes(filled(29, 0xE0))
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeNull()
        .toByteArray();
  }

  private static byte[] plainBody() {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .toByteArray();
  }

  /** A Dijkstra (arm-8) ranking block wrapping the given tx bodies (cf. LedgerStateTrackerTest). */
  private static byte[] dijkstraBlock(long slot, byte[]... txBodies) {
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(1)
            .writeUInt(slot)
            .writeNull()
            .writeBytes(filled(32, 0xC0))
            .writeBytes(filled(32, 0x22))
            .writeArrayHeader(2)
            .writeBytes(filled(64, 0x33))
            .writeBytes(filled(80, 0x44))
            .writeUInt(0)
            .writeBytes(filled(32, 0x00))
            .writeArrayHeader(4)
            .writeBytes(filled(32, 0x55))
            .writeUInt(0)
            .writeUInt(0)
            .writeBytes(filled(64, 0x66))
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0)
            .writeBytes(filled(448, 0x77))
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
        .writeUInt(8)
        .writeArrayHeader(7)
        .writeEncoded(header)
        .writeEncoded(txSeg.toByteArray())
        .writeEncoded(witSeg.toByteArray())
        .writeEncoded(emptyMap)
        .writeEncoded(emptyArray)
        .writeNull()
        .writeNull()
        .toByteArray();
  }

  private static ChainDb open(Path dir) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
  }

  private static void addStored(ChainDb db, long blockNo, byte[] body) {
    byte[] hash = Blake2b.hash256(body);
    byte[] prev = blockNo == 0 ? new byte[0] : db.tip().orElseThrow().hash();
    db.addBlock(
        new ChainDb.Block(
            blockNo, 100L * (blockNo + 1), hash, prev, new byte[] {(byte) blockNo}, body));
  }

  @Test
  void liveFollowResumingFromTipMissesHistoricalPoolUntilTheBootReplayRebuildsIt(
      @TempDir Path dir) {
    byte[] poolId = filled(28, 0xAA);
    String poolHex = HEX.formatHex(poolId);

    try (ChainDb db = open(dir)) {
      // Block 0 registers the pool (the historical block, far behind the tip); blocks 1..2 are the
      // certless resume tail near the tip (where the durable-overlay follow picks up).
      addStored(db, 0, dijkstraBlock(100L, poolRegBody(poolId, filled(32, 0x01))));
      addStored(db, 1, dijkstraBlock(200L, plainBody()));
      addStored(db, 2, dijkstraBlock(300L, plainBody()));

      // BUG: the live follow resumes from the TIP, so the tracker only ever sees the resume tail
      // (blocks 1..2) and never the historical pool-registration in block 0 → registered=false /
      // σ=0.
      LedgerStateTracker buggy = new LedgerStateTracker();
      for (long n = 1; n <= 2; n++) {
        StoredBlock b = db.atNumber(n).orElseThrow();
        buggy.applyBlock(new LedgerPoint(b.slotNo(), b.hash()), b.body());
      }
      assertFalse(
          buggy.isPoolRegistered(poolHex),
          "reproduces #117: a follow resuming from the tip never folds the historical pool-reg");

      // FIX: replay the local durable chain genesis→tip on boot before the follow resumes.
      LedgerStateTracker fixed = new LedgerStateTracker();
      long folded = FromGenesisCertStateReplay.rebuild(db, fixed);
      assertEquals(3L, folded);
      assertTrue(
          fixed.isPoolRegistered(poolHex),
          "#117 fixed: the boot replay rebuilds the historical pool-registration from local"
              + " storage");

      // Idempotency: the follow then resumes and re-applies the tail (blocks 1..2) — these are at
      // or
      // before the tracker's current point, so applyBlock skips them (no double-fold), and the pool
      // stays registered.
      for (long n = 1; n <= 2; n++) {
        StoredBlock b = db.atNumber(n).orElseThrow();
        fixed.applyBlock(new LedgerPoint(b.slotNo(), b.hash()), b.body());
      }
      assertTrue(
          fixed.isPoolRegistered(poolHex),
          "re-applying the resume tail after the rebuild is idempotent (no double-fold, still"
              + " registered)");
      assertEquals(
          Optional.of(new LedgerPoint(300L, Blake2b.hash256(dijkstraBlock(300L, plainBody())))),
          fixed.trackerPoint(),
          "the tracker stays at the tip — the idempotent re-apply did not rewind it");
    }
  }
}
