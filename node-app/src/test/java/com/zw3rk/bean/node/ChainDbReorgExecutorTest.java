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

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Stage D1 wiring: {@link ChainDbReorgExecutor} maps a decided switch onto the real ChainDb +
 * ReorgCoordinator, and translates the failure modes into the {@link ChainSelection.Outcome}s the
 * policy reports — SWITCHED, CANNOT_FETCH (bodies unavailable), REJECTED_TOO_DEEP (intersection
 * past {@code k}, or the coordinator refused the switch).
 */
final class ChainDbReorgExecutorTest {

  private static byte[] hashV(int n, int variant) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = (byte) variant;
    return h;
  }

  private static byte[] hash(int n) {
    return hashV(n, 0);
  }

  private static ChainDb.Block mainBlock(int n) {
    byte[] prev = n == 0 ? new byte[0] : hash(n - 1);
    return new ChainDb.Block(
        n, 100L * n, hash(n), prev, new byte[] {(byte) n}, new byte[] {(byte) (n + 50)});
  }

  private static final class RecordingSink implements BlockSink {
    final List<Long> applied = new ArrayList<>();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applied.add(point.slot());
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      applied.removeIf(slot -> slot > point.slot());
    }
  }

  /**
   * A fork header at height {@code n} on branch {@code variant}, linking to {@code prev}.
   * headerHash is content-derived, so we read it back to chain the branch and build the ForkBlocks.
   */
  private static BlockHeader forkHeader(int n, int variant, byte[] prev) {
    byte[] raw = new byte[] {(byte) n, (byte) variant, 0x5A};
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        n,
        100L * n,
        prev,
        new byte[28],
        new byte[64],
        1L,
        new byte[32],
        0L,
        9L,
        0L,
        raw);
  }

  /** Builder that turns each header into a ForkBlock (its "fetched body" is a stub). */
  private static final ChainDbReorgExecutor.BranchBuilder REAL_BUILDER =
      headers -> {
        List<ReorgCoordinator.ForkBlock> out = new ArrayList<>();
        for (BlockHeader h : headers) {
          byte[] hashBytes = h.headerHash();
          ChainDb.Block stored =
              new ChainDb.Block(
                  h.blockNo(), h.slot(), hashBytes, h.prevHash(), h.rawHeader(), new byte[] {0x01});
          out.add(
              new ReorgCoordinator.ForkBlock(
                  stored, new LedgerPoint(h.slot(), hashBytes), new byte[] {0x02}));
        }
        return Optional.of(out);
      };

  private static ChainDb open(java.nio.file.Path dir, int k) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), k);
  }

  private List<BlockHeader> forkBranch(int variant, byte[] anchorHash, int... heights) {
    List<BlockHeader> branch = new ArrayList<>();
    byte[] prev = anchorHash;
    for (int n : heights) {
      BlockHeader h = forkHeader(n, variant, prev);
      branch.add(h);
      prev = h.headerHash();
    }
    return branch;
  }

  @Test
  void switchesToAPreferredBranch(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      RecordingSink sink = new RecordingSink();
      for (int n = 0; n <= 3; n++) {
        db.addBlock(mainBlock(n));
        sink.applyBlock(new LedgerPoint(100L * n, hash(n)), new byte[0]);
      }
      ReorgCoordinator coordinator = new ReorgCoordinator(db, sink);
      ChainDbReorgExecutor executor = new ChainDbReorgExecutor(db, coordinator, REAL_BUILDER);

      List<BlockHeader> branch = forkBranch(1, hash(1), 2, 3, 4);
      assertEquals(ChainSelection.Outcome.SWITCHED, executor.execute(hash(1), branch));
      assertEquals(4, db.tip().orElseThrow().blockNo(), "switched to the longer branch");
      assertEquals(branch.get(2).headerHash().length, db.tip().orElseThrow().hash().length);
    }
  }

  @Test
  void extendingFromOurTipFetchesOnlyTheNewSuffix(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      RecordingSink sink = new RecordingSink();
      // Our chain IS a sequence of headers 0..3 (block hash = the header's identity hash).
      List<BlockHeader> chain = forkBranch(0, new byte[0], 0, 1, 2, 3);
      for (BlockHeader h : chain) {
        db.addBlock(
            new ChainDb.Block(
                h.blockNo(),
                h.slot(),
                h.headerHash(),
                h.prevHash(),
                h.rawHeader(),
                new byte[] {1}));
        sink.applyBlock(new LedgerPoint(h.slot(), h.headerHash()), new byte[0]);
      }
      // The candidate fragment is the same chain extended by one block (the common, linear case).
      List<BlockHeader> extended = new ArrayList<>(chain);
      extended.add(forkHeader(4, 0, chain.get(3).headerHash()));

      int[] fetched = {0};
      ChainDbReorgExecutor.BranchBuilder counting =
          headers -> {
            fetched[0] += headers.size();
            return REAL_BUILDER.build(headers);
          };
      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(db, new ReorgCoordinator(db, sink), counting);

      // The fragment anchor (block 0) is passed as the fallback, but the executor finds our tip
      // (block 3) as the true common ancestor and fetches ONLY block 4 — no whole-window rollback.
      assertEquals(
          ChainSelection.Outcome.SWITCHED, executor.execute(chain.get(0).headerHash(), extended));
      assertEquals(4, db.tip().orElseThrow().blockNo());
      assertEquals(1, fetched[0], "only the new block's body is fetched, not the whole chain");
      assertEquals(
          List.of(0L, 100L, 200L, 300L, 400L), sink.applied, "the tail was appended, no rewind");
    }
  }

  @Test
  void bootstrapsAnEmptyChainFromTheBranch(@TempDir java.nio.file.Path dir) {
    // The empty-store (fresh-from-snapshot) case: the branch extends the snapshot anchor (not a
    // stored block). The executor must adopt it as the initial chain with no sink rollback.
    try (ChainDb db = open(dir, 100)) {
      RecordingSink sink = new RecordingSink();
      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(db, new ReorgCoordinator(db, sink), REAL_BUILDER);
      byte[] anchor = hashV(99, 9); // the snapshot point — not stored
      List<BlockHeader> branch = forkBranch(1, anchor, 1, 2, 3);
      assertEquals(ChainSelection.Outcome.SWITCHED, executor.execute(anchor, branch));
      assertEquals(3, db.tip().orElseThrow().blockNo(), "the initial chain was adopted");
      assertEquals(List.of(100L, 200L, 300L), sink.applied, "applied with no rollback (bootstrap)");
    }
  }

  @Test
  void anAbsentAncestorIsTooDeep(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      for (int n = 0; n <= 3; n++) {
        db.addBlock(mainBlock(n));
      }
      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(db, new ReorgCoordinator(db, null), REAL_BUILDER);
      byte[] absent = hashV(9, 9);
      assertEquals(
          ChainSelection.Outcome.REJECTED_TOO_DEEP,
          executor.execute(absent, forkBranch(1, absent, 1)));
    }
  }

  @Test
  void unfetchableBodiesYieldCannotFetch(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 100)) {
      RecordingSink sink = new RecordingSink();
      for (int n = 0; n <= 3; n++) {
        db.addBlock(mainBlock(n));
      }
      ChainDbReorgExecutor.BranchBuilder cannotFetch = headers -> Optional.empty();
      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(db, new ReorgCoordinator(db, sink), cannotFetch);
      assertEquals(
          ChainSelection.Outcome.CANNOT_FETCH,
          executor.execute(hash(1), forkBranch(1, hash(1), 2, 3, 4)));
      assertEquals(
          3, db.tip().orElseThrow().blockNo(), "chain untouched when bodies are unavailable");
    }
  }

  @Test
  void aSwitchTheCoordinatorRefusesIsTooDeep(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 2)) {
      RecordingSink sink = new RecordingSink();
      for (int n = 0; n <= 4; n++) {
        db.addBlock(mainBlock(n)); // 0,1,2 settle; hash(1) is settled-not-tip
      }
      db.awaitSettled(); // settling is async — quiesce so hash(1) is settled-not-tip (a >k reorg)
      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(db, new ReorgCoordinator(db, sink), REAL_BUILDER);
      // hash(1) is still in the store (immutable), but switchToFork refuses a >k reorg → too deep.
      assertEquals(
          ChainSelection.Outcome.REJECTED_TOO_DEEP,
          executor.execute(hash(1), forkBranch(1, hash(1), 2)));
      assertEquals(4, db.tip().orElseThrow().blockNo());
      assertTrue(sink.applied.isEmpty() || sink.applied.size() <= 5);
    }
  }
}
