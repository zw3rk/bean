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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD59 review (node-b): the genesis-base path of {@link DeepReanchorRederive#baseGap} (the
 * darwin-2 Leios producer folds from {@code LedgerPoint.GENESIS}): a store that still holds block 0
 * has no gap and a healthy re-derive does not halt; a front-pruned store is a gap and halts.
 */
final class Regression_zd59_genesis_base_gap {

  private static final LedgerPoint GENESIS = new LedgerPoint(0L, new byte[32]);

  private record AppliedAt(LedgerPoint at) implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint p, byte[] raw) {}

    @Override
    public void rollbackTo(LedgerPoint p) {}

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.of(at);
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

  /** Blocks {@code first}..{@code first+1}; block 0 has no parent. */
  private static ChainDb chain(Path dir, long first) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100);
    ChainDb.Block b1 = block(first, 10 + first, first == 0 ? new byte[0] : new byte[32]);
    db.addBlock(b1);
    db.addBlock(block(first + 1, 11 + first, b1.hash()));
    return db;
  }

  /** (+) The store holds block 0: no gap from the genesis base. */
  @Test
  void aGenesisHoldingStoreHasNoGap(@TempDir Path dir) {
    try (ChainDb db = chain(dir, 0)) {
      assertTrue(db.holdsGenesis());
      assertEquals(Optional.empty(), DeepReanchorRederive.baseGap(db, GENESIS));
    }
  }

  /** (-) A front-pruned store (first block 5) cannot fold from genesis: a gap. */
  @Test
  void aFrontPrunedStoreIsAGapFromTheGenesisBase(@TempDir Path dir) {
    try (ChainDb db = chain(dir, 5)) {
      assertFalse(db.holdsGenesis());
      assertTrue(DeepReanchorRederive.baseGap(db, GENESIS).isPresent());
    }
  }

  /** (+) End to end from the genesis base: a complete fold on an intact store does not halt. */
  @Test
  void aHealthyGenesisBaseRederiveDoesNotHalt(@TempDir Path dir) throws Exception {
    try (ChainDb db = chain(dir, 0)) {
      assertEquals(List.of(), rederive(dir, db), "no halt");
    }
  }

  /** (-) End to end from the genesis base on a front-pruned store: node-fatal before truncation. */
  @Test
  void aPrunedGenesisBaseRederiveHalts(@TempDir Path dir) throws Exception {
    try (ChainDb db = chain(dir, 5)) {
      assertEquals(List.of(NodeFatal.EXIT_CODE), rederive(dir, db));
    }
  }

  private static List<Integer> rederive(Path dir, ChainDb db) throws Exception {
    try (RawUtxoStore raw =
            RawUtxoStore.build(
                dir.resolve("base"), new ArrayList<RawUtxoStore.Entry>().iterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      SnapshotUtxoLsm live = new SnapshotUtxoLsm(null, 0, raw, overlay, GENESIS, 3, 1, null);
      MultiForkUtxo forks = new MultiForkUtxo(live.settledBacking(), "main");
      MultiForkUtxoSink sink = new MultiForkUtxoSink(forks, "main", live, GENESIS, 3, 1);
      var t = db.tip().orElseThrow();
      LedgerPoint tip = new LedgerPoint(t.slotNo(), t.hash());
      DeepReanchorRederive guard =
          new DeepReanchorRederive(live, sink, sink::rollbackTo, new AppliedAt(tip), db, GENESIS);
      List<Integer> halts = new ArrayList<>();
      NodeFatal.Halter previous = NodeFatal.arm(halts::add);
      try {
        guard.rederiveIfBelowFrontier(new LedgerPoint(1, new byte[32]), 500);
      } finally {
        NodeFatal.arm(previous);
      }
      return halts;
    }
  }
}
