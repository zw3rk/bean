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
import static org.junit.jupiter.api.Assertions.assertNull;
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
 * A branch block that fails when it is applied to the ledger sinks is reported by {@link
 * ChainDbReorgExecutor#executeReport} as {@code REJECTED_INVALID} with {@link
 * ChainDbReorgExecutor.ExecReport#rejected()} set, and our own chain is put back above the common
 * ancestor, as chain selection upstream never trades its chain for a candidate whose block fails
 * validation (ouroboros-consensus {@code Storage/ChainDB/Impl/ChainSel.hs:1313-1344} at {@code
 * release-ouroboros-consensus-4.2.0.0}). Inputs are hand-built.
 */
final class Regression_cbd_executor_reports_and_restores {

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

  /** Records the points applied (our chain first); fails an apply of the given block hash. */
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

  private static ChainDb chainOfFour(java.nio.file.Path dir, Sink sink) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100);
    for (int n = 0; n <= 3; n++) {
      db.addBlock(ours(n));
      sink.applyBlock(new LedgerPoint(100L * n, hash(n)), new byte[0]);
    }
    return db;
  }

  /**
   * Records what the deep re-anchor guard was asked, and the state of the sinks and the store at
   * the moment of each call. The frontier it reports differs on every read.
   */
  private static final class Guard implements ChainDbReorgExecutor.DeepReanchorGuard {
    final Sink sink;
    final ChainDb db;
    final List<Long> askedAncestorSlots = new ArrayList<>();
    final List<Long> askedFrontiers = new ArrayList<>();
    final List<List<Long>> sinkAtCall = new ArrayList<>();
    final List<byte[]> tipAtCall = new ArrayList<>();
    int frontierReads;

    Guard(Sink sink, ChainDb db) {
      this.sink = sink;
      this.db = db;
    }

    @Override
    public long settledFrontierSlot() {
      return 777L + frontierReads++;
    }

    @Override
    public boolean rederiveIfBelowFrontier(LedgerPoint ancestor, long frontierBefore) {
      askedAncestorSlots.add(ancestor.slot());
      askedFrontiers.add(frontierBefore);
      sinkAtCall.add(new ArrayList<>(sink.applied));
      tipAtCall.add(db.tip().orElseThrow().hash());
      return false;
    }
  }

  private static ChainDbReorgExecutor executor(
      ChainDb db, Sink sink, boolean deep, ChainDbReorgExecutor.DeepReanchorGuard guard) {
    return new ChainDbReorgExecutor(
        db, new ReorgCoordinator(db, sink), BUILDER, deep, 512, 4L << 20, 1L << 20, guard);
  }

  @Test
  void aRejectedBlockIsReportedAndOurChainIsPutBack(@TempDir java.nio.file.Path dir) {
    Sink sink = new Sink();
    try (ChainDb db = chainOfFour(dir, sink)) {
      List<BlockHeader> fork = branch(1, hash(1), 2, 3, 4, 5);
      sink.failOn = fork.get(1).headerHash();

      ChainDbReorgExecutor.ExecReport r =
          executor(db, sink, false, null).executeReport(hash(1), fork);

      assertEquals(ChainSelection.Outcome.REJECTED_INVALID, r.outcome());
      assertNotNull(r.rejected());
      assertEquals(fork.get(1).slot(), r.rejected().point().slot());
      assertEquals(1, r.rejected().index());
      assertArrayEquals(hash(3), db.tip().orElseThrow().hash(), "our tip is back");
      assertEquals(List.of(0L, 100L, 200L, 300L), sink.applied, "the sinks hold our chain again");
    }
  }

  @Test
  void aFirstBranchBlockThatFailsAlsoRestoresOurChain(@TempDir java.nio.file.Path dir) {
    Sink sink = new Sink();
    try (ChainDb db = chainOfFour(dir, sink)) {
      List<BlockHeader> fork = branch(1, hash(1), 2, 3, 4, 5);
      sink.failOn = fork.get(0).headerHash();

      ChainDbReorgExecutor.ExecReport r =
          executor(db, sink, false, null).executeReport(hash(1), fork);

      assertEquals(ChainSelection.Outcome.REJECTED_INVALID, r.outcome());
      assertEquals(0, r.rejected().index());
      assertArrayEquals(hash(3), db.tip().orElseThrow().hash());
      assertEquals(List.of(0L, 100L, 200L, 300L), sink.applied);
    }
  }

  @Test
  void aValidLongerForkIsStillAdoptedWithNoRejection(@TempDir java.nio.file.Path dir) {
    Sink sink = new Sink();
    try (ChainDb db = chainOfFour(dir, sink)) {
      List<BlockHeader> fork = branch(1, hash(1), 2, 3, 4);

      ChainDbReorgExecutor.ExecReport r =
          executor(db, sink, false, null).executeReport(hash(1), fork);

      assertEquals(ChainSelection.Outcome.SWITCHED, r.outcome());
      assertNull(r.rejected());
      assertEquals(4, db.tip().orElseThrow().blockNo());
    }
  }

  @Test
  void aForwardExtensionKeepsItsValidPrefix(@TempDir java.nio.file.Path dir) {
    Sink sink = new Sink();
    try (ChainDb db = chainOfFour(dir, sink)) {
      List<BlockHeader> ext = branch(1, hash(3), 4, 5, 6);
      sink.failOn = ext.get(1).headerHash();

      ChainDbReorgExecutor.ExecReport r =
          executor(db, sink, false, null).executeReport(hash(3), ext);

      assertEquals(ChainSelection.Outcome.REJECTED_INVALID, r.outcome());
      assertEquals(4, db.tip().orElseThrow().blockNo(), "the valid block before the failure stays");
      assertEquals(List.of(0L, 100L, 200L, 300L, 401L), sink.applied);
    }
  }

  @Test
  void theDeepReanchorGuardRunsAfterOurBlocksArePutBack(@TempDir java.nio.file.Path dir) {
    Sink sink = new Sink();
    try (ChainDb db = chainOfFour(dir, sink)) {
      Guard guard = new Guard(sink, db);
      List<BlockHeader> fork = branch(1, hash(1), 2, 3, 4);
      sink.failOn = fork.get(0).headerHash();

      ChainDbReorgExecutor.ExecReport r =
          executor(db, sink, true, guard).executeReport(hash(1), fork);

      assertEquals(ChainSelection.Outcome.REJECTED_INVALID, r.outcome());
      assertEquals(List.of(100L), guard.askedAncestorSlots, "asked about the common ancestor");
      assertEquals(List.of(777L), guard.askedFrontiers, "with the frontier read before the switch");
      assertEquals(1, guard.frontierReads, "and the frontier was read once, before the switch");
      assertEquals(
          List.of(List.of(0L, 100L, 200L, 300L)),
          guard.sinkAtCall,
          "our blocks were already applied again when the guard ran");
      assertArrayEquals(hash(3), guard.tipAtCall.get(0), "and our tip was already back");
      assertEquals(List.of(0L, 100L, 200L, 300L), sink.applied);
    }
  }

  @Test
  void withoutDeepRollbackTheGuardIsNotCalled(@TempDir java.nio.file.Path dir) {
    Sink sink = new Sink();
    try (ChainDb db = chainOfFour(dir, sink)) {
      Guard guard = new Guard(sink, db);
      List<BlockHeader> fork = branch(1, hash(1), 2, 3, 4);
      sink.failOn = fork.get(0).headerHash();

      executor(db, sink, false, guard).executeReport(hash(1), fork);

      assertTrue(guard.askedAncestorSlots.isEmpty());
    }
  }

  @Test
  void theLedgerGateRefusalHasNoRejectedBlockAndTouchesNothing(@TempDir java.nio.file.Path dir) {
    Sink sink = new Sink();
    try (ChainDb db = chainOfFour(dir, sink)) {
      List<BlockHeader> fork = branch(1, hash(1), 2, 3, 4);
      ChainDbReorgExecutor executor = executor(db, sink, false, null);
      executor.setBranchLedgerValidator(
          (forwardExtend, branch) ->
              new ChainDbReorgExecutor.BranchLedgerValidator.Verdict(
                  ChainDbReorgExecutor.BranchLedgerValidator.Decision.INVALID, true, "fixture"));

      ChainDbReorgExecutor.ExecReport r = executor.executeReport(hash(1), fork);

      assertEquals(ChainSelection.Outcome.REJECTED_INVALID, r.outcome());
      assertNull(r.rejected(), "a ledger-gate refusal is not a block rejected at adoption");
      assertArrayEquals(hash(3), db.tip().orElseThrow().hash(), "the store is untouched");
      assertEquals(List.of(0L, 100L, 200L, 300L), sink.applied, "and so are the sinks");
    }
  }
}
