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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD10 review (node-b): the deep re-anchor re-derive holds the adoption lock from its replay to
 * its shortfall check, so a locally forged block that {@code ForgeLoop} links into the chain store
 * (outside the lock) cannot make a correct UTxO look short of the tip and halt the node.
 */
final class Regression_zd10_rederive_holds_the_adoption_lock {

  private static final byte[] ZERO32 = new byte[32];

  /** A core sink that records whether the adoption lock is held at each of its calls. */
  private static final class Probe implements BlockSink {
    final AtomicBoolean heldAtApplied = new AtomicBoolean();
    final AtomicBoolean heldAtApply = new AtomicBoolean();
    AdoptionSinkCoordinator coordinator;
    LedgerPoint tip;
    /** Run once, on the first appliedPoint call: a forge appending to the chain store. */
    Runnable onFirstApplied;

    @Override
    public void applyBlock(LedgerPoint p, byte[] raw) {
      if (coordinator.isOrderingHeldByCurrentThread()) {
        heldAtApply.set(true);
      }
    }

    @Override
    public void rollbackTo(LedgerPoint p) {}

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      if (onFirstApplied != null) {
        Runnable r = onFirstApplied;
        onFirstApplied = null;
        r.run();
      }
      heldAtApplied.set(coordinator.isOrderingHeldByCurrentThread());
      return Optional.of(tip);
    }
  }

  private static ChainDb.Block block(long blockNo, long slot, byte[] prev) {
    byte[] ns8 = FollowRegressionSupport.hdr(blockNo, slot, prev, (int) blockNo);
    return new ChainDb.Block(
        blockNo,
        slot,
        FollowRegressionSupport.hashOf(ns8),
        prev,
        ns8,
        new byte[] {(byte) blockNo});
  }

  private static LedgerPoint base() {
    byte[] h = new byte[32];
    h[0] = 0x5B;
    return new LedgerPoint(100, h);
  }

  private static Probe run(Path dir, boolean withCoordinator) throws Exception {
    return run(dir, withCoordinator, false);
  }

  /** @param forgeDuringReplay append a block to the chain store at the first appliedPoint read */
  private static Probe run(Path dir, boolean withCoordinator, boolean forgeDuringReplay)
      throws Exception {
    LedgerPoint base = base();
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100);
        RawUtxoStore raw =
            RawUtxoStore.build(
                dir.resolve("base"), new ArrayList<RawUtxoStore.Entry>().iterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      ChainDb.Block b1 = block(1, 101, base.hash());
      db.addBlock(b1);
      ChainDb.Block b2 = block(2, 102, b1.hash());
      db.addBlock(b2);
      Probe probe = new Probe();
      probe.tip = new LedgerPoint(102, b2.hash());
      if (forgeDuringReplay) {
        probe.onFirstApplied =
            () -> db.addBlock(block(3, 103, b2.hash()));
      }
      AdoptionSinkCoordinator coordinator = new AdoptionSinkCoordinator(probe);
      probe.coordinator = coordinator;
      SnapshotUtxoLsm live = new SnapshotUtxoLsm(null, 0, raw, overlay, base, 3, 1, null);
      MultiForkUtxo forks = new MultiForkUtxo(live.settledBacking(), "main");
      MultiForkUtxoSink sink = new MultiForkUtxoSink(forks, "main", live, base, 3, 1);
      DeepReanchorRederive guard =
          new DeepReanchorRederive(
              live, sink, sink::rollbackTo, probe, db, base, withCoordinator ? coordinator : null);
      NodeFatal.Halter previous = NodeFatal.arm(status -> {});
      try {
        assertTrue(guard.rederiveIfBelowFrontier(new LedgerPoint(101, ZERO32), 500));
      } finally {
        NodeFatal.arm(previous);
      }
      assertEquals(0, coordinator.orderingHoldCount(), "the lock is released afterwards");
      return probe;
    }
  }

  /** (+) With the coordinator the rebuild feed and the shortfall read run under the lock. */
  @Test
  void theReplayAndTheShortfallCheckRunUnderTheAdoptionLock(@TempDir Path dir) throws Exception {
    Probe probe = run(dir, true);
    assertTrue(probe.heldAtApplied.get(), "appliedPoint (the shortfall read) under the lock");
    assertTrue(probe.heldAtApply.get(), "the rebuild's feed under the lock");
  }

  /** (-) Without a coordinator nothing is locked (fails if the lock were taken unconditionally). */
  @Test
  void withoutACoordinatorNoLockIsTaken(@TempDir Path dir) throws Exception {
    Probe probe = run(dir, false);
    assertEquals(false, probe.heldAtApplied.get());
  }

  /**
   * (+) A block ForgeLoop appends after the rebuild's target was read (the lock does not stop it)
   * is a canonical extension, not a shortfall: the re-derive still succeeds and is not fatal.
   */
  @Test
  void aForgeAppendedAfterTheTargetWasReadIsNotAShortfall(@TempDir Path dir) throws Exception {
    Probe probe = run(dir, true, true);
    assertTrue(probe.heldAtApplied.get());
  }
}
