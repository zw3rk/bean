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
import static org.junit.jupiter.api.Assertions.assertFalse;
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
 * wbfork: Bean producers on the major-8 workbench profiles never adopt each other's blocks.
 *
 * <p>Phase-3b evidence (plutus-secp-ecdsa legs, cut 31d690338): two same-slot leaders at slot 50
 * each forge their own block 0 on genesis; every follow tick then refuses the peer's chain with
 * {@code REJECTED_TOO_DEEP} at ancestor block -1, depth 1 vs k=3 — a sub-k rollback to Origin
 * that upstream accepts (rollback to origin is legal; only forks deeper than k are refused). The
 * cluster splits into one private fork per node and never heals.
 *
 * <p>Root cause: the production {@link ChainDb} is built with the owner-gated admission posture
 * off ({@code enforceExactChainExtensions=false}), and that constructor nulls {@code
 * bootstrapParent} — so {@code isGenesisBootstrapped()} is always false in production even on a
 * snapshot-less genesis boot, and the store refuses every Origin-anchored rollback. The unit
 * harnesses pass an explicit origin parent, which is why the round-8 origin-adopt path passes in
 * tests but never in the field.
 *
 * <p>These tests pin the failing rule at the production constructor shape: origin placeholder as
 * the verified anchor, admission posture off.
 */
final class Regression_wbfork_major8_cross_adoption {

  private static byte[] hashV(int n, int variant) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = (byte) variant;
    return h;
  }

  private static BlockHeader forkHeader(int n, int variant, byte[] prev, long slot) {
    byte[] raw = new byte[] {(byte) n, (byte) variant, 0x5A};
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        n,
        slot,
        prev,
        new byte[28],
        new byte[64],
        0L,
        new byte[32],
        0L,
        9L,
        0L,
        raw);
  }

  private static ChainDb.Block toBlock(BlockHeader h, byte[] body) {
    return new ChainDb.Block(
        h.blockNo(), h.slot(), h.headerHash(), h.prevHash(), h.rawHeader(), body);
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

  /**
   * The production constructor shape: snapshot-less genesis boot (origin placeholder as the
   * verified anchor) with the owner-gated admission posture off — exactly what FullNodeMain wires
   * in the workbench. Note the admission parent is nulled by that posture (by design); the
   * anchor position is not.
   */
  private static ChainDb productionStore(java.nio.file.Path dir) {
    return productionStore(dir, new ChainExtension.Parent(-1, -1, new byte[0]));
  }

  private static ChainDb productionStore(
      java.nio.file.Path dir, ChainExtension.Parent verifiedAnchor) {
    return new ChainDb(
        new ImmutableDb(dir.resolve("immutable")),
        3,
        dir.resolve("volatile-fragment"),
        (block, expectedParent) -> true,
        verifiedAnchor,
        false,
        (thread, failure) -> {});
  }

  /**
   * Positive (the failing rule): the production shape — our own block 0 (slot 50, empty prev, as
   * forged on a cold genesis boot) loses the equal-height tiebreak to the peer's competing block
   * 0, and the store rolls back to Origin to adopt it. Depth 1 &lt;= k=3, nothing settled:
   * upstream accepts this, and the round-8 intent says the same.
   */
  @Test
  void originSwitchAdoptsCompetingBlock0(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = productionStore(dir)) {
      BlockHeader ours = forkHeader(0, 0xA1, new byte[0], 50L);
      assertTrue(db.addBlock(toBlock(ours, new byte[] {0x01})), "our own block 0 is stored");
      BlockHeader peer = forkHeader(0, 0xB2, new byte[0], 50L);

      boolean switched =
          db.switchToFork(new byte[0], List.of(toBlock(peer, new byte[] {0x01})));

      assertTrue(switched, "a sub-k rollback to Origin adopts the peer's block 0");
      assertArrayEquals(
          peer.headerHash(), db.tip().orElseThrow().hash(), "the tip is the peer's block 0");
    }
  }

  /**
   * Positive at the executor layer (the exact failing rule): the Origin anchor resolves, the k
   * bound passes, bodies fetch, and the switch commits — outcome SWITCHED, not REJECTED_TOO_DEEP.
   */
  @Test
  void executorAdoptsOriginAnchoredPeerBlock0(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = productionStore(dir)) {
      RecordingSink sink = new RecordingSink();
      BlockHeader ours = forkHeader(0, 0xA1, new byte[0], 50L);
      assertTrue(db.addBlock(toBlock(ours, new byte[] {0x01})), "our own block 0 is stored");
      sink.applyBlock(new LedgerPoint(ours.slot(), ours.headerHash()), new byte[0]);
      BlockHeader peer = forkHeader(0, 0xB2, new byte[0], 50L);

      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(db, new ReorgCoordinator(db, sink), REAL_BUILDER);
      executor.setAllowOriginAncestor(true);
      // Production runs with the ENFORCE ledger gate installed, which accepts this branch
      // (it judges the peer block against the genesis state, exactly as on the wedged nodes,
      // where the gate never refused). The stub below pins that shape: consulted, accepts.
      java.util.concurrent.atomic.AtomicReference<LedgerPoint> judgedAncestor =
          new java.util.concurrent.atomic.AtomicReference<>();
      executor.setBranchLedgerValidator(
          new ChainDbReorgExecutor.BranchLedgerValidator() {
            @Override
            public ChainDbReorgExecutor.BranchLedgerValidator.Verdict validate(
                LedgerPoint ancestor,
                boolean forwardExtend,
                List<ReorgCoordinator.ForkBlock> branch) {
              judgedAncestor.set(ancestor);
              return ChainDbReorgExecutor.BranchLedgerValidator.Verdict.valid();
            }

            @Override
            public ChainDbReorgExecutor.BranchLedgerValidator.Verdict validate(
                boolean forwardExtend, List<ReorgCoordinator.ForkBlock> branch) {
              return ChainDbReorgExecutor.BranchLedgerValidator.Verdict.valid();
            }
          });
      ChainDbReorgExecutor.ExecReport report = executor.executeReport(new byte[0], List.of(peer));
      assertEquals(
          LedgerPoint.ORIGIN, judgedAncestor.get(), "the gate judges from the Origin ancestor");

      assertEquals(
          ChainSelection.Outcome.SWITCHED,
          report.outcome(),
          "depth 1 <= k=3 to Origin switches (got ancestor="
              + report.ancestorBlockNo()
              + " stored="
              + report.ancestorStored()
              + " depth="
              + report.rollbackDepth()
              + " fetched="
              + report.bodiesFetched()
              + ")");
      assertArrayEquals(
          peer.headerHash(), db.tip().orElseThrow().hash(), "the tip is the peer's block 0");
    }
  }

  /**
   * Negative: the k bound still applies to Origin — once our own fork grew past k, the
   * genesis-rooted switch is refused exactly as before (no weakening of the depth check).
   */
  @Test
  void originSwitchRefusedPastK(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = productionStore(dir)) {
      byte[] prev = new byte[0];
      for (int n = 0; n <= 3; n++) {
        BlockHeader h = forkHeader(n, 0xA1, prev, 50L + n);
        assertTrue(db.addBlock(toBlock(h, new byte[] {0x01})), "our block " + n + " is stored");
        prev = h.headerHash();
      }
      // Our tip is block 3: rollback to Origin is depth 4 > k=3. The bound is measured from
      // the maximum observed tip (high-water mark), not the current tip, per rollbackDepthExceedsK.
      BlockHeader peer = forkHeader(0, 0xB2, new byte[0], 50L);

      boolean switched =
          db.switchToFork(new byte[0], List.of(toBlock(peer, new byte[] {0x01})));

      assertFalse(switched, "a past-k rollback to Origin stays refused");
      assertEquals(3, db.tip().orElseThrow().blockNo(), "our chain stands");
    }
  }

  /**
   * Negative: the first block of an Origin fork is held to exact succession against the
   * verified anchor — an inflated block number is refused even though the ancestor itself is
   * a legal Origin target (new arm), and a non-empty prev hash is refused by the linkage
   * check that predates the fix. Without the first check, a peer's block claiming a false
   * height would inherit it for fork choice.
   */
  @Test
  void originSwitchRefusesMalformedFirstBlock(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = productionStore(dir)) {
      BlockHeader ours = forkHeader(0, 0xA1, new byte[0], 50L);
      assertTrue(db.addBlock(toBlock(ours, new byte[] {0x01})), "our own block 0 is stored");
      BlockHeader inflated = forkHeader(500, 0xB2, new byte[0], 50L);

      boolean switched =
          db.switchToFork(new byte[0], List.of(toBlock(inflated, new byte[] {0x01})));

      assertFalse(switched, "an Origin fork opening at block 500 is refused");
      assertArrayEquals(
          ours.headerHash(), db.tip().orElseThrow().hash(), "our chain stands");
    }
    try (ChainDb db = productionStore(dir.resolve("detached"))) {
      BlockHeader ours = forkHeader(0, 0xA1, new byte[0], 50L);
      assertTrue(db.addBlock(toBlock(ours, new byte[] {0x01})), "our own block 0 is stored");
      BlockHeader dangling = forkHeader(0, 0xB2, hashV(9, 9), 50L);

      boolean switched =
          db.switchToFork(new byte[0], List.of(toBlock(dangling, new byte[] {0x01})));

      assertFalse(switched, "an Origin fork with a non-empty prev hash is refused");
      assertArrayEquals(
          ours.headerHash(), db.tip().orElseThrow().hash(), "our chain stands");
    }
  }

  /**
   * Negative: a snapshot-booted store (verified anchor is a snapshot tip, not Origin) still
   * refuses the Origin rollback — the fix must not open a rollback below the snapshot base.
   */
  @Test
  void originSwitchRefusedOnSnapshotBoot(@TempDir java.nio.file.Path dir) {
    ChainExtension.Parent snapshotTip = new ChainExtension.Parent(51922, 440000, hashV(7, 1));
    try (ChainDb db = productionStore(dir, snapshotTip)) {
      BlockHeader ours = forkHeader(51923, 0xA1, snapshotTip.hash(), 440010L);
      assertTrue(db.addBlock(toBlock(ours, new byte[] {0x01})), "our block is stored");
      BlockHeader peer = forkHeader(0, 0xB2, new byte[0], 50L);

      boolean switched =
          db.switchToFork(new byte[0], List.of(toBlock(peer, new byte[] {0x01})));

      assertFalse(switched, "a snapshot base never rolls back to Origin");
    }
  }
}
