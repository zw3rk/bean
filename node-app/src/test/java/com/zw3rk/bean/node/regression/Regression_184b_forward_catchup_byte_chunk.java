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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.ChainDbReorgExecutor;
import com.zw3rk.bean.node.ChainSelection;
import com.zw3rk.bean.node.ReorgCoordinator;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for #184b (LF-4): the leios from-genesis multi-peer producer wedged in a FORWARD
 * catch-up — tip frozen at block 17240 while a validated peer chain sat ~10k blocks ahead. Root
 * cause: the adopt chunk was bounded only by block COUNT ({@code DEFAULT_MAX_ADOPT_CHUNK=512}). On
 * a heavy Leios range the canonical blocks are ~0.7&nbsp;MB each, so a 512-block chunk is
 * ~350&nbsp;MB — far over the follow's 4&nbsp;s all-or-nothing body-fetch budget. Every adopt tick
 * timed out ({@link ChainSelection.Outcome#CANNOT_FETCH}), the tip never advanced, and the
 * abandoned fetches re-pulled hundreds of MB per tick (observed live: 354&nbsp;MB, {@code bf.i
 * r320929 ... @3993ms}).
 *
 * <p>Fix: bound the adopt chunk by DECLARED BODY BYTES ({@link BlockHeader#bodySize()}) as well as
 * count, so every chunk stays fetchable regardless of block size; the tip then advances a
 * byte-bounded chunk each tick and converges. This test reproduces the wedge with a small byte
 * budget vs a whole-suffix build, and asserts the byte-bounded executor converges.
 */
final class Regression_184b_forward_catchup_byte_chunk {

  private static final int K = 2160;
  private static final long ONE_MB = 1024 * 1024;

  private static byte[] hash32(int n) {
    byte[] b = new byte[32];
    b[0] = (byte) n;
    b[31] = (byte) 0xB4;
    return b;
  }

  private static BlockHeader header(int n, byte[] prev, long bodySize) {
    // rawHeader is content-derived per height, so headerHash chains the branch; bodySize is a
    // separate declared field the executor reads for byte-bounding.
    byte[] raw = new byte[] {(byte) n, 0x18, 0x4B};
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

  /** The branch [from..to] off {@code anchor}, each block declaring {@code bodySize} bytes. */
  private static List<BlockHeader> branch(byte[] anchor, int from, int to, long bodySize) {
    List<BlockHeader> out = new ArrayList<>();
    byte[] prev = anchor;
    for (int n = from; n <= to; n++) {
      BlockHeader h = header(n, prev, bodySize);
      out.add(h);
      prev = h.headerHash();
    }
    return out;
  }

  private static final ChainDbReorgExecutor.BranchBuilder BUILDER =
      headers -> {
        List<ReorgCoordinator.ForkBlock> out = new ArrayList<>();
        for (BlockHeader h : headers) {
          byte[] hh = h.headerHash();
          out.add(
              new ReorgCoordinator.ForkBlock(
                  new ChainDb.Block(
                      h.blockNo(), h.slot(), hh, h.prevHash(), h.rawHeader(), new byte[] {0x01}),
                  new LedgerPoint(h.slot(), hh),
                  new byte[] {0x02}));
        }
        return Optional.of(out);
      };

  @Test
  void aLargeBlockForwardCatchUpIsByteChunkedAndConverges(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), K)) {
      // Our chain 0..3 (tip 3). Seed each so the chain store + the candidate share this prefix.
      List<BlockHeader> base = branch(new byte[0], 0, 3, 1L);
      for (BlockHeader h : base) {
        assertTrue(
            db.addBlock(
                new ChainDb.Block(
                    h.blockNo(),
                    h.slot(),
                    h.headerHash(),
                    h.prevHash(),
                    h.rawHeader(),
                    new byte[] {1})));
      }
      // The candidate is our chain extended by 12 LARGE (~1 MB) blocks (4..15) — the frozen-tip
      // gap.
      List<BlockHeader> candidate = new ArrayList<>(base);
      candidate.addAll(branch(base.get(3).headerHash(), 4, 15, ONE_MB));

      // A 4 MB byte budget: a 512-block COUNT cap would try the whole 12-block (~12 MB) suffix in
      // one
      // fetch (the wedge); the byte cap admits only 4 blocks (4 MB), keeping each fetch in budget.
      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(
              db,
              new ReorgCoordinator(db, null),
              BUILDER,
              /* allowDeepRollback= */ false,
              /* maxAdoptChunk= */ 512,
              /* maxAdoptBytes= */ 4 * ONE_MB);

      ChainDbReorgExecutor.ExecReport r1 =
          executor.executeReport(base.get(0).headerHash(), candidate);
      assertEquals(ChainSelection.Outcome.SWITCHED, r1.outcome());
      assertEquals(12, r1.suffixBlocks(), "the candidate is 12 blocks ahead of our frozen tip");
      assertEquals(4, r1.chunkBlocks(), "the chunk is byte-bounded to 4 blocks (4 MB), not 512");
      assertEquals(0, r1.rollbackDepth(), "a pure forward catch-up (no rollback)");
      assertEquals(7, db.tip().orElseThrow().blockNo(), "tip advanced by exactly one byte chunk");

      // Repeated ticks resume from the committed chunk tip and converge to the candidate tip — the
      // frozen tip is unwedged.
      for (int i = 0; i < 5 && db.tip().orElseThrow().blockNo() < 15; i++) {
        executor.executeReport(base.get(0).headerHash(), candidate);
      }
      assertEquals(
          15, db.tip().orElseThrow().blockNo(), "byte-chunked catch-up converged to the tip");
    }
  }

  /**
   * The ACTUAL live signature (LF-4 follow-up ground truth): the network's Leios ranking-block
   * headers declare {@code block_body_size = 0} (the RB tx body is empty — Leios txs live in
   * Endorser Blocks — while the fetched RB payload is large). A pure declared-byte cap is then
   * INERT (the deployed instrumentation showed {@code chunk=512 blk / 0.0 MB bodiesFetched=false} —
   * still wedged, one block advanced then frozen). Charging an under-declaring (0-byte) header a
   * conservative nominal instead bounds the chunk to a small fetchable COUNT regardless of the
   * missing size, so the frozen tip converges.
   */
  @Test
  void zeroDeclaredLeiosBodySizeStillChunksAndConverges(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), K)) {
      List<BlockHeader> base = branch(new byte[0], 0, 3, 1L);
      for (BlockHeader h : base) {
        assertTrue(
            db.addBlock(
                new ChainDb.Block(
                    h.blockNo(),
                    h.slot(),
                    h.headerHash(),
                    h.prevHash(),
                    h.rawHeader(),
                    new byte[] {1})));
      }
      // 30 blocks ahead, every one declaring bodySize=0 (the exact live Leios RB case).
      List<BlockHeader> candidate = new ArrayList<>(base);
      candidate.addAll(branch(base.get(3).headerHash(), 4, 33, 0L));

      // nominal=1 MB, budget=8 MB ⇒ 8 blocks/chunk even though every declared size is 0 (a pure
      // byte
      // cap would leave all 30 in one chunk — the wedge).
      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(
              db,
              new ReorgCoordinator(db, null),
              BUILDER,
              /* allowDeepRollback= */ false,
              /* maxAdoptChunk= */ 512,
              /* maxAdoptBytes= */ 8 * ONE_MB,
              /* unknownBodyNominalBytes= */ ONE_MB);

      ChainDbReorgExecutor.ExecReport r1 =
          executor.executeReport(base.get(0).headerHash(), candidate);
      assertEquals(ChainSelection.Outcome.SWITCHED, r1.outcome());
      assertEquals(30, r1.suffixBlocks(), "30 blocks ahead");
      assertEquals(
          8, r1.chunkBlocks(), "0-declared blocks chunked to the nominal count (8), not 512");
      assertEquals(
          0L, r1.chunkBytes(), "the report still shows the real declared bytes (0) — the tell");
      assertEquals(11, db.tip().orElseThrow().blockNo());

      for (int i = 0; i < 6 && db.tip().orElseThrow().blockNo() < 33; i++) {
        executor.executeReport(base.get(0).headerHash(), candidate);
      }
      assertEquals(
          33,
          db.tip().orElseThrow().blockNo(),
          "the 0-declared Leios catch-up converged (unwedged)");
    }
  }
}
