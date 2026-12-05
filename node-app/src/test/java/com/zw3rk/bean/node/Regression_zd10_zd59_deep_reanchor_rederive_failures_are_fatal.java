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
 * ZD10 / ZD59 (node-b): a partial deep re-anchor re-derive is node-fatal (exit 70), the shortfall
 * check compares the block (hash) and not only the slot, and a fold from a base whose successors
 * were pruned fails loudly BEFORE anything is truncated. The fatal path is reached only from
 * {@link DeepReanchorRederive#rederiveIfBelowFrontier} (the trusted deep re-anchor below the
 * settled frontier), never from boot.
 */
final class Regression_zd10_zd59_deep_reanchor_rederive_failures_are_fatal {

  private static final byte[] ZERO32 = new byte[32];

  /** A sink that cannot fold anything and reports the base as its applied point. */
  private record Stuck(LedgerPoint at) implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint p, byte[] raw) {
      throw new IllegalStateException("cannot fold");
    }

    @Override
    public void rollbackTo(LedgerPoint p) {}

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.of(at);
    }
  }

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

  /** Two blocks 101, 102 whose first block's parent is {@code firstParent}. */
  private static ChainDb chain(Path dir, byte[] firstParent) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100);
    ChainDb.Block b1 = block(1, 101, firstParent);
    db.addBlock(b1);
    db.addBlock(block(2, 102, b1.hash()));
    return db;
  }

  private static LedgerPoint base() {
    byte[] h = new byte[32];
    h[0] = 0x5B;
    return new LedgerPoint(100, h);
  }

  /** Runs {@code body} with a recording halter armed; returns the recorded exit statuses. */
  private static List<Integer> withHalter(Runnable body) {
    List<Integer> halts = new ArrayList<>();
    NodeFatal.Halter previous = NodeFatal.arm(halts::add);
    try {
      body.run();
    } finally {
      NodeFatal.arm(previous);
    }
    return halts;
  }

  private static boolean rederive(Path dir, ChainDb db, BlockSink coreSink) throws Exception {
    LedgerPoint base = base();
    try (RawUtxoStore raw = RawUtxoStore.build(
                dir.resolve("base"), new ArrayList<RawUtxoStore.Entry>().iterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      SnapshotUtxoLsm live = new SnapshotUtxoLsm(null, 0, raw, overlay, base, 3, 1, null);
      MultiForkUtxo forks = new MultiForkUtxo(live.settledBacking(), "main");
      MultiForkUtxoSink sink = new MultiForkUtxoSink(forks, "main", live, base, 3, 1);
      DeepReanchorRederive guard =
          new DeepReanchorRederive(live, sink, sink::rollbackTo, coreSink, db, base);
      boolean[] result = new boolean[1];
      // frontierBefore far above the ancestor: the self-heal is triggered.
      List<Integer> halts =
          withHalter(
              () -> result[0] = guard.rederiveIfBelowFrontier(new LedgerPoint(101, ZERO32), 500));
      lastHalts = halts;
      return result[0];
    }
  }

  private static List<Integer> lastHalts = List.of();

  /** (-) A re-derive that stops short halts the node with exit 70 (and still reports no heal). */
  @Test
  void aPartialRefoldIsNodeFatal(@TempDir Path dir) throws Exception {
    try (ChainDb db = chain(dir, base().hash())) {
      boolean healed = rederive(dir, db, new Stuck(base()));

      assertFalse(healed);
      assertEquals(List.of(NodeFatal.EXIT_CODE), lastHalts, "exit 70");
    }
  }

  /** (-) ZD59: the blocks above the base were pruned: fatal, before the runs are truncated. */
  @Test
  void aFoldFromABaseWhoseSuccessorsWerePrunedIsNodeFatal(@TempDir Path dir) throws Exception {
    byte[] someOtherParent = new byte[32];
    someOtherParent[0] = 0x7E; // the oldest retained block's parent is not the base
    try (ChainDb db = chain(dir, someOtherParent)) {
      boolean healed = rederive(dir, db, new Stuck(base()));

      assertFalse(healed);
      assertEquals(List.of(NodeFatal.EXIT_CODE), lastHalts);
      assertTrue(DeepReanchorRederive.baseGap(db, base()).isPresent());
    }
  }

  /** (+) A contiguous store has no gap, and a complete fold does not halt. */
  @Test
  void aContiguousStoreHasNoGapAndACompleteFoldDoesNotHalt(@TempDir Path dir) throws Exception {
    try (ChainDb db = chain(dir, base().hash())) {
      assertEquals(Optional.empty(), DeepReanchorRederive.baseGap(db, base()));
      LedgerPoint tip = new LedgerPoint(102, db.tip().orElseThrow().hash());

      boolean healed = rederive(dir, db, new AppliedAt(tip));

      assertTrue(healed);
      assertEquals(List.of(), lastHalts, "a normal re-derive never halts");
    }
  }

  /** (-) Same slot, different block: not complete. (+) same slot and block: complete. */
  @Test
  void theShortfallCheckComparesTheBlockNotOnlyTheSlot(@TempDir Path dir) {
    try (ChainDb db = chain(dir, base().hash())) {
      byte[] wrong = db.tip().orElseThrow().hash().clone();
      wrong[0] ^= 0x01;
      assertTrue(
          DeepReanchorRederive.foldShortfall(new AppliedAt(new LedgerPoint(102, wrong)), db)
              .isPresent());
      assertEquals(
          Optional.empty(),
          DeepReanchorRederive.foldShortfall(
              new AppliedAt(new LedgerPoint(102, db.tip().orElseThrow().hash())), db));
    }
  }
}
