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
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * CON-17 follow-up — {@code restoreDisplaced} re-checks the commit guard atomically with the
 * restore switch. After a rejected-first-block switch returns (monitors released, store tip = the
 * common ancestor), a locally forged block may land on the ancestor before the restore re-acquires
 * the store. The old unguarded 4-arg {@code reorg} then truncated the forge and replaced it with
 * the displaced chain without the CON-17 commit guard or the equal-height VRF tie-break. The fixed
 * restore aborts benignly when the live tip is longer or of equal height, and only puts our chain
 * back when nothing landed or the landed fork is strictly shorter.
 */
final class Regression_sec_con17_restore_guard {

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

  /** A locally forged block on {@code prev}: the same height a real forge would claim. */
  private static ChainDb.Block forgedBlock(long blockNo, long slot, byte[] prev, int variant) {
    byte[] h = hashV((int) blockNo, variant);
    return new ChainDb.Block(blockNo, slot, h, prev, new byte[] {(byte) 0xF1}, new byte[] {0x0F});
  }

  private static class NoopSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  private static ChainDbReorgExecutor executor(ChainDb db) {
    return new ChainDbReorgExecutor(
        db,
        new ReorgCoordinator(db, new NoopSink()),
        headers -> Optional.empty(),
        false,
        512,
        4L * 1024 * 1024);
  }

  private static ReorgCoordinator.RejectedBlock rejectedAt(LedgerPoint point) {
    return new ReorgCoordinator.RejectedBlock(0, point, new RuntimeException("rejected"));
  }

  @Test
  void anEqualHeightForgeInTheWindowIsNotClobbered(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      db.addBlock(mainBlock(0));
      db.addBlock(mainBlock(1));
      db.addBlock(mainBlock(2));
      StoredBlock displaced2 = db.get(hash(2)).orElseThrow();
      // The rejected-first-block window closes with the store back at the ancestor; a forge lands
      // on it at the same height as our displaced chain.
      assertTrue(db.rollbackTo(hash(1)));
      byte[] forgedHash = hashV(2, 9);
      assertTrue(
          db.addBlock(forgedBlock(2, 250, hash(1), 9)), "the forged block links onto the ancestor");

      executor(db)
          .restoreDisplaced(
              hash(1),
              new LedgerPoint(100, hash(1)),
              List.of(displaced2),
              rejectedAt(new LedgerPoint(200, hashV(2, 1))));

      assertArrayEquals(
          forgedHash,
          db.tip().orElseThrow().hash(),
          "an equal-height forged chain is not rolled back without the VRF tie-break");
    }
  }

  @Test
  void aStrictlyShorterForkDoesNotBlockTheRestore(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      for (int i = 0; i <= 3; i++) {
        db.addBlock(mainBlock(i));
      }
      StoredBlock displaced2 = db.get(hash(2)).orElseThrow();
      StoredBlock displaced3 = db.get(hash(3)).orElseThrow();
      assertTrue(db.rollbackTo(hash(1)));
      assertTrue(db.addBlock(forgedBlock(2, 250, hash(1), 9)));

      executor(db)
          .restoreDisplaced(
              hash(1),
              new LedgerPoint(100, hash(1)),
              List.of(displaced2, displaced3),
              rejectedAt(new LedgerPoint(200, hashV(2, 1))));

      assertArrayEquals(
          hash(3), db.tip().orElseThrow().hash(), "longest-chain still prefers our chain");
    }
  }

  @Test
  void anUndisturbedRestorePutsOurChainBack(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      for (int i = 0; i <= 3; i++) {
        db.addBlock(mainBlock(i));
      }
      StoredBlock displaced2 = db.get(hash(2)).orElseThrow();
      StoredBlock displaced3 = db.get(hash(3)).orElseThrow();
      assertTrue(db.rollbackTo(hash(1)));

      executor(db)
          .restoreDisplaced(
              hash(1),
              new LedgerPoint(100, hash(1)),
              List.of(displaced2, displaced3),
              rejectedAt(new LedgerPoint(200, hashV(2, 1))));

      assertArrayEquals(hash(3), db.tip().orElseThrow().hash(), "our chain is put back");
    }
  }

  @Test
  void theGuardOnlyBlocksALongerOrEqualLiveTip() {
    byte[] ancestor = hash(1);
    // Empty tip: pathological; let the switch refuse (loud) rather than launder into an abort.
    assertTrue(
        ChainDbReorgExecutor.restoreGuardAllows(Optional.empty(), ancestor, 3),
        "an empty tip proceeds to the refusing switch");
    // Still at the ancestor: nothing landed.
    assertTrue(
        ChainDbReorgExecutor.restoreGuardAllows(
            Optional.of(new StoredBlock(1, 100, ancestor, new byte[0], new byte[0])), ancestor, 3),
        "a tip still at the ancestor restores");
    // Strictly shorter fork: longest-chain prefers ours.
    assertTrue(
        ChainDbReorgExecutor.restoreGuardAllows(
            Optional.of(new StoredBlock(2, 250, hashV(2, 9), new byte[0], new byte[0])),
            ancestor,
            3),
        "a strictly shorter landed fork does not block the restore");
    // Equal height or longer: may be the rightful head; abort benignly.
    assertFalse(
        ChainDbReorgExecutor.restoreGuardAllows(
            Optional.of(new StoredBlock(3, 250, hashV(3, 9), new byte[0], new byte[0])),
            ancestor,
            3),
        "an equal-height live tip aborts");
    assertFalse(
        ChainDbReorgExecutor.restoreGuardAllows(
            Optional.of(new StoredBlock(4, 400, hashV(4, 9), new byte[0], new byte[0])),
            ancestor,
            3),
        "a longer live tip aborts");
  }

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

  @Test
  void aRejectedFirstBlockStillRestoresEndToEnd(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      for (int i = 0; i <= 3; i++) {
        db.addBlock(mainBlock(i));
      }
      // A strictly longer candidate fork off block 1 whose first block the sink rejects.
      List<BlockHeader> branch = new ArrayList<>();
      byte[] prev = hash(1);
      for (int n = 2; n <= 4; n++) {
        BlockHeader h = forkHeader(n, 1, prev);
        branch.add(h);
        prev = h.headerHash();
      }
      AtomicBoolean thrown = new AtomicBoolean();
      BlockSink rejecting =
          new NoopSink() {
            @Override
            public void applyBlock(LedgerPoint point, byte[] rawBlock) {
              if (thrown.compareAndSet(false, true)) {
                throw new RuntimeException("rejected first branch block");
              }
            }
          };
      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(
              db,
              new ReorgCoordinator(db, rejecting),
              headers -> {
                List<ReorgCoordinator.ForkBlock> out = new ArrayList<>();
                for (BlockHeader h : headers) {
                  byte[] hashBytes = h.headerHash();
                  ChainDb.Block stored =
                      new ChainDb.Block(
                          h.blockNo(),
                          h.slot(),
                          hashBytes,
                          h.prevHash(),
                          h.rawHeader(),
                          new byte[] {0x01});
                  out.add(
                      new ReorgCoordinator.ForkBlock(
                          stored, new LedgerPoint(h.slot(), hashBytes), new byte[] {0x02}));
                }
                return Optional.of(out);
              },
              false,
              512,
              4L * 1024 * 1024);

      ChainDbReorgExecutor.ExecReport report = executor.executeReport(hash(1), branch, () -> true);

      assertEquals(
          ChainSelection.Outcome.REJECTED_INVALID, report.outcome(), "the branch block is refused");
      assertArrayEquals(
          hash(3), db.tip().orElseThrow().hash(), "our own chain is put back afterwards");
    }
  }

  /**
   * E21 (T4): the restore guard under a RACING forge thread. The store sits at the ancestor (the
   * rejected-first-block window) and a forge appends an equal-height block on it while {@code
   * restoreDisplaced} runs. The guard is evaluated atomically with the switch (inside {@code
   * ChainDb.switchToForkGuarded}, no longer under a coordinator-held store monitor), so exactly one
   * of two things happens: the forge landed first (the guard sees an equal-height tip and aborts:
   * the forged block is the tip) or the restore won (our chain is the tip and the forged block can
   * no longer link). Never both a landed forge and our chain.
   */
  @Test
  @org.junit.jupiter.api.Timeout(180)
  void aRacingForgeIsEitherKeptByTheGuardOrRefusedAfterTheRestore(@TempDir java.nio.file.Path dir)
      throws Exception {
    for (int iteration = 0; iteration < 150; iteration++) {
      java.nio.file.Path d = dir.resolve("it" + iteration);
      try (ChainDb db = new ChainDb(new ImmutableDb(d.resolve("immutable")), 100)) {
        db.addBlock(mainBlock(0));
        db.addBlock(mainBlock(1));
        db.addBlock(mainBlock(2));
        StoredBlock displaced2 = db.get(hash(2)).orElseThrow();
        assertTrue(db.rollbackTo(hash(1)));
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<Boolean> appended =
            new java.util.concurrent.atomic.AtomicReference<>();
        Thread forge =
            new Thread(
                () -> {
                  try {
                    go.await();
                  } catch (InterruptedException e) {
                    return;
                  }
                  appended.set(db.addBlock(forgedBlock(2, 250, hash(1), 9)));
                });
        forge.start();
        go.countDown();

        executor(db)
            .restoreDisplaced(
                hash(1),
                new LedgerPoint(100, hash(1)),
                List.of(displaced2),
                rejectedAt(new LedgerPoint(200, hashV(2, 1))));
        forge.join(30_000);

        if (Boolean.TRUE.equals(appended.get())) {
          assertArrayEquals(
              hashV(2, 9),
              db.tip().orElseThrow().hash(),
              "iteration " + iteration + ": a landed equal-height forge is not clobbered");
        } else {
          assertArrayEquals(
              hash(2),
              db.tip().orElseThrow().hash(),
              "iteration " + iteration + ": the restore won, so our chain is back");
        }
      }
    }
  }
}
