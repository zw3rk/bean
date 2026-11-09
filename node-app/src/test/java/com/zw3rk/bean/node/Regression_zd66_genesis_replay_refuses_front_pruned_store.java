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

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD66: a RESET_TO_GENESIS repair replays the local store onto the all-zero genesis UTxO seed. On
 * a retention-pruned store (oldest retained block is not block 0) the suffix used to be folded
 * onto the empty seed (every retained slot is "above" slot 0), serving a corrupt UTxO. Both replay
 * drivers now refuse, like the CertState replay (STO25-1) and the eta checkpointer do.
 */
final class Regression_zd66_genesis_replay_refuses_front_pruned_store {

  private static final LedgerPoint GENESIS = new LedgerPoint(0L, new byte[32]);

  private static final class RecordingSink implements BlockSink {
    final List<Long> applied = new ArrayList<>();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applied.add(point.slot());
    }

    @Override
    public void rollbackTo(LedgerPoint point) {}

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return applied.isEmpty()
          ? Optional.empty()
          : Optional.of(new LedgerPoint(applied.get(applied.size() - 1), new byte[32]));
    }
  }

  private static byte[] hashOf(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) (n + 1);
    return h;
  }

  /** A linked store of {@code count} blocks whose first block number is {@code firstNo}. */
  private static ChainDb store(Path dir, int firstNo, int count) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    for (int i = 0; i < count; i++) {
      int n = firstNo + i;
      byte[] prev = i == 0 ? new byte[0] : hashOf(n - 1);
      db.addBlock(
          new ChainDb.Block(n, 100L + n, hashOf(n), prev, new byte[] {(byte) n}, new byte[] {1}));
    }
    return db;
  }

  @Test
  void serialReplayFoldsAStoreRootedAtGenesis(@TempDir Path dir) {
    try (ChainDb db = store(dir, 0, 3)) {
      RecordingSink sink = new RecordingSink();
      assertEquals(3L, SettledSinkReplay.rebuild(db, sink, GENESIS));
      assertEquals(List.of(100L, 101L, 102L), sink.applied);
    }
  }

  @Test
  void parallelReplayFoldsAStoreRootedAtGenesis(@TempDir Path dir) {
    try (ChainDb db = store(dir, 0, 3)) {
      RecordingSink sink = new RecordingSink();
      assertEquals(3L, ParallelSettledReplay.rebuild(db, sink, GENESIS));
      assertEquals(List.of(100L, 101L, 102L), sink.applied);
    }
  }

  @Test
  void serialReplayRefusesAFrontPrunedStoreOntoTheGenesisSeed(@TempDir Path dir) {
    try (ChainDb db = store(dir, 50, 3)) {
      RecordingSink sink = new RecordingSink();
      assertEquals(0L, SettledSinkReplay.rebuild(db, sink, GENESIS));
      assertEquals(List.of(), sink.applied, "no suffix may be folded onto the genesis seed");
    }
  }

  @Test
  void parallelReplayRefusesAFrontPrunedStoreOntoTheGenesisSeed(@TempDir Path dir) {
    try (ChainDb db = store(dir, 50, 3)) {
      RecordingSink sink = new RecordingSink();
      assertEquals(0L, ParallelSettledReplay.rebuild(db, sink, GENESIS));
      assertEquals(List.of(), sink.applied, "no suffix may be folded onto the genesis seed");
    }
  }

  @Test
  void aSnapshotResumePointOnAFrontPrunedStoreStillReplays(@TempDir Path dir) {
    // The guard is only for the genesis seed: a real snapshot base on a pruned store is the normal
    // snapshot-boot case and must keep folding the residue above it.
    try (ChainDb db = store(dir, 50, 3)) {
      RecordingSink sink = new RecordingSink();
      byte[] h = new byte[32];
      h[0] = 9;
      assertEquals(3L, SettledSinkReplay.rebuild(db, sink, new LedgerPoint(120L, h)));
    }
  }
}
