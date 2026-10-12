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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.ReorgCoordinator;
import com.zw3rk.bean.node.SettledCatchUpWiring;
import com.zw3rk.bean.node.sync.FastSyncTestSupport.RecordingSink;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * FS-J1: the stage judges a chunk in legs of one epoch. The blocks past an epoch boundary are
 * judged only after the blocks before them are stored and folded, against the real state after the
 * boundary; a block is never stored before it is judged, and judged blocks equal stored blocks
 * (plan review R3).
 */
final class Regression_fs_j1_settled_catch_up_judges_in_epoch_legs {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0xA0);
  private static final byte[] SNAPSHOT_HASH = SyntheticConwayChain.filled(32, 0xB0);
  private static final Point SNAPSHOT = Point.at(100, SNAPSHOT_HASH);

  private static List<byte[]> blocks(int n) {
    List<byte[]> out = new ArrayList<>();
    byte[] prev = SNAPSHOT_HASH;
    for (int i = 0; i < n; i++) {
      byte[] b = SyntheticConwayChain.block(i + 1, 101 + i, prev, 0x30 + i, ISSUER, 3);
      out.add(b);
      prev = SyntheticConwayChain.hashOf(b);
    }
    return out;
  }

  private static SettledCatchUpStore store(
      ChainDb db, RecordingSink sink, SettledCatchUpStore.LedgerJudge judge) {
    return new SettledCatchUpStore(
        db,
        SNAPSHOT,
        new SettledCatchUpStore.Checks(null, null, judge, SettledCatchUpWiring.applier(db, sink)),
        p -> true,
        () -> null,
        () -> {});
  }

  /** A judge that cuts every chunk after {@code leg} blocks and records what it saw. */
  private record Legs(int leg, List<Integer> sizes, List<Integer> foldedAtJudge, RecordingSink sink)
      implements SettledCatchUpStore.LedgerJudge {
    @Override
    public int judgeablePrefix(List<ReorgCoordinator.ForkBlock> chunk) {
      return Math.min(leg, chunk.size());
    }

    @Override
    public void judge(List<ReorgCoordinator.ForkBlock> batch) {
      sizes.add(batch.size());
      foldedAtJudge.add(sink.applied.size());
    }
  }

  @Test
  void aChunkThatCrossesABoundaryIsJudgedLegByLegAfterTheEarlierLegIsFolded(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain")), 2160)) {
      RecordingSink sink = new RecordingSink();
      Legs judge = new Legs(2, new ArrayList<>(), new ArrayList<>(), sink);
      SettledCatchUpStore s = store(db, sink, judge);
      s.applyAndStore(blocks(5));
      assertEquals(List.of(2, 2, 1), judge.sizes(), "each leg is judged on its own");
      assertEquals(
          List.of(0, 2, 4),
          judge.foldedAtJudge(),
          "a leg is judged only after every block before it is stored and folded");
      assertEquals(5, s.storedBlocks());
      assertEquals(5, s.judgedBlocks(), "judged blocks equal stored blocks");
    }
  }

  @Test
  void aRefusalInTheSecondLegKeepsTheFirstLegAndStoresNothingPastIt(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain")), 2160)) {
      RecordingSink sink = new RecordingSink();
      List<Integer> calls = new ArrayList<>();
      SettledCatchUpStore.LedgerJudge judge =
          new SettledCatchUpStore.LedgerJudge() {
            @Override
            public int judgeablePrefix(List<ReorgCoordinator.ForkBlock> chunk) {
              return Math.min(3, chunk.size());
            }

            @Override
            public void judge(List<ReorgCoordinator.ForkBlock> batch) {
              calls.add(batch.size());
              if (calls.size() == 2) {
                throw new SettledCatchUpStore.Refusal(
                    SettledCatchUpMetrics.Reason.LEDGER_REFUSED, "divergence past the boundary");
              }
            }
          };
      SettledCatchUpStore s = store(db, sink, judge);
      SettledCatchUpStore.Refusal r =
          assertThrows(SettledCatchUpStore.Refusal.class, () -> s.applyAndStore(blocks(5)));
      assertEquals(SettledCatchUpMetrics.Reason.LEDGER_REFUSED, r.reason());
      assertEquals(3, s.storedBlocks(), "the judged leg is kept; the refused leg is not stored");
      assertEquals(3, sink.applied.size());
      assertEquals(3, s.judgedBlocks());
      assertTrue(s.ledgerRefusals() >= 1);
    }
  }

  @Test
  void aJudgeWithoutALegBoundaryStillSeesTheWholeChunkBeforeAnythingIsStored(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain")), 2160)) {
      RecordingSink sink = new RecordingSink();
      List<Integer> sizes = new ArrayList<>();
      List<Integer> folded = new ArrayList<>();
      SettledCatchUpStore s =
          store(
              db,
              sink,
              batch -> {
                sizes.add(batch.size());
                folded.add(sink.applied.size());
              });
      s.applyAndStore(blocks(4));
      assertEquals(List.of(4), sizes);
      assertEquals(List.of(0), folded);
    }
  }
}
