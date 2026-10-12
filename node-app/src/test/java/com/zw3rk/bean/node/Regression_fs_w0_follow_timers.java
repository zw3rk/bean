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
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.sync.SyncTimers;
import com.zw3rk.bean.node.sync.SyncTimers.Phase;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Fast-sync plan W0, the multi-peer catch-up path: {@link ChainDbReorgExecutor} records the ledger
 * gate and the reorg (store and fold) once per block of the chunk when the timers are on, and
 * nothing when they are off. Inputs are hand-built.
 */
final class Regression_fs_w0_follow_timers {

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
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  private static BlockHeader header(int n, byte[] prev) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        n,
        100L * n + 1,
        prev,
        new byte[28],
        new byte[64],
        1L,
        new byte[32],
        0L,
        9L,
        0L,
        new byte[] {(byte) n, 0x5A});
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

  /** A synchronous gate that accepts every branch. */
  private static final ChainDbReorgExecutor.BranchLedgerValidator GATE =
      (forwardExtend, branch) -> ChainDbReorgExecutor.BranchLedgerValidator.Verdict.valid();

  private static SyncTimers liveTimers() {
    String previous = System.getProperty(SyncTimers.PROPERTY);
    System.setProperty(SyncTimers.PROPERTY, "true");
    try {
      return SyncTimers.fromSystemProperty();
    } finally {
      if (previous == null) {
        System.clearProperty(SyncTimers.PROPERTY);
      } else {
        System.setProperty(SyncTimers.PROPERTY, previous);
      }
    }
  }

  private static ChainDb.Block[] adopt(java.nio.file.Path dir, SyncTimers timers) {
    Sink sink = new Sink();
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      for (int n = 0; n <= 3; n++) {
        db.addBlock(ours(n));
      }
      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(db, new ReorgCoordinator(db, sink), BUILDER);
      executor.setBranchLedgerValidator(GATE);
      if (timers != null) {
        executor.setSyncTimers(timers);
      }
      List<BlockHeader> ext = new ArrayList<>();
      byte[] prev = hash(3);
      for (int n = 4; n <= 7; n++) {
        BlockHeader h = header(n, prev);
        ext.add(h);
        prev = h.headerHash();
      }
      ChainDbReorgExecutor.ExecReport r = executor.executeReport(hash(3), ext);
      assertEquals(ChainSelection.Outcome.SWITCHED, r.outcome());
      return new ChainDb.Block[0];
    }
  }

  @Test
  void withTheFlagUnsetTheExecutorRecordsNothing(@TempDir java.nio.file.Path dir) {
    adopt(dir, null);
    for (Phase p : Phase.values()) {
      assertEquals(0, SyncTimers.OFF.recordedBlocks(p), p.token());
    }
  }

  @Test
  void withTheFlagSetTheGateAndTheReorgAreRecordedOncePerBlock(@TempDir java.nio.file.Path dir) {
    SyncTimers timers = liveTimers();
    adopt(dir, timers);
    assertEquals(4, timers.recordedBlocks(Phase.FOLLOW_GATE), "one gate call over four blocks");
    assertEquals(4, timers.recordedBlocks(Phase.FOLLOW_REORG), "one reorg over four blocks");
    assertEquals(0, timers.recordedBlocks(Phase.STAGE_JUDGE), "the stage phases are not used here");
  }
}
