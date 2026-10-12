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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Workstream W4: the switch, the deprecated alias, and what the boot does with the outcome of the
 * stage (plan sections 3.2 and 3.4; review R1, R2, R6), over a stand-in fetch engine.
 */
final class Regression_fs_w4_settled_catch_up_boot {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0xA0);
  private static final byte[] SNAPSHOT_HASH = SyntheticConwayChain.filled(32, 0xB0);
  private static final Point SNAPSHOT = Point.at(100, SNAPSHOT_HASH);
  private static final UnaryOperator<String> NO_ENV = name -> null;

  private static SettledCatchUpBoot.Settings settings(String property, UnaryOperator<String> env) {
    return new SettledCatchUpBoot.Settings(
        name -> SettledCatchUpBoot.PROPERTY.equals(name) ? property : null, env, 1_000L);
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
      byte[] b = SyntheticConwayChain.block(i + 1, 101 + i, prev, 0x30 + i, ISSUER, 3);
      out.add(b);
      prev = SyntheticConwayChain.hashOf(b);
    }
    return out;
  }

  /** A stand-in engine that hands the given blocks to the store as one batch, then confirms. */
  private static final class Engine implements SettledCatchUpBoot.CatchUpEngine {
    final List<byte[]> batch;
    final String fallbackReason;
    final BooleanSupplier confirms;
    final RuntimeException fails;
    final AtomicInteger runs = new AtomicInteger();
    TurboResidueCatchUp.Config cfg;

    /** Publishes a quorum tip through the engine's guards, as the real engine does per pass. */
    Engine with(TurboResidueCatchUp.Config config) {
      this.cfg = config;
      return this;
    }

    Engine(
        List<byte[]> batch,
        String fallbackReason,
        BooleanSupplier confirms,
        RuntimeException fails) {
      this.batch = batch;
      this.fallbackReason = fallbackReason;
      this.confirms = confirms;
      this.fails = fails;
    }

    @Override
    public TurboResidueCatchUp.Result run(SyncStore store, Point snapshotPoint) {
      runs.incrementAndGet();
      if (fails != null) {
        throw fails;
      }
      if (cfg != null) {
        cfg.guards()
            .quorumTipSink()
            .accept(
                new com.zw3rk.bean.network.protocols.Tip(
                    Point.at(900, SyntheticConwayChain.filled(32, 0x44)), 1_000));
      }
      if (!batch.isEmpty()) {
        store.applyAndStore(batch);
      }
      return new TurboResidueCatchUp.Result(true, 0, batch.size(), batch.size(), fallbackReason);
    }

    @Override
    public boolean confirm(Point boundary) {
      return confirms.getAsBoolean();
    }
  }

  private record Rig(
      ChainDb db, List<Point> handoffs, boolean[] handoffOk, SettledCatchUpBoot.Deps deps) {}

  private static Rig rig(Path dir, boolean producing, boolean withTipSeam, boolean handoffOk) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain")), 2160);
    List<Point> handoffs = new ArrayList<>();
    SettledCatchUpBoot.Deps deps =
        new SettledCatchUpBoot.Deps(
            List.of("127.0.0.1:1", "127.0.0.1:2"),
            FastSyncTestSupport.MAGIC,
            21600,
            8,
            SNAPSHOT,
            db,
            producing,
            () -> true,
            withTipSeam ? slot -> {} : null,
            2,
            new SettledCatchUpStore.Checks(
                null, null, null, SettledCatchUpWiring.applier(db, new RecordingSink())),
            tip -> {
              handoffs.add(tip);
              return handoffOk;
            },
            600_000L);
    return new Rig(db, handoffs, new boolean[] {handoffOk}, deps);
  }

  @Test
  void theStageIsOffByDefaultAndNothingIsBuilt(@TempDir Path dir) {
    AtomicInteger built = new AtomicInteger();
    SettledCatchUpBoot.Report report =
        SettledCatchUpBoot.run(
            "multi-peer",
            () -> {
              built.incrementAndGet();
              return null;
            },
            settings(null, NO_ENV),
            cfg -> {
              built.incrementAndGet();
              return null;
            });
    assertFalse(report.ran());
    assertEquals(
        0, built.get(), "neither the deps nor the engine are built while the switch is off");
  }

  @Test
  void theSwitchRunsTheStageThroughTheEngine(@TempDir Path dir) {
    Rig r = rig(dir, false, false, true);
    Engine engine = new Engine(blocks(3), null, () -> true, null);
    SettledCatchUpBoot.Report report =
        SettledCatchUpBoot.run(
            "multi-peer", () -> r.deps, settings("true", NO_ENV), cfg -> engine.with(cfg));
    assertTrue(report.ran());
    assertEquals(1, engine.runs.get());
    assertEquals(3, report.blocksStored());
    assertEquals(1, r.handoffs.size(), "one handoff, at the last stored block");
    r.db.close();
  }

  @Test
  void theDeprecatedAliasLogsOnceAndChangesNothing(@TempDir Path dir) {
    Rig r = rig(dir, false, false, true);
    Engine engine = new Engine(blocks(3), null, () -> true, null);
    String log =
        stderrOf(
            () -> {
              // The alias alone does not turn the stage on.
              SettledCatchUpBoot.Report off =
                  SettledCatchUpBoot.run(
                      "multi-peer", () -> r.deps, settings(null, name -> "1"), cfg -> engine);
              assertFalse(off.ran());
            });
    assertEquals(0, engine.runs.get());
    assertEquals(1, count(log, "BEAN_TURBO_RESIDUE"), "one warning: " + log);
    assertTrue(log.contains("deprecated"), log);
    // With the property on, the alias still changes nothing: the stage runs.
    Rig r2 = rig(dir.resolve("two"), false, false, true);
    Engine engine2 = new Engine(blocks(3), null, () -> true, null);
    assertTrue(
        SettledCatchUpBoot.run(
                "multi-peer", () -> r2.deps, settings("true", name -> "1"), cfg -> engine2)
            .ran());
    r.db.close();
    r2.db.close();
  }

  @Test
  void theAliasSetToZeroForcesTheStageOff(@TempDir Path dir) {
    Rig r = rig(dir, false, false, true);
    Engine engine = new Engine(blocks(3), null, () -> true, null);
    SettledCatchUpBoot.Report report =
        SettledCatchUpBoot.run(
            "multi-peer", () -> r.deps, settings("true", name -> "0"), cfg -> engine);
    assertFalse(report.ran());
    assertEquals(0, engine.runs.get());
    r.db.close();
  }

  @Test
  void aProducerWithNoNetworkTipSignalDoesNotRunTheStage(@TempDir Path dir) {
    // R1: without the seam the forge gate fails open, so a producer must not run the stage.
    Rig r = rig(dir, true, false, true);
    Engine engine = new Engine(blocks(3), null, () -> true, null);
    SettledCatchUpBoot.Report report =
        SettledCatchUpBoot.run(
            "single-peer", () -> r.deps, settings("true", NO_ENV), cfg -> engine);
    assertFalse(report.ran());
    assertEquals(SettledCatchUpMetrics.Reason.UNWIRED, report.fallbackReason());
    assertEquals(0, engine.runs.get());
    r.db.close();
  }

  @Test
  void anUnconfirmedHandoffBoundaryWritesNoCheckpoint(@TempDir Path dir) {
    // R2: the batch boundary is confirmed (first call), the handoff block is not (second call).
    Rig r = rig(dir, false, false, true);
    AtomicInteger calls = new AtomicInteger();
    Engine engine = new Engine(blocks(3), null, () -> calls.incrementAndGet() == 1, null);
    SettledCatchUpBoot.Report report =
        SettledCatchUpBoot.run(
            "multi-peer", () -> r.deps, settings("true", NO_ENV), cfg -> engine.with(cfg));
    assertEquals(SettledCatchUpMetrics.Reason.BOUNDARY_UNCONFIRMED, report.fallbackReason());
    assertTrue(r.handoffs.isEmpty(), "no checkpoint is written");
    r.db.close();
  }

  @Test
  void aStageThatEndedEarlyWritesNoCheckpoint(@TempDir Path dir) {
    Rig r = rig(dir, false, false, true);
    Engine engine =
        new Engine(blocks(3), SettledCatchUpMetrics.Reason.SHORT_PASS, () -> true, null);
    String log =
        stderrOf(
            () ->
                SettledCatchUpBoot.run(
                    "multi-peer", () -> r.deps, settings("true", NO_ENV), cfg -> engine));
    assertTrue(r.handoffs.isEmpty(), "an early end hands off no checkpoint");
    assertTrue(log.contains("short_pass"), "the WARNING names the reason: " + log);
    r.db.close();
  }

  @Test
  void aSinkThatIsNotAtTheHandoffBlockWritesNoCheckpoint(@TempDir Path dir) {
    // Plan 3.4: before the handoff confirmation the composed sink must stand at the store tip.
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("chain")), 2160);
    List<Point> handoffs = new ArrayList<>();
    SettledCatchUpStore.Applier real = SettledCatchUpWiring.applier(db, new RecordingSink());
    SettledCatchUpStore.Applier lagging =
        new SettledCatchUpStore.Applier() {
          @Override
          public void apply(
              com.zw3rk.bean.storage.ChainDb.Block block,
              com.zw3rk.bean.ledger.conway.LedgerPoint point,
              byte[] raw) {
            real.apply(block, point, raw);
          }

          @Override
          public java.util.Optional<com.zw3rk.bean.ledger.conway.LedgerPoint> appliedPoint() {
            // The sink stays at the snapshot: truthful at the start, behind the store after a fold.
            return java.util.Optional.of(
                new com.zw3rk.bean.ledger.conway.LedgerPoint(
                    SNAPSHOT.slotNo(), SNAPSHOT.hash()));
          }
        };
    SettledCatchUpBoot.Deps deps =
        new SettledCatchUpBoot.Deps(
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
            new SettledCatchUpStore.Checks(null, null, null, lagging),
            tip -> {
              handoffs.add(tip);
              return true;
            },
            600_000L);
    Engine engine = new Engine(blocks(3), null, () -> true, null);
    SettledCatchUpBoot.Report report =
        SettledCatchUpBoot.run("multi-peer", () -> deps, settings("true", NO_ENV), cfg -> engine);
    assertEquals("sink_not_at_store", report.fallbackReason());
    assertTrue(handoffs.isEmpty(), "no checkpoint is written");
    db.close();
  }

  @Test
  void aRefusedCheckpointIsAFallbackWithItsReason(@TempDir Path dir) {
    Rig r = rig(dir, false, false, false);
    Engine engine = new Engine(blocks(3), null, () -> true, null);
    long before =
        SettledCatchUpMetrics.fallbackCount(SettledCatchUpMetrics.Reason.CHECKPOINT_REFUSED);
    SettledCatchUpBoot.Report report =
        SettledCatchUpBoot.run(
            "multi-peer", () -> r.deps, settings("true", NO_ENV), cfg -> engine.with(cfg));
    assertEquals(SettledCatchUpMetrics.Reason.CHECKPOINT_REFUSED, report.fallbackReason());
    assertEquals(
        before + 1,
        SettledCatchUpMetrics.fallbackCount(SettledCatchUpMetrics.Reason.CHECKPOINT_REFUSED));
    r.db.close();
  }

  @Test
  void aRuntimeExceptionFromTheEngineIsAWarningAndAFallback(@TempDir Path dir) {
    Rig r = rig(dir, false, false, true);
    Engine engine =
        new Engine(List.of(), null, () -> true, new IllegalStateException("peer reset"));
    String[] log = new String[1];
    SettledCatchUpBoot.Report[] report = new SettledCatchUpBoot.Report[1];
    log[0] =
        stderrOf(
            () ->
                report[0] =
                    SettledCatchUpBoot.run(
                        "multi-peer", () -> r.deps, settings("true", NO_ENV), cfg -> engine));
    assertEquals(SettledCatchUpMetrics.Reason.ERROR, report[0].fallbackReason());
    assertTrue(log[0].contains("peer reset"), log[0]);
    r.db.close();
  }

  private static int count(String text, String what) {
    int n = 0;
    for (int i = text.indexOf(what); i >= 0; i = text.indexOf(what, i + 1)) {
      n++;
    }
    return n;
  }
}
