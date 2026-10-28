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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * CON-17 — the FOLLOW-5 commit guard is re-checked atomically with the store switch. The old
 * sequence ({@code commitGuard} → {@code displacedAbove} → {@code switchToFork} across separate
 * acquisitions) let a locally forged block land between the guard check and the switch: the fresh
 * forge was rolled back without the equal-height VRF tie-break, or omitted from {@code displaced}
 * and dropped by {@code restoreDisplaced}. A guard that fails at commit now aborts to KEPT with
 * nothing mutated.
 *
 * <p>The test models the race deterministically: the guard answers {@code true} at the pre-commit
 * check (the candidate is preferred) and {@code false} at commit (a forge landed meanwhile). The
 * fixed code aborts; the old code switched on the stale verdict.
 */
final class Regression_sec_con17_guarded_reorg_commit {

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

  private static final ChainDbReorgExecutor.BranchBuilder BUILDER =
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

  @Test
  void aGuardThatFailsAtCommitAbortsToKept(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      for (int i = 0; i <= 3; i++) {
        db.addBlock(mainBlock(i)); // our chain 0..3
      }
      // A strictly longer candidate fork off block 1: blocks 2a, 3a, 4a.
      List<BlockHeader> branch = new ArrayList<>();
      byte[] prev = hash(1);
      for (int n = 2; n <= 4; n++) {
        BlockHeader h = forkHeader(n, 1, prev);
        branch.add(h);
        prev = h.headerHash();
      }

      RecordingSink sink = new RecordingSink();
      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(
              db, new ReorgCoordinator(db, sink), BUILDER, false, 512, 4L * 1024 * 1024);

      // The guard holds at the pre-commit check, then a forge lands: at commit the candidate is
      // no longer preferred.
      AtomicInteger calls = new AtomicInteger();
      BooleanSupplier guard = () -> calls.getAndIncrement() == 0;

      ChainDbReorgExecutor.ExecReport report = executor.executeReport(hash(1), branch, guard);

      assertEquals(
          ChainSelection.Outcome.KEPT,
          report.outcome(),
          "a stale commit verdict aborts to KEPT instead of rolling back the fresh forge");
      assertEquals(3, db.tip().orElseThrow().blockNo(), "the store is untouched");
    }
  }

  @Test
  void aGuardThatHoldsAtCommitStillSwitches(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      for (int i = 0; i <= 3; i++) {
        db.addBlock(mainBlock(i));
      }
      List<BlockHeader> branch = new ArrayList<>();
      byte[] prev = hash(1);
      for (int n = 2; n <= 4; n++) {
        BlockHeader h = forkHeader(n, 1, prev);
        branch.add(h);
        prev = h.headerHash();
      }

      RecordingSink sink = new RecordingSink();
      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(
              db, new ReorgCoordinator(db, sink), BUILDER, false, 512, 4L * 1024 * 1024);

      ChainDbReorgExecutor.ExecReport report = executor.executeReport(hash(1), branch, () -> true);

      assertEquals(ChainSelection.Outcome.SWITCHED, report.outcome(), "no race: switch proceeds");
      assertEquals(4, db.tip().orElseThrow().blockNo());
    }
  }

  /**
   * E21 (T4): the CON-17 property under a RACING forge thread, now that the coordinator no longer
   * holds the store monitor around the sink fan-out (only {@code switchToForkGuarded} holds it, for
   * guard + probe + switch). A forge appends block 4 on our tip (3) while a candidate is committed
   * through the real "candidate still strictly longer than the live tip" guard. Either the forge
   * landed first (the guard sees height 4 and aborts to KEPT; the fresh forge survives), or the
   * switch won (the forge's block no longer links and is refused). A forge that was appended AND
   * rolled off by a switch is the old race.
   */
  @Test
  @org.junit.jupiter.api.Timeout(180)
  void aRacingForgeIsNeverRolledOffWithoutTheGuardSeeingIt(@TempDir java.nio.file.Path dir)
      throws Exception {
    for (int iteration = 0; iteration < 150; iteration++) {
      java.nio.file.Path d = dir.resolve("it" + iteration);
      try (ChainDb db = new ChainDb(new ImmutableDb(d.resolve("immutable")), 100)) {
        for (int i = 0; i <= 3; i++) {
          db.addBlock(mainBlock(i));
        }
        List<BlockHeader> branch = new ArrayList<>();
        byte[] prev = hash(1);
        for (int n = 2; n <= 4; n++) {
          BlockHeader h = forkHeader(n, 1, prev);
          branch.add(h);
          prev = h.headerHash();
        }
        ChainDbReorgExecutor executor =
            new ChainDbReorgExecutor(
                db,
                new ReorgCoordinator(db, new RecordingSink()),
                BUILDER,
                false,
                512,
                4L * 1024 * 1024);
        BooleanSupplier strictlyLonger = () -> db.tip().orElseThrow().blockNo() < 4;
        ChainDb.Block forged =
            new ChainDb.Block(4, 450, hashV(4, 7), hash(3), new byte[] {0x7F}, new byte[] {0x0F});
        CountDownLatch go = new CountDownLatch(1);
        AtomicReference<Boolean> appended = new AtomicReference<>();
        Thread forge =
            new Thread(
                () -> {
                  try {
                    go.await();
                  } catch (InterruptedException e) {
                    return;
                  }
                  appended.set(db.addBlock(forged));
                });
        forge.start();
        go.countDown();
        ChainDbReorgExecutor.ExecReport report =
            executor.executeReport(hash(1), branch, strictlyLonger);
        forge.join(30_000);
        if (Boolean.TRUE.equals(appended.get())) {
          assertEquals(
              ChainSelection.Outcome.KEPT,
              report.outcome(),
              "iteration " + iteration + ": a landed forge must make the guard abort to KEPT");
          assertTrue(db.get(hashV(4, 7)).isPresent(), "the fresh forge survives");
        } else {
          assertEquals(ChainSelection.Outcome.SWITCHED, report.outcome(), "iteration " + iteration);
          assertTrue(db.get(hashV(4, 7)).isEmpty());
        }
      }
    }
  }

  /**
   * E21 (T4): the displaced snapshot is atomic with the switch under a racing forge. With an
   * always-true guard a forge that landed before the switch must be IN {@code displaced} (so {@code
   * restoreDisplaced} can put it back); one that did not land cannot link afterwards.
   */
  @Test
  @org.junit.jupiter.api.Timeout(180)
  void aRacingForgeIsAlwaysInTheDisplacedSnapshotOrRefused(@TempDir java.nio.file.Path dir)
      throws Exception {
    for (int iteration = 0; iteration < 150; iteration++) {
      java.nio.file.Path d = dir.resolve("it" + iteration);
      try (ChainDb db = new ChainDb(new ImmutableDb(d.resolve("immutable")), 100)) {
        for (int i = 0; i <= 3; i++) {
          db.addBlock(mainBlock(i));
        }
        List<ReorgCoordinator.ForkBlock> branch = new ArrayList<>();
        byte[] prev = hash(1);
        for (int n = 2; n <= 5; n++) {
          BlockHeader h = forkHeader(n, 1, prev);
          branch.addAll(BUILDER.build(List.of(h)).orElseThrow());
          prev = h.headerHash();
        }
        ReorgCoordinator coordinator = new ReorgCoordinator(db, new RecordingSink());
        ChainDb.Block forged =
            new ChainDb.Block(4, 450, hashV(4, 7), hash(3), new byte[] {0x7F}, new byte[] {0x0F});
        CountDownLatch go = new CountDownLatch(1);
        AtomicReference<Boolean> appended = new AtomicReference<>();
        Thread forge =
            new Thread(
                () -> {
                  try {
                    go.await();
                  } catch (InterruptedException e) {
                    return;
                  }
                  appended.set(db.addBlock(forged));
                });
        forge.start();
        go.countDown();
        ReorgCoordinator.GuardedSwitch g =
            coordinator.reorgReportingGuarded(
                hash(1),
                new LedgerPoint(100, hash(1)),
                branch,
                false,
                () -> true,
                () -> {
                  List<com.zw3rk.bean.storage.ImmutableDb.StoredBlock> above =
                      new ArrayList<>();
                  var n = db.next(hash(1));
                  while (n.isPresent()) {
                    above.add(n.get());
                    n = db.next(n.get().hash());
                  }
                  return above;
                });
        forge.join(30_000);
        assertTrue(g.result().switched());
        boolean inDisplaced =
            g.displaced().stream().anyMatch(b -> java.util.Arrays.equals(b.hash(), hashV(4, 7)));
        assertEquals(
            Boolean.TRUE.equals(appended.get()),
            inDisplaced,
            "iteration " + iteration + ": the forge landed iff it is in the displaced snapshot");
      }
    }
  }
}
