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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.mux.NodeFatal;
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
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Boot-replay ordering (live 2026-12-01 review B1/H2): the fast-restart replay holds the adoption
 * ordering lock across the repair and the window walk, so a forge that ProductionStage already
 * started cannot interleave a second jump between the rollback and the window fold. And a repaired
 * walk that stops below its pre-repair point fails closed ({@link NodeFatal}) instead of serving a
 * silently wrong ledger.
 *
 * <p>Shape: three linked blocks at slots 5/15/25 on disk, the overlay resumed at slot 5, the live
 * sink jumped to the tip (slot 25) before the replay — the same jumped-sink shape as {@link
 * Regression_restart_wedge_ancestor_handle}, but with a recording probe sink instead of the real
 * ledger.
 */
final class Regression_boot_replay_lock_and_shortfall {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] bareHeader(long blockNo, long slot, byte[] prevHash, int vrfByte) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeBytes(prevHash)
        .writeBytes(filled(32, 0xAB))
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, vrfByte & 0xFF))
        .writeBytes(filled(80, 0x44))
        .writeUInt(4)
        .writeBytes(filled(32, 0x55))
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x66))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x77))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x88))
        .toByteArray();
  }

  private static byte[] blockShell(byte[] bare) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(bare)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeNull()
        .toByteArray();
  }

  /** A probe sink: records lock-held at every call, tracks its point, throws on demand. */
  private static final class Probe implements BlockSink {
    AdoptionSinkCoordinator coordinator;
    final AtomicBoolean heldAtApply = new AtomicBoolean();
    final AtomicBoolean heldAtRollback = new AtomicBoolean();
    final AtomicBoolean heldAtApplied = new AtomicBoolean();
    final AtomicInteger applies = new AtomicInteger();
    final AtomicReference<LedgerPoint> current = new AtomicReference<>();
    /** Throw on this 1-based applyBlock call (<= 0 disables). */
    int throwOnApply = -1;

    private void note(AtomicBoolean flag) {
      if (coordinator != null && coordinator.isOrderingHeldByCurrentThread()) {
        flag.set(true);
      }
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      note(heldAtApply);
      if (applies.incrementAndGet() == throwOnApply) {
        throw new RuntimeException("probe apply failure at " + point.slot());
      }
      current.set(point);
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      note(heldAtRollback);
      current.set(point);
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      note(heldAtApplied);
      return Optional.ofNullable(current.get());
    }
  }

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

  private static byte[] snapshotBytes(long slot, byte[] hash, long blockNo) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeArrayHeader(2)
        .writeNull()
        .writeArrayHeader(2)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeUInt(6)
        .writeArrayHeader(3)
        .writeUInt(slot)
        .writeBytes(hash)
        .writeUInt(blockNo)
        .writeNull()
        .toByteArray();
  }

  private record Built(byte[][] hashes) {}

  private static Built chain(ChainDb db) {
    byte[][] hashes = new byte[3][];
    byte[] prev = filled(32, 0xB0);
    long[] slots = {5, 15, 25};
    for (int i = 0; i < 3; i++) {
      byte[] bare = bareHeader(i, slots[i], prev, 0x30 + i);
      BlockHeader h = BlockHeader.decode(stored(bare));
      ChainDb.Block block =
          new ChainDb.Block(i, slots[i], h.headerHash(), prev, stored(bare), blockShell(bare));
      assertTrue(db.addBlock(block), "block " + i + " appended");
      hashes[i] = h.headerHash();
      prev = hashes[i];
    }
    db.awaitSettled();
    return new Built(hashes);
  }

  private static byte[] stored(byte[] bare) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeEncoded(bare)
        .toByteArray();
  }

  // ── (+) the whole repair + walk runs under the adoption ordering lock ───────────────────────

  @Test
  void theRepairAndTheWalkRunUnderTheAdoptionLock(@TempDir Path dir) throws Exception {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      byte[][] h = chain(db).hashes();
      LedgerPoint resume = new LedgerPoint(5, h[0]);
      LedgerPoint tip = new LedgerPoint(25, h[2]);
      Probe probe = new Probe();
      probe.current.set(tip); // the pre-replay forge jumped the sink to the tip
      AdoptionSinkCoordinator coordinator = new AdoptionSinkCoordinator(probe);
      probe.coordinator = coordinator;
      SnapshotBoot.replaySettledChainIntoCoreSink(
          snapshotBytes(5, h[0], 0),
          new Probe(), // settledReplayCoreSink: unused on this path shape
          overlayAt(resume),
          db,
          probe,
          null,
          SyncTimers.OFF,
          coordinator);

      assertTrue(probe.heldAtRollback.get(), "the repair rollback under the lock");
      assertTrue(probe.heldAtApply.get(), "the window fold under the lock");
      assertTrue(probe.heldAtApplied.get(), "the applied-point reads under the lock");
      assertEquals(
          0, coordinator.orderingHoldCount(), "the lock is released when the replay returns");
      assertEquals(tip, probe.current.get(), "the sink ends at the tip");
    }
  }

  // ── (−) without a coordinator nothing is locked ──────────────────────────────────────────────

  @Test
  void withoutACoordinatorNoLockIsTaken(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      byte[][] h = chain(db).hashes();
      LedgerPoint resume = new LedgerPoint(5, h[0]);
      Probe probe = new Probe();
      probe.current.set(new LedgerPoint(25, h[2]));
      SnapshotBoot.replaySettledChainIntoCoreSink(
          snapshotBytes(5, h[0], 0),
          new Probe(),
          overlayAt(resume),
          db,
          probe,
          null,
          SyncTimers.OFF,
          null);

      assertFalse(
          probe.heldAtApply.get() || probe.heldAtRollback.get() || probe.heldAtApplied.get(),
          "no coordinator, no lock");
      assertEquals(2, probe.applies.get(), "both window blocks still fold");
    }
  }

  // ── (+) a repaired walk that stops below its pre-repair point fails closed ──────────────────

  @Test
  void aRepairedWalkThatStopsShortFailsClosed(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      byte[][] h = chain(db).hashes();
      LedgerPoint resume = new LedgerPoint(5, h[0]);
      LedgerPoint tip = new LedgerPoint(25, h[2]);
      Probe probe = new Probe();
      probe.current.set(tip);
      probe.throwOnApply = 2; // fold slot 15, then fail on slot 25: sink stuck below the tip
      List<String> halts = new ArrayList<>();
      NodeFatal.Halter previous = NodeFatal.arm(status -> halts.add("halt"));
      try {
        SnapshotBoot.replaySettledChainIntoCoreSink(
            snapshotBytes(5, h[0], 0),
            new Probe(),
            overlayAt(resume),
            db,
            probe,
            null,
            SyncTimers.OFF,
            null);
      } finally {
        NodeFatal.arm(previous);
      }
      assertEquals(
          new LedgerPoint(15, h[1]), probe.current.get(), "the walk stopped after one block");
      assertEquals(1, halts.size(), "the shortfall fails closed instead of serving a short UTxO");
    }
  }

  // ── (+) the serial driver fails closed the same way ───────────────────────────────────────

  @Test
  void theSerialDriverFailsClosedOnARepairedShortfall(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      byte[][] h = chain(db).hashes();
      LedgerPoint resume = new LedgerPoint(5, h[0]);
      LedgerPoint tip = new LedgerPoint(25, h[2]);
      Probe probe = new Probe();
      probe.current.set(tip);
      probe.throwOnApply = 2;
      List<String> halts = new ArrayList<>();
      NodeFatal.Halter previous = NodeFatal.arm(status -> halts.add("halt"));
      try {
        SettledSinkReplay.rebuild(db, probe, resume);
      } finally {
        NodeFatal.arm(previous);
      }
      assertEquals(
          new LedgerPoint(15, h[1]), probe.current.get(), "the walk stopped after one block");
      assertEquals(1, halts.size(), "the serial driver fails closed too");
    }
  }

  // ── (regression) an unrepaired walk that stops keeps its graceful degradation ───────────────

  @Test
  void anUnrepairedWalkThatStopsDoesNotFailClosed(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      byte[][] h = chain(db).hashes();
      LedgerPoint resume = new LedgerPoint(5, h[0]);
      Probe probe = new Probe();
      probe.current.set(resume); // no jump: nothing to repair
      probe.throwOnApply = 1; // the first window block fails
      List<String> halts = new ArrayList<>();
      NodeFatal.Halter previous = NodeFatal.arm(status -> halts.add("halt"));
      try {
        SnapshotBoot.replaySettledChainIntoCoreSink(
            snapshotBytes(5, h[0], 0),
            new Probe(),
            overlayAt(resume),
            db,
            probe,
            null,
            SyncTimers.OFF,
            null);
      } finally {
        NodeFatal.arm(previous);
      }
      assertTrue(halts.isEmpty(), "no repair, nothing made worse: the follow resumes forward");
    }
  }
}
