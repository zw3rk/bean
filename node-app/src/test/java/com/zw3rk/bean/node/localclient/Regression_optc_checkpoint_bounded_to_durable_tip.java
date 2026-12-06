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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.node.GenesisOverlayResume;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (Option C, follow-up to #131) — the from-genesis Leios producer did a deep {@code
 * REALIGN_TO_TIP} over a full k-block window on <b>every</b> restart, because its durable UTxO
 * checkpoint was persisted ~k blocks AHEAD of the chain store's recoverable tip.
 *
 * <p><b>The RCA (live on magic-164).</b> The {@code ChainDb} keeps its most recent {@code k=2160}
 * blocks in an <em>in-memory</em> volatile fragment and only settles blocks beyond {@code k} into
 * the durable {@code ImmutableDb} (its {@code settleLoop} close-drain settles only beyond {@code k}
 * — the ≤{@code k} fragment is intentionally left volatile). So the chain store's durable tip is
 * structurally {@code live_tip − k}, whether the node is killed or shuts down cleanly. The #83
 * periodic {@code persist()} (every 60s), however, checkpointed the UTxO overlay at the <b>live
 * tip</b>. The two durable frontiers were therefore always ~{@code k} blocks apart, so the startup
 * reconciliation saw {@code checkpoint.slot &gt; chainStoreTip.slot} and {@code REALIGN_TO_TIP}-ed
 * the whole {@code (tip, checkpoint]} window every single restart (live: three consecutive restarts
 * realigning ~63,000 slots — checkpoint 1322110 vs chain-store tip 1259271).
 *
 * <p><b>The fix (Option C).</b> The periodic + shutdown checkpoints call {@code persistUpTo(durable
 * tip slot)} ({@code ImmutableDb.tipSlot()}) instead of {@code persist()}: the durable overlay
 * checkpoint is bounded to the chain store's DURABLE tip and never written ahead of it. On restart
 * the checkpoint is at/below the recoverable tip → {@code RESUME} (a benign, bounded catch-up), not
 * a deep realign. This test drives both polarities on the {@code SnapshotUtxoLsm} directly: the
 * bounded checkpoint {@code RESUME}s, while the old live-tip {@code persist()} {@code
 * REALIGN_TO_TIP}s — pinning that the bound is exactly what removes the deep realign.
 */
final class Regression_optc_checkpoint_bounded_to_durable_tip {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  /** The origin point of a snapshot-less (from-genesis) net — slot 0, zero hash. */
  private static final LedgerPoint GENESIS = new LedgerPoint(0, new byte[32]);

  /** Large fold cadence + window so {@code apply}'s inline fold never fires — we drive the fold. */
  private static final int MAX_HISTORY = 100;

  private static final int FLUSH_EVERY = 1000;

  private static byte[] txId(int seed) {
    byte[] id = new byte[32];
    id[0] = (byte) (seed >>> 8);
    id[31] = (byte) seed;
    return id;
  }

  private static byte[] enterpriseAddr(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60; // enterprise, testnet
    java.util.Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  private static byte[] conwayTxOut(byte[] addr, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  /**
   * A point whose hash is a deterministic function of its slot (so on-chain membership is exact).
   */
  private static LedgerPoint at(long slot) {
    return new LedgerPoint(slot, java.nio.ByteBuffer.allocate(32).putLong(24, slot).array());
  }

  /** A block: one tx spending {@code (spendTxid, 0)} and creating {@code newTxOut}. */
  private static ConwayBlockBody spendAndCreate(byte[] spendTxid, byte[] newTxOut) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(spendTxid)
            .writeUInt(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeEncoded(newTxOut)
            .toByteArray();
    Transaction tx =
        new Transaction(new byte[0], List.of(new Transaction.Input(spendTxid, 0)), List.of(), 0);
    return new ConwayBlockBody(
        List.of(new ConwayBlockBody.BlockTransaction(tx, body, null, null, null, true)));
  }

  /** Apply five on-chain blocks at slots 10..50 (live tip = 50), each creating a fresh output. */
  private static void applyChain(SnapshotUtxoLsm utxo) {
    for (int i = 1; i <= 5; i++) {
      long slot = i * 10L;
      utxo.apply(
          at(slot), spendAndCreate(txId(0x100 + i), conwayTxOut(enterpriseAddr(i), 1000 + i)));
    }
  }

  /**
   * The fix: {@code persistUpTo(durableSlot=30)} bounds the durable checkpoint to the chain store's
   * durable tip (30), NOT the live tip (50). On reopen the checkpoint is at 30 (== the recoverable
   * chain-store tip) and the startup reconciliation {@code RESUME}s — no deep realign.
   */
  @Test
  void persistUpToBoundsCheckpointToDurableTipAndResumes(@TempDir Path dir) throws Exception {
    Path overlayDir = dir.resolve("overlay");
    Path pointFile = dir.resolve("overlay-point");
    long durableTipSlot = 30; // chain store's recoverable tip = live_tip − k in the field

    try (RawUtxoStore base =
        RawUtxoStore.build(
            dir.resolve("base"),
            List.of(new RawUtxoStore.Entry(txId(0x01), 0, conwayTxOut(enterpriseAddr(1), 100)))
                .iterator())) {

      // --- Run: apply the chain to live tip 50, then Option C persist bounded to the durable tip.
      try (LsmUtxoStore overlay = LsmUtxoStore.create(overlayDir, BPK)) {
        SnapshotUtxoLsm utxo =
            new SnapshotUtxoLsm(
                null, 0, base, overlay, GENESIS, MAX_HISTORY, FLUSH_EVERY, pointFile);
        applyChain(utxo);
        assertEquals(50, utxo.currentPoint().slot(), "the live overlay tip is 50");

        utxo.persistUpTo(durableTipSlot);

        assertEquals(
            durableTipSlot,
            overlay.highestFlushedSlot(),
            "the durable overlay checkpoint is BOUNDED to the chain-store durable tip (30), NOT the"
                + " live tip (50)");
      }

      // --- Restart: reopen the durable runs. The checkpoint resumes at the durable tip (30).
      try (LsmUtxoStore reopened = LsmUtxoStore.open(overlayDir, BPK)) {
        SnapshotUtxoLsm resumed =
            new SnapshotUtxoLsm(
                null, 0, base, reopened, GENESIS, MAX_HISTORY, FLUSH_EVERY, pointFile);
        assertEquals(
            durableTipSlot,
            resumed.currentPoint().slot(),
            "the reopened checkpoint is at/below the durable chain-store tip — a consistent"
                + " resume");

        // The chain store recovers to its durable tip Y=at(30) (the ≤k volatile blocks above it
        // were
        // never durable). The checkpoint is exactly at that tip → RESUME, NOT a deep realign.
        LedgerPoint chainStoreTip = at(durableTipSlot);
        Predicate<LedgerPoint> onChain = p -> p.equals(chainStoreTip);
        assertEquals(
            GenesisOverlayResume.Action.RESUME,
            GenesisOverlayResume.decide(
                Optional.of(resumed.currentPoint()), Optional.of(chainStoreTip), onChain),
            "a checkpoint bounded to the durable tip RESUMEs — the deep REALIGN_TO_TIP is gone");
      }
    }
  }

  /**
   * The bug polarity (proving the bound is what fixes it): the OLD live-tip {@code persist()}
   * checkpoints at 50, which on restart is AHEAD of the durable chain-store tip (30) → the deep
   * {@code REALIGN_TO_TIP} over the whole {@code (30, 50]} window that fired on every restart.
   */
  @Test
  void oldLiveTipPersistStillRealignsAcrossTheWholeWindow(@TempDir Path dir) throws Exception {
    Path overlayDir = dir.resolve("overlay");
    Path pointFile = dir.resolve("overlay-point");

    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(new RawUtxoStore.Entry(txId(0x01), 0, conwayTxOut(enterpriseAddr(1), 100)))
                    .iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(overlayDir, BPK)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(null, 0, base, overlay, GENESIS, MAX_HISTORY, FLUSH_EVERY, pointFile);
      applyChain(utxo);

      utxo.persist(); // OLD behaviour — checkpoint at the LIVE tip (50), ahead of the durable tip

      assertEquals(50, overlay.highestFlushedSlot(), "the old persist flushes all the way to 50");
      LedgerPoint chainStoreTip = at(30); // the durable chain-store tip a restart recovers
      Predicate<LedgerPoint> onChain = p -> p.equals(chainStoreTip);
      assertEquals(
          GenesisOverlayResume.Action.REALIGN_TO_TIP,
          // AD15: the realign needs PROOF of descent from the tip (here: the test built it).
          GenesisOverlayResume.decide(
              Optional.of(utxo.currentPoint()), Optional.of(chainStoreTip), onChain, false, true),
          "the ahead live-tip checkpoint REALIGN_TO_TIPs over the whole (30, 50] window — the bug"
              + " Option C removes by bounding the checkpoint to the durable tip");
      assertTrue(
          utxo.currentPoint().slot() > chainStoreTip.slot(),
          "the checkpoint sits ~k ahead of the durable chain-store tip");
    }
  }

  /**
   * The migration landmine: after an ahead-runs realign (the flushed frontier left AHEAD of the
   * applied point), a subsequent {@code FOLD_EVERY} fold fires at a slot BELOW that frontier. The
   * consistency guard must SKIP that below-frontier checkpoint so the on-disk pointFile stays
   * consistent (its slot == highestFlushedSlot) and a reopen RESUMEs at the frontier — NOT
   * self-heals to genesis (a full from-genesis rebuild). Without the guard the fold would write
   * pointFile=40 while the runs are flushed to 50, and {@code loadCheckpoint} would reject it and
   * reset the overlay to the base (genesis, slot 0).
   */
  @Test
  void belowFrontierFoldAfterAheadRealignKeepsTheCheckpointConsistent(@TempDir Path dir)
      throws Exception {
    Path overlayDir = dir.resolve("overlay");
    Path pointFile = dir.resolve("overlay-point");
    int maxHistory = 3; // small window so FOLD_EVERY fires readily
    int flushEvery = 1;

    try (RawUtxoStore base =
        RawUtxoStore.build(
            dir.resolve("base"),
            List.of(new RawUtxoStore.Entry(txId(0x01), 0, conwayTxOut(enterpriseAddr(1), 100)))
                .iterator())) {

      try (LsmUtxoStore overlay = LsmUtxoStore.create(overlayDir, BPK)) {
        SnapshotUtxoLsm utxo =
            new SnapshotUtxoLsm(null, 0, base, overlay, GENESIS, maxHistory, flushEvery, pointFile);
        // Apply 10..50 then persist() to the live tip 50 → the flushed frontier is 50 (consistent).
        applyChain(utxo);
        utxo.persist();
        assertEquals(50, overlay.highestFlushedSlot(), "the ahead frontier is at the live tip 50");

        // Realign the applied point DOWN to the durable tip 30 — the frontier is LEFT ahead at 50
        // (realign is pointer-only; no value-undo), so settledPoint(30) < highestFlushedSlot(50).
        assertTrue(utxo.realignTo(at(30)), "the ahead overlay rewinds its applied point to 30");

        // Re-follow blocks above 30 so a FOLD_EVERY fold fires at slot 40 — BELOW the frontier
        // (50).
        for (int i = 4; i <= 7; i++) {
          long slot = i * 10L;
          utxo.apply(
              at(slot), spendAndCreate(txId(0x200 + i), conwayTxOut(enterpriseAddr(i), 2000 + i)));
        }
        assertEquals(
            50,
            overlay.highestFlushedSlot(),
            "the below-frontier fold did NOT regress the durable frontier below 50");
      }

      // Reopen: the pointFile is still the consistent 50 (the guard skipped the inconsistent 40
      // write), so the overlay RESUMEs at 50 — it is NOT reset to genesis.
      try (LsmUtxoStore reopened = LsmUtxoStore.open(overlayDir, BPK)) {
        SnapshotUtxoLsm resumed =
            new SnapshotUtxoLsm(
                null, 0, base, reopened, GENESIS, maxHistory, flushEvery, pointFile);
        assertEquals(
            50,
            resumed.currentPoint().slot(),
            "the checkpoint stayed consistent — reopen RESUMEs at the frontier, NOT genesis (0)");
      }
    }
  }

  /**
   * Negative / no-op safety: with nothing durably settleable at or below the bound (a durable tip
   * below every applied block), {@code persistUpTo} leaves the overlay untouched — it never writes
   * a partial or ahead checkpoint.
   */
  @Test
  void persistUpToBelowEveryBlockIsANoOp(@TempDir Path dir) throws Exception {
    Path overlayDir = dir.resolve("overlay");
    Path pointFile = dir.resolve("overlay-point");

    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(new RawUtxoStore.Entry(txId(0x01), 0, conwayTxOut(enterpriseAddr(1), 100)))
                    .iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(overlayDir, BPK)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(null, 0, base, overlay, GENESIS, MAX_HISTORY, FLUSH_EVERY, pointFile);
      applyChain(utxo);

      utxo.persistUpTo(5); // below slot 10, the oldest applied block — nothing settleable

      assertEquals(
          -1, overlay.highestFlushedSlot(), "nothing was flushed — the checkpoint is untouched");
    }
  }
}
