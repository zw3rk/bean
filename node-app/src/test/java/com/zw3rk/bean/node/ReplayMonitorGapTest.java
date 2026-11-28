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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.sync.SyncTimers;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * R6/F3: the boot replay must not fold ahead of the single-peer header monitor's seed. The monitor
 * is seeded at the snapshot (P) but the replay folds from the resumed overlay (C) — on a
 * TRUST/relay resume C is past P, the (P, C] headers never reach the monitor, and {@code
 * nextEpochNonceFrozen()} is then confidently wrong (a wrong-η enforce wedge or a wrong {@code
 * --next}). The boot refuses exactly when the gap is provable (a virgin monitor + an overlay past
 * the snapshot point), and the aligned replay still wires every replayed header into the monitor
 * ({@link NonceFoldSink}).
 *
 * <p>Epochs of 10 slots: three linked blocks at slots 5/15/25, the snapshot at the first, so a
 * resume at the second straddles the epoch boundary the same way a mainnet TRUST resume does.
 */
final class ReplayMonitorGapTest {

  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);
  private static final byte[] BASE_PARENT = filled(32, 0xB0);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A bare Conway header (the block's first item) with the given slot, VRF byte and prev-hash:
   * {@code [header_body, body_signature]} with the 10-field Praos body, like the RT3 fixture.
   */
  private static byte[] bareHeader(long blockNo, long slot, byte[] prevHash, int vrfByte) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo) // 0 block_number
        .writeUInt(slot) // 1 slot
        .writeBytes(prevHash) // 2 prev_hash
        .writeBytes(filled(32, 0xAB)) // 3 issuer cold vkey
        .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(filled(64, vrfByte & 0xFF))
        .writeBytes(filled(80, 0x44)) // 5 vrf_cert [output, proof]
        .writeUInt(4) // 6 block_body_size
        .writeBytes(filled(32, 0x55)) // 7 block_body_hash
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x66))
        .writeUInt(0) // 8 operational_cert
        .writeUInt(0)
        .writeBytes(filled(64, 0x77))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0) // 9 [protocol_version]
        .writeBytes(filled(448, 0x88)) // body_signature (KES)
        .toByteArray();
  }

  /** The era-tagged header as the chain store holds it (the verbatim ns8). */
  private static byte[] storedHeader(byte[] bare) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeEncoded(bare)
        .toByteArray();
  }

  /** A full block shell around a bare header (empty body — the replay folds headers only here). */
  private static byte[] blockShell(byte[] bare) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(bare)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeNull()
        .toByteArray();
  }

  private static PraosNonces seed() {
    return new PraosNonces(
        new Nonce(filled(32, 0x0E)),
        new Nonce(filled(32, 0x02)),
        new Nonce(filled(32, 0x02)),
        new Nonce(filled(32, 0x04)),
        new Nonce(filled(32, 0x05)));
  }

  private static HeaderMonitor monitor() {
    return new HeaderMonitor(
        seed(), 0L, TEN_SLOT_EPOCHS, new PoolDistribution(List.of(), 0), Map.of(),
        Ratio.of(1, 20), 2L, 129_600, 62);
  }

  /**
   * Minimal snapshot bytes whose {@link
   * com.zw3rk.bean.ledger.conway.SnapshotLoader#loadChainPoint} reads {@code (slot, hash)}: {@code
   * [version, [ledgerState, [tip, chainDep]]]} with a skippable ledger placeholder. Every other
   * loader is never touched by the gap guard.
   */
  private static byte[] snapshotBytes(long slot, byte[] hash, long blockNo) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1) // snapshot encoding version
        .writeArrayHeader(2)
        .writeNull() // ledgerState placeholder (skipped)
        .writeArrayHeader(2) // headerState = [tip, chainDep]
        .writeArrayHeader(1) // WithOrigin At
        .writeArrayHeader(2)
        .writeUInt(6) // Conway era index
        .writeArrayHeader(3)
        .writeUInt(slot)
        .writeBytes(hash)
        .writeUInt(blockNo)
        .writeNull() // chainDep placeholder
        .toByteArray();
  }

  /** The overlay resumed at {@code point} (every other seam is unsupported in this test). */
  private static LiveUtxo overlayAt(LedgerPoint point) {
    return new LiveUtxo() {
      @Override
      public Map<Transaction.Input, UtxoEntry> liveView() {
        throw new UnsupportedOperationException();
      }

      @Override
      public void forEachLiveOutput(LiveOutputVisitor visitor) {
        throw new UnsupportedOperationException();
      }

      @Override
      public LedgerPoint currentPoint() {
        return point;
      }

      @Override
      public void attachBaseStore(RawUtxoStore base) {
        throw new UnsupportedOperationException();
      }

      @Override
      public void persist() {
        throw new UnsupportedOperationException();
      }

      @Override
      public void reset(LedgerPoint base) {
        throw new UnsupportedOperationException();
      }

      @Override
      public void applyBlock(LedgerPoint appliedAt, byte[] rawBlock) {
        throw new UnsupportedOperationException();
      }

      @Override
      public void rollbackTo(LedgerPoint rollbackPoint) {
        throw new UnsupportedOperationException();
      }

      @Override
      public byte[] byTxIn(byte[] txInSetCbor) {
        throw new UnsupportedOperationException();
      }

      @Override
      public byte[] byAddress(byte[] addressSetCbor) {
        throw new UnsupportedOperationException();
      }
    };
  }

  /** A sink that records every applied point (the ledger side needs no semantics here). */
  private static final class RecordingSink implements BlockSink {
    final List<LedgerPoint> applied = new ArrayList<>();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applied.add(point);
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      throw new UnsupportedOperationException();
    }
  }

  /** Three linked blocks at slots 5/15/25 in a k=1 store; returns their header hashes. */
  private static byte[][] chain(ChainDb db) {
    byte[][] hashes = new byte[3][];
    byte[] prev = BASE_PARENT;
    long[] slots = {5, 15, 25};
    for (int i = 0; i < slots.length; i++) {
      byte[] bare = bareHeader(i, slots[i], prev, 0x30 + i);
      byte[] ns8 = storedHeader(bare);
      BlockHeader h = BlockHeader.decode(ns8);
      assertTrue(
          db.addBlock(
              new ChainDb.Block(i, slots[i], h.headerHash(), prev, ns8, blockShell(bare))),
          "block " + i + " appended");
      hashes[i] = h.headerHash();
      prev = hashes[i];
    }
    db.awaitSettled();
    return hashes;
  }

  @Test
  void virginMonitorResumedAheadRefuses(@TempDir Path dir) {
    // The (P, C] gap: the snapshot (and the monitor's seed) is block 0 at slot 5, the overlay
    // resumed at block 1 at slot 15. The replay would fold 25+ into a monitor that never saw
    // block 1 — η confidently wrong — so the boot must refuse instead.
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1)) {
      byte[][] h = chain(db);
      LedgerPoint resumed = new LedgerPoint(15, h[1]);
      byte[] snapshotStateBytes = snapshotBytes(5, h[0], 0);
      HeaderMonitor virgin = monitor();
      RecordingSink core = new RecordingSink();
      RecordingSink replay = new RecordingSink();

      IllegalStateException refused =
          assertThrows(
              IllegalStateException.class,
              () ->
                  SnapshotBoot.replaySettledChainIntoCoreSink(
                      snapshotStateBytes,
                      core,
                      overlayAt(resumed),
                      db,
                      replay,
                      virgin,
                      SyncTimers.OFF),
              "a virgin monitor replaying from past the snapshot must refuse");
      assertTrue(
          refused.getMessage().contains("header monitor"),
          "the refusal names the monitor/seed gap: " + refused.getMessage());
      assertTrue(replay.applied.isEmpty(), "nothing folds after the refusal");
    }
  }

  @Test
  void alignedReplayWiresEveryHeaderIntoTheMonitor(@TempDir Path dir) {
    // The fresh-boot path: the overlay sits exactly at the snapshot, so the replay folds blocks
    // 1..2 through the NonceFoldSink into BOTH the ledger sink and the virgin monitor.
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1)) {
      byte[][] h = chain(db);
      LedgerPoint snap = new LedgerPoint(5, h[0]);
      byte[] snapshotStateBytes = snapshotBytes(5, h[0], 0);
      HeaderMonitor virgin = monitor();
      byte[] evolvingBefore = virgin.nonces().evolving().value().clone();
      RecordingSink core = new RecordingSink();
      RecordingSink replay = new RecordingSink();

      assertDoesNotThrow(
          () ->
              SnapshotBoot.replaySettledChainIntoCoreSink(
                  snapshotStateBytes, core, overlayAt(snap), db, replay, virgin, SyncTimers.OFF),
          "the aligned replay must run");

      assertEquals(
          List.of(new LedgerPoint(15, h[1]), new LedgerPoint(25, h[2])),
          replay.applied,
          "the ledger sink folds every block above the snapshot");
      assertTrue(virgin.hasFolded(), "the replay folded headers into the monitor");
      assertTrue(
          !Arrays.equals(evolvingBefore, virgin.nonces().evolving().value()),
          "the monitor's evolving nonce witnessed the replayed headers");
    }
  }

  @Test
  void preFoldedMonitorResumedAheadProceeds(@TempDir Path dir) {
    // The virgin qualifier: a monitor that already folded (whatever fed it owns the (P, C]
    // accounting) is not refused — the replay proceeds and the idempotency guard skips the
    // already-folded header instead of double-counting its contribution.
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1)) {
      byte[][] h = chain(db);
      LedgerPoint resumed = new LedgerPoint(15, h[1]);
      byte[] snapshotStateBytes = snapshotBytes(5, h[0], 0);
      HeaderMonitor preFolded = monitor();
      // The monitor already folded block 1 (slot 15) through another path, so whatever fed it owns
      // the (P, C] accounting: the boot must not refuse.
      preFolded.foldReplayedHeader(BlockHeader.decodeConway(bareHeader(1, 15, h[0], 0x31)));
      assertTrue(preFolded.hasFolded(), "precondition: the monitor is non-virgin");
      RecordingSink core = new RecordingSink();
      RecordingSink replay = new RecordingSink();

      assertDoesNotThrow(
          () ->
              SnapshotBoot.replaySettledChainIntoCoreSink(
                  snapshotStateBytes,
                  core,
                  overlayAt(resumed),
                  db,
                  replay,
                  preFolded,
                  SyncTimers.OFF),
          "a non-virgin monitor owns its range: no refusal");
      assertEquals(
          List.of(new LedgerPoint(25, h[2])),
          replay.applied,
          "the replay still folds every block strictly above the resume point");
    }
  }
}
