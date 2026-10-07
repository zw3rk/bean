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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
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
 * The displaced suffix is read only when the store can accept the switch. ChainDb accepts a switch
 * only from an ancestor in its volatile fragment or at its settled tip, so for an ancestor below
 * the settled tip the read of our chain above it would only materialise settled blocks from disk
 * before the store refuses. Inputs are hand-built.
 */
final class Regression_cbd_displaced_read_below_settled_tip {

  private static final int K = 2;
  private static final int BLOCKS = 8;

  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    return h;
  }

  private static ChainDb.Block ours(int n) {
    byte[] prev = n == 0 ? new byte[0] : hash(n - 1);
    return new ChainDb.Block(
        n, 100L * n, hash(n), prev, new byte[] {(byte) n}, new byte[] {(byte) (n + 50)});
  }

  private static final class Sink implements BlockSink {
    final List<Long> applied = new ArrayList<>();
    byte[] failOn;

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      if (failOn != null && java.util.Arrays.equals(failOn, point.hash())) {
        throw new IllegalStateException("synthetic adopt failure");
      }
      applied.add(point.slot());
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      applied.removeIf(slot -> slot > point.slot());
    }
  }

  private static BlockHeader header(int n, int variant, byte[] prev) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        n,
        100L * n + variant,
        prev,
        new byte[28],
        new byte[64],
        1L,
        new byte[32],
        0L,
        9L,
        0L,
        new byte[] {(byte) n, (byte) variant, 0x5A});
  }

  private static List<BlockHeader> branch(int variant, byte[] anchor, int... heights) {
    List<BlockHeader> out = new ArrayList<>();
    byte[] prev = anchor;
    for (int n : heights) {
      BlockHeader h = header(n, variant, prev);
      out.add(h);
      prev = h.headerHash();
    }
    return out;
  }

  private static final ChainDbReorgExecutor.BranchBuilder BUILDER =
      headers -> {
        List<ReorgCoordinator.ForkBlock> out = new ArrayList<>();
        for (BlockHeader h : headers) {
          ChainDb.Block stored =
              new ChainDb.Block(
                  h.blockNo(),
                  h.slot(),
                  h.headerHash(),
                  h.prevHash(),
                  h.rawHeader(),
                  new byte[] {0x01});
          out.add(
              new ReorgCoordinator.ForkBlock(
                  stored, new LedgerPoint(h.slot(), h.headerHash()), new byte[] {0x02}));
        }
        return Optional.of(out);
      };

  /** A chain of BLOCKS blocks with k = 2, settled: the fragment holds only the newest blocks. */
  private static ChainDb settledChain(java.nio.file.Path dir, Sink sink) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), K);
    for (int n = 0; n < BLOCKS; n++) {
      db.addBlock(ours(n));
      sink.applyBlock(new LedgerPoint(100L * n, hash(n)), new byte[0]);
    }
    db.awaitSettled();
    return db;
  }

  private static ChainDbReorgExecutor executor(ChainDb db, Sink sink) {
    return new ChainDbReorgExecutor(db, new ReorgCoordinator(db, sink), BUILDER);
  }

  @Test
  void anAncestorBelowTheSettledTipDisplacesNothingAndIsRefused(@TempDir java.nio.file.Path dir) {
    Sink sink = new Sink();
    try (ChainDb db = settledChain(dir, sink)) {
      long settledTip = db.immutable().tipNumber().orElseThrow();
      assertTrue(settledTip > 1, "the settler has moved past block 1: " + settledTip);
      ChainDbReorgExecutor executor = executor(db, sink);

      assertEquals(List.of(), executor.displacedAbove(hash(1), 1, false), "no settled read");

      ChainDbReorgExecutor.ExecReport r =
          executor.executeReport(hash(1), branch(1, hash(1), 2, 3, 4, 5, 6, 7, 8, 9));
      assertEquals(ChainSelection.Outcome.REJECTED_TOO_DEEP, r.outcome());
      assertArrayEquals(hash(BLOCKS - 1), db.tip().orElseThrow().hash(), "our tip is untouched");
    }
  }

  @Test
  void aVolatileAncestorStillDisplacesOurBlocks(@TempDir java.nio.file.Path dir) {
    Sink sink = new Sink();
    try (ChainDb db = settledChain(dir, sink)) {
      int ancestor = BLOCKS - 2;
      List<?> displaced = executor(db, sink).displacedAbove(hash(ancestor), ancestor, false);
      assertEquals(1, displaced.size(), "the one block above the ancestor");
      assertEquals(
          List.of(),
          executor(db, sink).displacedAbove(hash(ancestor), ancestor, true),
          "bootstrap");
    }
  }

  @Test
  void anAncestorAtTheSettledTipStillGetsOurBlocksBackWhenABranchBlockIsRejected(
      @TempDir java.nio.file.Path dir) {
    Sink sink = new Sink();
    try (ChainDb db = settledChain(dir, sink)) {
      int tip = (int) db.immutable().tipNumber().orElseThrow();
      assertTrue(tip < BLOCKS - 1, "there are blocks above the settled tip");
      List<BlockHeader> fork = branch(1, hash(tip), tip + 1, tip + 2);
      sink.failOn = fork.get(1).headerHash();

      assertEquals(
          BLOCKS - 1 - tip,
          executor(db, sink).displacedAbove(hash(tip), tip, false).size(),
          "our blocks above the settled tip are read");
      ChainDbReorgExecutor.ExecReport r = executor(db, sink).executeReport(hash(tip), fork);

      assertEquals(ChainSelection.Outcome.REJECTED_INVALID, r.outcome());
      assertNotNull(r.rejected());
      assertArrayEquals(hash(BLOCKS - 1), db.tip().orElseThrow().hash(), "our tip is back");
    }
  }
}
