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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.NodeFollower;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression — the from-genesis UTxO-overlay rebuild must never rewind to slot 0 on an in-process
 * relay reconnect.
 *
 * <p><b>The bug (live on the magic-164 Leios testnet, after #78/#79 landed).</b> On the
 * snapshot-less / from-genesis follow path bean correctly resets its UTxO overlay to genesis when
 * the reopened durable runs are inconsistent with the chain store (the #79 reset), then re-follows
 * from slot 0 to rebuild it — applying the blocks the local immutable store already holds. But the
 * rebuild <i>never completed</i>: the bootstrap relay resets the TCP connection every few minutes
 * (normal), and on each in-process reconnect the follow loop re-ran the {@code #74} cross-restart
 * overlay heal — which rewound the live, correctly-advancing overlay back to the chain-store tip
 * whenever that tip dipped below the overlay mid-rebuild — and then resumed from there. One single
 * process run (same PID, no JVM restart) logged exactly <b>one</b> "resetting the overlay to
 * genesis" yet <b>five</b> "follow: resuming from slot 0", and the follow cursor advanced to block
 * 111616 then fell back to block ~479 — so the rebuild could never reach the tip and {@code query
 * utxo} stayed wrong.
 *
 * <p><b>The fix.</b> The cross-restart heal ({@link NodeFollower#shouldRealignOverlay}) runs only
 * on the process's <i>first</i> connection — it reconciles state two prior runs left inconsistent.
 * On an in-process reconnect the live overlay's {@link SnapshotUtxoLsm#currentPoint()} is the
 * authority and is never rewound, so the resume goes strictly forward (resumeStart over the live
 * point) and the rebuild makes monotonic progress despite relay drops.
 */
final class Regression_genesis_rebuild_reconnect_no_rewind {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  /**
   * Slot 0, zero-hash genesis point — the snapshot-less overlay base (FullNodeMain.GENESIS_POINT).
   */
  private static final LedgerPoint GENESIS = new LedgerPoint(0, new byte[32]);

  /** The cold-start fallback the follow loop passes — the snapshot-less origin (slot 0). */
  private static final Point COLD_START = Point.at(0, new byte[32]);

  private static byte[] enterpriseAddr(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60; // enterprise, testnet
    java.util.Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  /** A Conway ada-only TxOut {@code {0: address, 1: coin}}. */
  private static byte[] conwayTxOut(byte[] addr, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  /** A block creating one fresh output paying {@code addr} (spends nothing — a pure create). */
  private static ConwayBlockBody createOnly(byte[] addr, long coin) {
    byte[] out = conwayTxOut(addr, coin);
    byte[] body =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0) // inputs
            .writeArrayHeader(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeEncoded(out)
            .toByteArray();
    Transaction tx = new Transaction(new byte[0], List.of(), List.of(), 0);
    return new ConwayBlockBody(
        List.of(new ConwayBlockBody.BlockTransaction(tx, body, null, null, null, true)));
  }

  private static LedgerPoint at(long slot) {
    return new LedgerPoint(
        slot, new byte[] {(byte) slot, (byte) (slot >>> 8), (byte) (slot >>> 16)});
  }

  private static Point point(long slot) {
    return Point.at(slot, new byte[] {(byte) slot, (byte) (slot >>> 8), (byte) (slot >>> 16)});
  }

  /**
   * The from-genesis rebuild, faithfully reproduced through the real {@link SnapshotUtxoLsm} (with
   * a real on-disk LSM overlay + checkpoint point file) and the real {@link
   * NodeFollower#shouldRealignOverlay} gate the follow loop applies. After the overlay's live point
   * has advanced to slot N (the rebuild's progress), a relay reconnect occurs while the chain-store
   * tip transiently lags below N. The follow loop must NOT rewind the live overlay on the
   * reconnect, so the resume is at the live point (forward), not a rewind to the lagging tip.
   */
  @Test
  void inProcessReconnectMidRebuildResumesForwardNeverRewindsToGenesis(@TempDir Path dir)
      throws Exception {
    Path overlayDir = dir.resolve("utxo-overlay-lsm");
    Path pointFile = dir.resolve("utxo-overlay-lsm-point");
    try (RawUtxoStore base =
            RawUtxoStore.build(dir.resolve("base"), java.util.Collections.emptyIterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(overlayDir, BPK)) {
      // A small flush cadence (flushEvery=4, maxHistory=8) so the rebuild actually flushes +
      // checkpoints partway through — exercising the persisted-checkpoint-vs-live-point distinction
      // that production hits only after thousands of blocks. The point file is wired (persistence
      // ON), so the #79 reset's checkpoint(genesis) and every fold's checkpoint(settled) are
      // written.
      SnapshotUtxoLsm overlayUtxo =
          new SnapshotUtxoLsm(
              null, 0, base, overlay, GENESIS, /* maxHistory */ 8, /* flushEvery */ 4, pointFile);

      // #79 reset, run ONCE at process start: return the overlay to genesis so it rebuilds cleanly.
      overlayUtxo.reset(GENESIS);
      assertEquals(0L, overlayUtxo.currentPoint().slot(), "overlay starts the rebuild at genesis");

      // The rebuild applies a run of blocks; the overlay's LIVE applied point advances well past 0
      // (and past the flush cadence, so a checkpoint at the settled prefix is written to disk).
      long appliedThrough = 0L;
      for (long slot = 100L; slot <= 4_000L; slot += 100L) {
        overlayUtxo.apply(at(slot), createOnly(enterpriseAddr((int) (slot & 0xFF)), 1_000 + slot));
        appliedThrough = slot;
      }
      assertEquals(
          appliedThrough,
          overlayUtxo.currentPoint().slot(),
          "the rebuild advanced the overlay's live applied point");

      // *** The reconnect. *** The relay dropped the connection mid-rebuild. The chain-store tip is
      // BELOW the live overlay point (a relay rollback the chain store took, or the immutable tip
      // lagging the live in-memory overlay): exactly the condition the #74 heal triggers on. But
      // this
      // is a RECONNECT (firstConnection == false), so the heal MUST be skipped — re-running it
      // would
      // rewind the live overlay back to the lagging tip and re-stream the rebuild from there.
      Point laggingChainTip = point(479L); // the magic-164 "back to block ~479"
      assertFalse(
          NodeFollower.shouldRealignOverlay(
              /* firstConnection */ false,
              laggingChainTip,
              point(overlayUtxo.currentPoint().slot())),
          "an in-process reconnect MUST NOT re-run the cross-restart overlay heal — re-running it"
              + " rewound the live overlay to the lagging chain-store tip and made the rebuild loop"
              + " forever (magic-164, 2026-06-25)");

      // Since the heal is skipped, the live overlay is untouched and the resume goes FORWARD — the
      // follow-loop resume (resumeFor) returns the live overlay point, NOT min'd down to the
      // lagging
      // chain-store tip (which is what looped the rebuild forever before the fix).
      Point reconnectResume =
          NodeFollower.resumeFor(
              /* firstConnection */ false, laggingChainTip, overlayUtxo.appliedPoint(), COLD_START);
      assertEquals(
          appliedThrough,
          reconnectResume.slotNo(),
          "an in-process reconnect resumes from the live overlay point (forward), never the lagging"
              + " tip / slot 0");
      // The first connection, by contrast, still bounds the resume by the chain-store tip (no-gap
      // startup invariant) — proving the reconnect change is scoped to reconnects only.
      assertEquals(
          laggingChainTip.slotNo(),
          NodeFollower.resumeFor(
                  /* firstConnection */ true,
                  laggingChainTip,
                  overlayUtxo.appliedPoint(),
                  COLD_START)
              .slotNo(),
          "the first connection still bounds the resume by the chain-store tip (startup no-gap)");
      assertEquals(
          appliedThrough,
          overlayUtxo.currentPoint().slot(),
          "the live overlay point was not rewound by the reconnect");
    }
  }

  /**
   * The #74 cross-restart heal is preserved: on the process's <b>first</b> connection, an overlay
   * genuinely ahead of the durable chain-store tip (the prior run's checkpoint persisted past
   * blocks this run lost) is still realigned + re-applied. The fix narrows the heal to the first
   * connection; it must not weaken the start-of-process reconciliation.
   */
  @Test
  void firstConnectionStillHealsAnOverlayAheadOfTheChainStore(@TempDir Path dir) throws Exception {
    try (RawUtxoStore base =
            RawUtxoStore.build(dir.resolve("base"), java.util.Collections.emptyIterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(overlayDir(dir), BPK)) {
      SnapshotUtxoLsm overlayUtxo =
          new SnapshotUtxoLsm(null, 0, base, overlay, at(2_296_000L), 2160, null);
      overlayUtxo.apply(at(2_341_791L), createOnly(enterpriseAddr(0x02), 1)); // overlay ahead at Y
      assertEquals(2_341_791L, overlayUtxo.currentPoint().slot());

      Point chainStoreTip = point(2_296_694L); // X — durable tip, behind Y
      assertTrue(
          NodeFollower.shouldRealignOverlay(
              /* firstConnection */ true, chainStoreTip, point(2_341_791L)),
          "the first connection still heals an overlay ahead of the chain-store tip (#74)");
      // And realignTo rewinds it (the loop performs this when the gate is true).
      assertTrue(
          overlayUtxo.realignTo(new LedgerPoint(chainStoreTip.slotNo(), chainStoreTip.hash())),
          "the ahead overlay rewinds to the durable tip so the (X, Y] window is re-applied");
      assertEquals(2_296_694L, overlayUtxo.currentPoint().slot(), "overlay realigned to X");
    }
  }

  private static Path overlayDir(Path dir) {
    return dir.resolve("utxo-overlay-lsm");
  }
}
