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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.node.SettledCatchUpWiring;
import com.zw3rk.bean.node.sync.FastSyncTestSupport.RecordingSink;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Workstream FS-W4, round 8: the stage is never a boot dependency. Whatever the handoff does after
 * the engine stored blocks, a RuntimeException is one counted WARNING and the follower takes over;
 * an Error still ends the boot. A handoff with no quorum tip to bound it is refused.
 */
final class Regression_fs_w4_settled_catch_up_handoff_failure {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0xA0);
  private static final byte[] SNAPSHOT_HASH = SyntheticConwayChain.filled(32, 0xB0);
  private static final Point SNAPSHOT = Point.at(100, SNAPSHOT_HASH);

  private static List<byte[]> blocks(int n) {
    List<byte[]> out = new ArrayList<>();
    byte[] prev = SNAPSHOT_HASH;
    for (int i = 0; i < n; i++) {
      byte[] b = SyntheticConwayChain.block(i + 1, 101 + i, prev, 0x30 + i, ISSUER, 3);
      out.add(b);
      prev = SyntheticConwayChain.hashOf(b);
    }
    return out;
  }

  /** Stores {@code n} blocks; publishes a quorum tip at {@code quorumBlockNo} unless negative. */
  private static SettledCatchUpBoot.CatchUpEngine engine(
      TurboResidueCatchUp.Config cfg, long quorumBlockNo, int n) {
    return new SettledCatchUpBoot.CatchUpEngine() {
      @Override
      public TurboResidueCatchUp.Result run(SyncStore store, Point snapshotPoint) {
        if (quorumBlockNo >= 0) {
          cfg.guards()
              .quorumTipSink()
              .accept(
                  new Tip(Point.at(900, SyntheticConwayChain.filled(32, 0x44)), quorumBlockNo));
        }
        store.applyAndStore(blocks(n));
        return new TurboResidueCatchUp.Result(true, 0, n, n, null);
      }

      @Override
      public boolean confirm(Point boundary) {
        return true;
      }
    };
  }

  private static SettledCatchUpBoot.Deps deps(ChainDb db, SettledCatchUpBoot.Handoff handoff) {
    return new SettledCatchUpBoot.Deps(
        List.of("127.0.0.1:1", "127.0.0.1:2"),
        FastSyncTestSupport.MAGIC,
        21600,
        8,
        SNAPSHOT,
        db,
        false,
        () -> true,
        slot -> {},
        2,
        new SettledCatchUpStore.Checks(
            null, null, null, SettledCatchUpWiring.applier(db, new RecordingSink())),
        handoff,
        600_000L);
  }

  private static SettledCatchUpBoot.Settings on() {
    return new SettledCatchUpBoot.Settings(
        name -> SettledCatchUpBoot.PROPERTY.equals(name) ? "true" : null, name -> null, 1_000L);
  }

  private static String stderrOf(Runnable call) {
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    PrintStream saved = System.err;
    try {
      System.setErr(new PrintStream(err, true));
      call.run();
    } finally {
      System.setErr(saved);
    }
    return err.toString();
  }

  private static int count(String text, String what) {
    int n = 0;
    for (int i = text.indexOf(what); i >= 0; i = text.indexOf(what, i + 1)) {
      n++;
    }
    return n;
  }

  private void assertCountedFallback(
      Path dir, SettledCatchUpBoot.Handoff handoff, String reason, String mention) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain")), 2160)) {
      SettledCatchUpBoot.Deps d = deps(db, handoff);
      long before = SettledCatchUpMetrics.fallbackCount(reason);
      SettledCatchUpBoot.Report[] report = new SettledCatchUpBoot.Report[1];
      String log =
          stderrOf(
              () ->
                  report[0] =
                      SettledCatchUpBoot.run(
                          "multi-peer", () -> d, on(), cfg -> engine(cfg, 11, 3)));
      assertNotNull(report[0].fallbackReason(), "a thrown handoff is an early end: " + report[0]);
      assertEquals(reason, report[0].fallbackReason());
      assertEquals(3, report[0].blocksStored(), "the stored blocks are reported");
      assertEquals(before + 1, SettledCatchUpMetrics.fallbackCount(reason));
      assertEquals(1, count(log, "WARNING"), "one WARNING: " + log);
      assertTrue(log.contains(mention), log);
    }
  }

  @Test
  void aHandoffThatThrowsIllegalStateIsACountedFallback(@TempDir Path dir) {
    assertCountedFallback(
        dir,
        tip -> {
          throw new IllegalStateException("durability read-back failed (torn write)");
        },
        SettledCatchUpMetrics.Reason.CHECKPOINT_REFUSED,
        "torn write");
  }

  @Test
  void aHandoffThatThrowsUncheckedIoIsACountedFallback(@TempDir Path dir) {
    assertCountedFallback(
        dir,
        tip -> {
          throw new UncheckedIOException(new IOException("disk full"));
        },
        SettledCatchUpMetrics.Reason.CHECKPOINT_REFUSED,
        "disk full");
  }

  @Test
  void aHandoffThatThrowsAnErrorStillEndsTheBoot(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain")), 2160)) {
      SettledCatchUpBoot.Deps d =
          deps(
              db,
              tip -> {
                throw new OutOfMemoryError("heap");
              });
      assertThrows(
          OutOfMemoryError.class,
          () -> SettledCatchUpBoot.run("multi-peer", () -> d, on(), cfg -> engine(cfg, 11, 3)));
    }
  }

  @Test
  void aHandoffWithNoQuorumTipWritesNoCheckpoint(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain")), 2160)) {
      List<Point> handoffs = new ArrayList<>();
      SettledCatchUpBoot.Deps d =
          deps(
              db,
              tip -> {
                handoffs.add(tip);
                return true;
              });
      long before = SettledCatchUpMetrics.fallbackCount(SettledCatchUpMetrics.Reason.NO_TIP_QUORUM);
      SettledCatchUpBoot.Report report =
          SettledCatchUpBoot.run("multi-peer", () -> d, on(), cfg -> engine(cfg, -1, 3));
      assertEquals(SettledCatchUpMetrics.Reason.NO_TIP_QUORUM, report.fallbackReason());
      assertEquals(3, report.blocksStored());
      assertTrue(handoffs.isEmpty(), "no checkpoint without a quorum tip to bound it");
      assertEquals(
          before + 1,
          SettledCatchUpMetrics.fallbackCount(SettledCatchUpMetrics.Reason.NO_TIP_QUORUM));
    }
  }
}
