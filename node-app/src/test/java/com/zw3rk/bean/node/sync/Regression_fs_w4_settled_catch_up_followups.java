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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.SettledCatchUpWiring;
import com.zw3rk.bean.node.sync.FastSyncTestSupport.RecordingSink;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Workstream W4, small follow-ups of the supervisor's round-3 review. */
final class Regression_fs_w4_settled_catch_up_followups {

  private static final byte[] SNAPSHOT_HASH = SyntheticConwayChain.filled(32, 0xB0);
  private static final Point SNAPSHOT = Point.at(100, SNAPSHOT_HASH);
  private static final UnaryOperator<String> NO_ENV = name -> null;

  private static SettledCatchUpBoot.Settings on() {
    return new SettledCatchUpBoot.Settings(
        name -> SettledCatchUpBoot.PROPERTY.equals(name) ? "true" : null, NO_ENV, 1_000L);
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

  private static List<byte[]> blocks(int n) {
    List<byte[]> out = new ArrayList<>();
    byte[] prev = SNAPSHOT_HASH;
    for (int i = 0; i < n; i++) {
      byte[] b =
          SyntheticConwayChain.block(
              i + 1, 101 + i, prev, 0x30 + i, SyntheticConwayChain.filled(32, 0xA0), 3);
      out.add(b);
      prev = SyntheticConwayChain.hashOf(b);
    }
    return out;
  }

  private static SettledCatchUpBoot.Deps deps(ChainDb db) {
    return new SettledCatchUpBoot.Deps(
        List.of("127.0.0.1:1", "127.0.0.1:2"),
        FastSyncTestSupport.MAGIC,
        21600,
        8,
        SNAPSHOT,
        db,
        false,
        () -> true,
        null,
        2,
        new SettledCatchUpStore.Checks(
            null, null, null, SettledCatchUpWiring.applier(db, new RecordingSink())),
        tip -> true,
        600_000L);
  }

  /** An engine that stores a batch and then throws, as a fetch fault in the middle of a pass. */
  private static final class ThrowingEngine implements SettledCatchUpBoot.CatchUpEngine {
    @Override
    public TurboResidueCatchUp.Result run(SyncStore store, Point snapshotPoint) {
      store.applyAndStore(blocks(3));
      throw new IllegalStateException("fetch fault");
    }

    @Override
    public boolean confirm(Point boundary) {
      return true;
    }
  }

  @Test
  void aStageThatThrowsAfterStoringReportsAndCountsTheBlocksItStored(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain")), 2160)) {
      long before = SettledCatchUpMetrics.blockCount();
      SettledCatchUpBoot.Report report =
          SettledCatchUpBoot.run("multi-peer", () -> deps(db), on(), cfg -> new ThrowingEngine());
      assertEquals(SettledCatchUpMetrics.Reason.ERROR, report.fallbackReason());
      assertEquals(
          3, report.blocksStored(), "the report carries the blocks stored before the fault");
      assertTrue(report.ran(), "blocks were stored, so the stage ran");
      assertEquals(before + 3, SettledCatchUpMetrics.blockCount(), "and the counter has them");
    }
  }

  @Test
  void aBootWithNoSnapshotIsOneInfoLineAndNoFallbackCount() {
    // Plan 3.4: with the switch on and no snapshot (Leios) the stage says so once, at INFO. It
    // is not a fallback: nothing went wrong.
    long before = SettledCatchUpMetrics.fallbackCount(SettledCatchUpMetrics.Reason.UNWIRED);
    String log =
        stderrOf(
            () -> {
              SettledCatchUpBoot.Report report =
                  SettledCatchUpBoot.run("multi-peer", () -> null, on(), cfg -> null);
              assertFalse(report.ran());
            });
    assertFalse(log.contains("WARNING"), "a boot without a snapshot is not a warning: " + log);
    assertEquals(
        before,
        SettledCatchUpMetrics.fallbackCount(SettledCatchUpMetrics.Reason.UNWIRED),
        "and it is not counted as a fallback");
  }

  @Test
  void theDoneLineCarriesTheRefusalCountsAndNoWitnessCount(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain")), 2160)) {
      SettledCatchUpStore store =
          new SettledCatchUpStore(db, SNAPSHOT, deps(db).checks(), p -> true, () -> null, () -> {});
      String line = TurboResidueCatchUp.doneLine(1, 4, 3, store);
      assertTrue(line.contains("headerRefused=0"), line);
      assertTrue(line.contains("bodyRefused=0"), line);
      assertTrue(line.contains("ledgerRefused=0"), line);
      assertFalse(line.contains("witnessViol"), line);
    }
  }

  @Test
  void thePeerPoolKeepsTheOperatorsOrder() {
    List<String> listed = List.of("z:1", "a:2", "m:3", "b:4", "y:5", "c:6");
    AdaptivePeerPool<String> pool = new AdaptivePeerPool<>(listed);
    assertEquals(listed, pool.candidates());
    pool.add(List.of("q:7", "a:2", "d:8"));
    assertEquals(
        List.of("z:1", "a:2", "m:3", "b:4", "y:5", "c:6", "q:7", "d:8"), pool.candidates());
  }
}
