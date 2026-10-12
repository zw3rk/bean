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
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * FS-J1: a forward chunk that crosses an epoch boundary is cut at the boundary when the ledger gate
 * judges synchronously (ENFORCE). The leading leg is judged and adopted; the next call resumes from
 * the committed tip and judges the rest against the real state after the boundary. The executor
 * never adopts a block the gate has not been asked about.
 */
final class Regression_fs_j1_executor_cuts_enforced_chunk_at_epoch_boundary {

  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    return h;
  }

  private static BlockHeader header(int n, byte[] prev) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        n,
        n,
        prev,
        new byte[28],
        new byte[64],
        1L,
        new byte[32],
        0L,
        9L,
        1L,
        hash(n));
  }

  private static final class RecordingSink implements BlockSink {
    final List<Long> applied = new ArrayList<>();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applied.add(point.slot());
    }

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  private static final ChainDbReorgExecutor.BranchBuilder BUILDER =
      headers -> {
        List<ReorgCoordinator.ForkBlock> out = new ArrayList<>();
        for (BlockHeader h : headers) {
          out.add(
              new ReorgCoordinator.ForkBlock(
                  new ChainDb.Block(
                      h.blockNo(),
                      h.slot(),
                      h.headerHash(),
                      h.prevHash(),
                      h.rawHeader(),
                      new byte[] {1}),
                  new LedgerPoint(h.slot(), h.headerHash()),
                  new byte[] {1}));
        }
        return Optional.of(out);
      };

  /** Accepts everything it is asked about, cuts every chunk after {@code leg} blocks. */
  private static final class CuttingGate implements ChainDbReorgExecutor.BranchLedgerValidator {
    final int leg;
    final List<Integer> judged = new ArrayList<>();

    CuttingGate(int leg) {
      this.leg = leg;
    }

    @Override
    public int judgeablePrefix(boolean forwardExtend, long[] slots) {
      return Math.min(leg, slots.length);
    }

    @Override
    public Verdict validate(boolean forwardExtend, List<ReorgCoordinator.ForkBlock> branch) {
      judged.add(branch.size());
      return Verdict.valid();
    }
  }

  @Test
  void anEnforcingGateIsOnlyAskedAboutTheLeadingLegAndTheNextCallResumes(
      @TempDir java.nio.file.Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      RecordingSink sink = new RecordingSink();
      List<BlockHeader> chain = new ArrayList<>();
      byte[] prev = new byte[0];
      for (int n = 0; n <= 3; n++) {
        BlockHeader h = header(n, prev);
        chain.add(h);
        db.addBlock(
            new ChainDb.Block(
                h.blockNo(),
                h.slot(),
                h.headerHash(),
                h.prevHash(),
                h.rawHeader(),
                new byte[] {1}));
        sink.applyBlock(new LedgerPoint(h.slot(), h.headerHash()), new byte[0]);
        prev = h.headerHash();
      }
      List<BlockHeader> extended = new ArrayList<>(chain);
      for (int n = 4; n <= 8; n++) {
        BlockHeader h = header(n, prev);
        extended.add(h);
        prev = h.headerHash();
      }
      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(db, new ReorgCoordinator(db, sink), BUILDER);
      CuttingGate gate = new CuttingGate(2);
      executor.setBranchLedgerValidator(gate);

      ChainDbReorgExecutor.ExecReport first =
          executor.executeReport(chain.get(3).headerHash(), extended);
      assertEquals(ChainSelection.Outcome.SWITCHED, first.outcome());
      assertEquals(2, first.chunkBlocks(), "the chunk is cut at the boundary");
      assertEquals(5, db.tip().orElseThrow().blockNo(), "only the leading leg is adopted");

      List<BlockHeader> rest = new ArrayList<>(extended);
      ChainDbReorgExecutor.ExecReport second =
          executor.executeReport(chain.get(3).headerHash(), rest);
      assertEquals(ChainSelection.Outcome.SWITCHED, second.outcome());
      assertEquals(7, db.tip().orElseThrow().blockNo(), "the next call resumes at the new tip");
      assertEquals(List.of(2, 2), gate.judged, "every adopted block was part of a judged leg");
    }
  }
}
