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
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD53: the executor derived {@code forwardExtend} from the tip it read before the body fetch. The
 * forge is not under the selection monitor, so a block it landed on our tip during that fetch made
 * the live view one block ahead of the common ancestor, and the branch ledger gate was told "the
 * live view IS the ancestor view" and judged the chunk against the wrong state. It is now decided
 * against the tip at the gate.
 */
final class Regression_zd53_forward_extend_is_decided_at_the_gate {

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

  /** Records the {@code forwardExtend} the gate was handed, and accepts the chunk. */
  private static final class Gate implements ChainDbReorgExecutor.BranchLedgerValidator {
    final List<Boolean> forwardExtends = new ArrayList<>();

    @Override
    public Verdict validate(boolean forwardExtend, List<ReorgCoordinator.ForkBlock> branch) {
      forwardExtends.add(forwardExtend);
      return Verdict.valid();
    }
  }

  private static ChainDbReorgExecutor.ExecReport run(
      Path dir, Gate gate, boolean forgeLandsDuringFetch) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      db.addBlock(ours(0));
      db.addBlock(ours(1));
      BlockHeader h2 = header(2, 1, hash(1)); // the network block extending our tip (block 1)
      ChainDbReorgExecutor.BranchBuilder builder =
          headers -> {
            if (forgeLandsDuringFetch) {
              db.addBlock(ours(2)); // our forge lands on the tip while the bodies fetch
            }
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
      executor.setBranchLedgerValidator(gate);
      return executor.executeReport(hash(1), List.of(h2));
    }
  }

  @Test
  void anUndisturbedForwardExtensionIsJudgedAsOne(@TempDir Path dir) {
    Gate gate = new Gate();

    run(dir, gate, false);

    assertEquals(List.of(true), gate.forwardExtends, "the live view is the ancestor view");
  }

  @Test
  void aForgeThatLandedDuringTheFetchMakesItABelowTipBranch(@TempDir Path dir) {
    Gate gate = new Gate();

    run(dir, gate, true);

    assertEquals(
        List.of(false),
        gate.forwardExtends,
        "the live tip is one block above the ancestor: the gate must reconstruct, not read live");
  }
}
