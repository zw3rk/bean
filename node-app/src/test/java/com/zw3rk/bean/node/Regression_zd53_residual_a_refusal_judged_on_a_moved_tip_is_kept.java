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

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD53 residual (refusal): {@code forwardExtend} is decided against the tip just before the gate, but a forge
 * can still land on the tip between that read, the gate's pin/judge, and the store switch. The
 * pinned (or judged) state is then the wrong one. The guarded switch now re-checks that the tip is
 * still the ancestor and aborts to KEPT with nothing mutated.
 */
final class Regression_zd53_residual_a_refusal_judged_on_a_moved_tip_is_kept {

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

  private static final class Sink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  /** Optionally lands our forge on the tip INSIDE the gate call (after forwardExtend was read). */
  private static final class Gate implements ChainDbReorgExecutor.BranchLedgerValidator {
    final List<Boolean> forwardExtends = new ArrayList<>();
    final ChainDb db;
    final boolean forgeInsideGate;

    Gate(ChainDb db, boolean forgeInsideGate) {
      this.db = db;
      this.forgeInsideGate = forgeInsideGate;
    }

    @Override
    public Verdict validate(boolean forwardExtend, List<ReorgCoordinator.ForkBlock> branch) {
      forwardExtends.add(forwardExtend);
      if (forgeInsideGate) {
        db.addBlock(ours(2));
      }
      return new Verdict(Decision.INVALID, true, "refused");
    }
  }

  private record Run(ChainDbReorgExecutor.ExecReport report, byte[] tipHash) {}

  private static Run run(Path dir, boolean forgeInsideGate) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      db.addBlock(ours(0));
      db.addBlock(ours(1));
      BlockHeader h2 = header(2, 1, hash(1)); // the network block extending our tip (block 1)
      ChainDbReorgExecutor.BranchBuilder builder =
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
      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(
              db,
              new ReorgCoordinator(db, new Sink()),
              builder,
              false,
              512,
              4L << 20,
              1L << 20,
              null);
      Gate gate = new Gate(db, forgeInsideGate);
      executor.setBranchLedgerValidator(gate);
      ChainDbReorgExecutor.ExecReport report = executor.executeReport(hash(1), List.of(h2));
      assertEquals(List.of(true), gate.forwardExtends, "precondition: judged as a forward extend");
      return new Run(report, db.tip().orElseThrow().hash());
    }
  }

  /** (-) The tip moved during the judge and the verdict refused: KEPT, not REJECTED_INVALID. */
  @Test
  void aRefusalJudgedAfterTheTipMovedIsKept(@TempDir Path dir) {
    Run run = run(dir, true);

    assertEquals(ChainSelection.Outcome.KEPT, run.report().outcome());
    assertArrayEquals(hash(2), run.tipHash(), "our forged block was not rolled off");
  }

  /** (+) A refusal with the tip still at the ancestor is a genuine rejection. */
  @Test
  void aRefusalOnAnUndisturbedTipStaysRejected(@TempDir Path dir) {
    Run run = run(dir, false);

    assertEquals(ChainSelection.Outcome.REJECTED_INVALID, run.report().outcome());
    assertArrayEquals(hash(1), run.tipHash());
  }
}
