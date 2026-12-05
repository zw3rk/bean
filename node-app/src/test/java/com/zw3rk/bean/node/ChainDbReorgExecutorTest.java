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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ChainExtension;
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
    return forkHeader(n, variant, prev, 1L);
  }

  /** As {@link #forkHeader(int, int, byte[])} but with an explicit declared {@code bodySize}. */
  private static BlockHeader forkHeader(int n, int variant, byte[] prev, long bodySize) {
    byte[] raw = new byte[] {(byte) n, (byte) variant, 0x5A};
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        n,
        100L * n,
        prev,
        new byte[28],
        new byte[64],
        bodySize,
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

  /**
   * A linear branch [{@code fromHeight}..{@code toHeight}] off {@code anchorHash}, each block a
   * uniform declared {@code bodySize} — for exercising the #184b byte-bounded chunking.
   */
  private List<BlockHeader> sizedBranch(
      int variant, byte[] anchorHash, int fromHeight, int toHeight, long bodySize) {
    List<BlockHeader> branch = new ArrayList<>();
    byte[] prev = anchorHash;
    for (int n = fromHeight; n <= toHeight; n++) {
      BlockHeader h = forkHeader(n, variant, prev, bodySize);
      branch.add(h);
      prev = h.headerHash();
    }
    return branch;
  }

  /** A builder that records the size (block count) of each chunk it is asked to fetch. */
  private static final class RecordingBuilder implements ChainDbReorgExecutor.BranchBuilder {
    final List<Integer> chunkSizes = new ArrayList<>();

    @Override
    public Optional<List<ReorgCoordinator.ForkBlock>> build(List<BlockHeader> headers) {
      chunkSizes.add(headers.size());
      return REAL_BUILDER.build(headers);
    }
  }

  /**
   * #184b (LF-4): the forward catch-up chunk is bounded by DECLARED BODY BYTES, not just block
   * count. With ~1 MB blocks and a 4 MB byte budget, each execute adopts only 4 blocks even though
   * the count cap (512) would admit far more — so the all-or-nothing body fetch stays inside the 4
   * s budget instead of pulling ~350 MB and timing out forever (the live #184b forward-catch-up
   * wedge). Repeated executes converge to the candidate tip.
   */
  @Test
  void forwardCatchUpIsBoundedByDeclaredBodyBytes(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 2160)) {
      RecordingSink sink = new RecordingSink();
      List<BlockHeader> chain = sizedBranch(0, new byte[0], 0, 3, 1L);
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
      // The candidate is our chain (0..3) extended by 12 LARGE blocks (4..15), ~1 MB each.
      List<BlockHeader> extended = new ArrayList<>(chain);
      extended.addAll(sizedBranch(0, chain.get(3).headerHash(), 4, 15, 1024 * 1024));

      RecordingBuilder builder = new RecordingBuilder();
      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(
              db,
              new ReorgCoordinator(db, sink),
              builder,
              /* allowDeepRollback= */ false,
              /* maxAdoptChunk= */ 512,
              /* maxAdoptBytes= */ 4L * 1024 * 1024);

      // First adopt: only 4 blocks (4 MB) fit the byte budget — NOT the 12-block whole suffix.
      ChainDbReorgExecutor.ExecReport r1 =
          executor.executeReport(chain.get(0).headerHash(), extended);
      assertEquals(ChainSelection.Outcome.SWITCHED, r1.outcome());
      assertEquals(
          4, r1.chunkBlocks(), "chunk is byte-bounded to 4 blocks (4 MB), not the count cap");
      assertEquals(12, r1.suffixBlocks(), "the candidate is 12 blocks ahead");
      assertEquals(7, db.tip().orElseThrow().blockNo(), "tip advanced by exactly the byte chunk");
      assertEquals(List.of(4), builder.chunkSizes, "only a 4-block body fetch was attempted");

      // Subsequent executes resume from the just-committed chunk tip and converge.
      for (int i = 0; i < 5 && db.tip().orElseThrow().blockNo() < 15; i++) {
        executor.executeReport(chain.get(0).headerHash(), extended);
      }
      assertEquals(
          15, db.tip().orElseThrow().blockNo(), "byte-chunked catch-up converged to the tip");
    }
  }

  /**
   * #184b follow-up (live ground truth): a network Leios ranking-block header declares {@code
   * block_body_size = 0} (its tx body is empty — Leios txs live in Endorser Blocks — while the
   * fetched RB payload is large). A pure declared-byte cap is then INERT (summed declared bytes
   * over a 512-block chunk = 0.0 MB &lt; the budget), so the chunk stayed 512 and the fetch timed
   * out forever. Charging an under-declaring (0-byte) header a conservative nominal instead bounds
   * the chunk to a small fetchable COUNT regardless of the missing size. Here nominal=1 MB,
   * budget=4 MB ⇒ 4 blocks even though every declared size is 0.
   */
  @Test
  void zeroDeclaredBodySizeStillChunksToAFetchableCount(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 2160)) {
      RecordingSink sink = new RecordingSink();
      List<BlockHeader> chain = sizedBranch(0, new byte[0], 0, 3, 1L);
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
      // 20 blocks ahead, each declaring bodySize=0 (the Leios RB case) — a pure byte cap can't
      // bound
      // them, only the per-block nominal charge can.
      List<BlockHeader> extended = new ArrayList<>(chain);
      extended.addAll(sizedBranch(0, chain.get(3).headerHash(), 4, 23, 0L));

      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(
              db,
              new ReorgCoordinator(db, sink),
              REAL_BUILDER,
              /* allowDeepRollback= */ false,
              /* maxAdoptChunk= */ 512,
              /* maxAdoptBytes= */ 4L * 1024 * 1024,
              /* unknownBodyNominalBytes= */ 1024L * 1024);

      ChainDbReorgExecutor.ExecReport r =
          executor.executeReport(chain.get(0).headerHash(), extended);
      assertEquals(ChainSelection.Outcome.SWITCHED, r.outcome());
      assertEquals(
          4, r.chunkBlocks(), "0-declared blocks are chunked to nominal count (4), not 512");
      assertEquals(
          0L, r.chunkBytes(), "the REPORT still shows the real declared bytes (0) — the tell");
      assertEquals(7, db.tip().orElseThrow().blockNo());

      for (int i = 0; i < 6 && db.tip().orElseThrow().blockNo() < 23; i++) {
        executor.executeReport(chain.get(0).headerHash(), extended);
      }
      assertEquals(23, db.tip().orElseThrow().blockNo(), "0-declared catch-up converged");
    }
  }

  /**
   * #184b: the block-COUNT cap still bounds a small-block chunk (the fast path). With tiny blocks
   * the byte budget admits thousands, so the count cap keeps the chunk sane.
   */
  @Test
  void smallBlockCatchUpIsBoundedByTheCountCap(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 2160)) {
      RecordingSink sink = new RecordingSink();
      List<BlockHeader> chain = sizedBranch(0, new byte[0], 0, 3, 1L);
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
      List<BlockHeader> extended = new ArrayList<>(chain);
      extended.addAll(sizedBranch(0, chain.get(3).headerHash(), 4, 25, 2L)); // 22 tiny blocks

      RecordingBuilder builder = new RecordingBuilder();
      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(
              db,
              new ReorgCoordinator(db, sink),
              builder,
              /* allowDeepRollback= */ false,
              /* maxAdoptChunk= */ 8,
              /* maxAdoptBytes= */ 64L * 1024 * 1024);

      ChainDbReorgExecutor.ExecReport r =
          executor.executeReport(chain.get(0).headerHash(), extended);
      assertEquals(ChainSelection.Outcome.SWITCHED, r.outcome());
      assertEquals(8, r.chunkBlocks(), "chunk bounded by the count cap when bodies are tiny");
      assertEquals(11, db.tip().orElseThrow().blockNo());
    }
  }

  /**
   * #184b: a TRUSTED deep re-anchor (allowDeepRollback) chunks the post-fork forward catch-up too —
   * so the deep reorg to a trusted seed actually completes instead of dying on one unfetchable
   * all-or-nothing fetch. A rollback reorg (ancestor below our tip) is normally NOT chunked, but
   * with allowDeepRollback the huge forward suffix is chunked and converges.
   */
  @Test
  void trustedDeepReanchorChunksTheForwardCatchUp(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 2160)) {
      RecordingSink sink = new RecordingSink();
      // Our chain 0..8 (tip 8). The trusted seed forks at block 3 with a longer, LARGE-block chain.
      List<BlockHeader> ours = sizedBranch(0, new byte[0], 0, 8, 1L);
      for (BlockHeader h : ours) {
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
      // Seed branch: forks at OUR block 3, variant 1, extends 4..18 with ~1 MB blocks.
      List<BlockHeader> seed = sizedBranch(1, ours.get(3).headerHash(), 4, 18, 1024 * 1024);

      RecordingBuilder builder = new RecordingBuilder();
      ChainDbReorgExecutor deep =
          new ChainDbReorgExecutor(
              db,
              new ReorgCoordinator(db, sink),
              builder,
              /* allowDeepRollback= */ true,
              /* maxAdoptChunk= */ 512,
              /* maxAdoptBytes= */ 4L * 1024 * 1024);

      // First execute: rolls back to block 3 and adopts only the 4-block (4 MB) leading chunk.
      ChainDbReorgExecutor.ExecReport r1 = deep.executeReport(ours.get(3).headerHash(), seed);
      assertEquals(ChainSelection.Outcome.SWITCHED, r1.outcome());
      assertEquals(5, r1.rollbackDepth(), "rolled back from tip 8 to the fork point (block 3)");
      assertEquals(4, r1.chunkBlocks(), "the deep re-anchor's forward catch-up is byte-chunked");
      assertEquals(7, db.tip().orElseThrow().blockNo());

      for (int i = 0; i < 6 && db.tip().orElseThrow().blockNo() < 18; i++) {
        deep.executeReport(ours.get(3).headerHash(), seed);
      }
      assertEquals(18, db.tip().orElseThrow().blockNo(), "converged onto the trusted seed's chain");
    }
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
        db.addBlock(mainBlock(n)); // hash(1) is >k deep (depth 3 from tip 4)
      }
      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(db, new ReorgCoordinator(db, sink), REAL_BUILDER);
      // hash(1) is >k deep, so switchToFork refuses it on DEPTH alone (no settle await needed —
      // the backlog is treated as immutable) → too deep.
      assertEquals(
          ChainSelection.Outcome.REJECTED_TOO_DEEP,
          executor.execute(hash(1), forkBranch(1, hash(1), 2)));
      assertEquals(4, db.tip().orElseThrow().blockNo());
      assertTrue(sink.applied.isEmpty() || sink.applied.size() <= 5);
    }
  }

  /**
   * M2 (round-9 review): the CON-17 restore guard was bypassed for an Origin ancestor —
   * {@code chainDb.get} of the empty hash is always empty, so the restore ran unguarded and
   * clobbered a forge block that had landed on the adopted prefix without the equal-height VRF
   * tie-break. With the guard, the restore aborts and the forged tip stands.
   */
  @Test
  void originAncestorRestoreAbortsWhenTheForgeLandedOnTheAdoptedPrefix(
      @TempDir java.nio.file.Path dir) {
    try (ChainDb db =
        new ChainDb(
            new ImmutableDb(dir.resolve("immutable")),
            3,
            new ChainExtension.Parent(-1, -1, new byte[0]),
            false)) {
      RecordingSink sink = new RecordingSink();
      // Our chain above origin: a single block 0.
      BlockHeader our0 = forkHeader(0, 0, new byte[0]);
      assertTrue(
          db.addBlock(
              new ChainDb.Block(
                  0, 0, our0.headerHash(), new byte[0], our0.rawHeader(), new byte[] {1})),
          "our block 0 is stored");
      // The forge lands block 1 on the adopted prefix while the rejected branch is re-evaluated.
      BlockHeader forged1 = forkHeader(1, 7, our0.headerHash());
      assertTrue(
          db.addBlock(
              new ChainDb.Block(
                  1,
                  100,
                  forged1.headerHash(),
                  our0.headerHash(),
                  forged1.rawHeader(),
                  new byte[] {1})),
          "the forged block lands");
      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(db, new ReorgCoordinator(db, sink), REAL_BUILDER);
      var displaced = List.of(db.get(our0.headerHash()).orElseThrow());

      ChainDbReorgExecutor.DisplacedRestore restore =
          executor.restoreDisplaced(
              new byte[0],
              LedgerPoint.ORIGIN,
              displaced,
              new ReorgCoordinator.RejectedBlock(
                  1, new LedgerPoint(100, forged1.headerHash()), new RuntimeException("test")));

      assertEquals(
          ChainDbReorgExecutor.DisplacedRestore.ABORTED,
          restore,
          "the forged block may be the rightful head — the restore aborts instead of clobbering"
              + " it");
      assertArrayEquals(
          forged1.headerHash(), db.tip().orElseThrow().hash(), "the forged tip stands");
    }
  }
}
