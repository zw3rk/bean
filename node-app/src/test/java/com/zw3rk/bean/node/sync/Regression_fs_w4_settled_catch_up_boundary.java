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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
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

/**
 * Workstream W4, supervisor round 3: the settled boundary is enforced by the authenticated block
 * number, never by a count; the opposite direction (a stage that does not run) is visible; the peer
 * list counts distinct peers.
 */
final class Regression_fs_w4_settled_catch_up_boundary {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0xA0);
  private static final byte[] SNAPSHOT_HASH = SyntheticConwayChain.filled(32, 0xB0);
  private static final Point SNAPSHOT = Point.at(100, SNAPSHOT_HASH);
  private static final UnaryOperator<String> NO_ENV = name -> null;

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

  private static ChainDb open(Path dir) {
    return new ChainDb(new ImmutableDb(dir.resolve("chain")), 2160);
  }

  private static SettledCatchUpStore store(ChainDb db, RecordingSink sink) {
    return new SettledCatchUpStore(
        db,
        SNAPSHOT,
        new SettledCatchUpStore.Checks(null, null, null, SettledCatchUpWiring.applier(db, sink)),
        p -> true,
        () -> null,
        () -> {});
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

  @Test
  void theStoreStoresNoBlockAboveTheBoundaryAndEndsThePassWithACountedReason(@TempDir Path dir) {
    try (ChainDb db = open(dir)) {
      RecordingSink sink = new RecordingSink();
      SettledCatchUpStore s = store(db, sink);
      s.settledBoundary(3);
      SettledCatchUpStore.Refusal r =
          assertThrows(SettledCatchUpStore.Refusal.class, () -> s.applyAndStore(blocks(6)));
      assertEquals(SettledCatchUpMetrics.Reason.ABOVE_SETTLED_BOUNDARY, r.reason());
      assertEquals(3, db.tip().orElseThrow().blockNo(), "blocks 1 to 3 are stored, none above");
      assertEquals(3, sink.applied.size(), "and only those are folded");
      assertEquals(3, s.storedBlocks());
    }
  }

  @Test
  void aBatchWithinTheBoundaryIsStoredWhole(@TempDir Path dir) {
    try (ChainDb db = open(dir)) {
      RecordingSink sink = new RecordingSink();
      SettledCatchUpStore s = store(db, sink);
      s.settledBoundary(6);
      s.applyAndStore(blocks(6));
      assertEquals(6, db.tip().orElseThrow().blockNo());
      assertEquals(6, sink.applied.size());
    }
  }

  @Test
  void aFirstBlockThatDoesNotFollowTheSnapshotHeightStoresNothing(@TempDir Path dir) {
    try (ChainDb db = open(dir)) {
      RecordingSink sink = new RecordingSink();
      SettledCatchUpStore s = store(db, sink);
      s.snapshotHeight(5); // the peers said S is at height 5; the first block says it is block 1
      SettledCatchUpStore.Refusal r =
          assertThrows(SettledCatchUpStore.Refusal.class, () -> s.applyAndStore(blocks(3)));
      assertEquals(SettledCatchUpMetrics.Reason.SNAPSHOT_HEIGHT_MISMATCH, r.reason());
      assertTrue(db.tip().isEmpty());
      assertTrue(sink.applied.isEmpty());
    }
  }

  @Test
  void aFirstBlockThatFollowsTheSnapshotHeightIsStored(@TempDir Path dir) {
    try (ChainDb db = open(dir)) {
      RecordingSink sink = new RecordingSink();
      SettledCatchUpStore s = store(db, sink);
      s.snapshotHeight(0);
      s.applyAndStore(blocks(3));
      assertEquals(3, db.tip().orElseThrow().blockNo());
    }
  }

  // ---- the handoff -------------------------------------------------------------------------

  /** A stand-in engine that publishes a quorum tip, stores {@code n} blocks and confirms. */
  private static SettledCatchUpBoot.CatchUpEngine engine(
      SettledCatchUpBoot.Deps deps, TurboResidueCatchUp.Config cfg, long quorumBlockNo, int n) {
    return new SettledCatchUpBoot.CatchUpEngine() {
      @Override
      public TurboResidueCatchUp.Result run(SyncStore store, Point snapshotPoint) {
        cfg.guards()
            .quorumTipSink()
            .accept(new Tip(Point.at(900, SyntheticConwayChain.filled(32, 0x44)), quorumBlockNo));
        store.applyAndStore(blocks(n));
        return new TurboResidueCatchUp.Result(true, 0, n, n, null);
      }

      @Override
      public boolean confirm(Point boundary) {
        return true;
      }
    };
  }

  private static SettledCatchUpBoot.Deps deps(
      ChainDb db, List<Point> handoffs, List<String> peers) {
    return new SettledCatchUpBoot.Deps(
        peers,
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
        tip -> {
          handoffs.add(tip);
          return true;
        },
        600_000L);
  }

  private static SettledCatchUpBoot.Settings on() {
    return new SettledCatchUpBoot.Settings(
        name -> SettledCatchUpBoot.PROPERTY.equals(name) ? "true" : null, NO_ENV, 1_000L);
  }

  @Test
  void theHandoffAboveTheLastQuorumTipMinusKIsRefusedAndWritesNoCheckpoint(@TempDir Path dir) {
    try (ChainDb db = open(dir)) {
      List<Point> handoffs = new ArrayList<>();
      SettledCatchUpBoot.Deps d = deps(db, handoffs, List.of("127.0.0.1:1", "127.0.0.1:2"));
      long before =
          SettledCatchUpMetrics.fallbackCount(SettledCatchUpMetrics.Reason.ABOVE_SETTLED_BOUNDARY);
      // Quorum tip block 10, k = 8: the settled boundary is block 2; the store ends at block 3.
      String[] reason = new String[1];
      String log =
          stderrOf(
              () ->
                  reason[0] =
                      SettledCatchUpBoot.run(
                              "multi-peer", () -> d, on(), cfg -> engine(d, cfg, 10, 3))
                          .fallbackReason());
      assertEquals(SettledCatchUpMetrics.Reason.ABOVE_SETTLED_BOUNDARY, reason[0], log);
      assertTrue(handoffs.isEmpty(), "no nonce checkpoint above quorum tip - k");
      assertEquals(
          before + 1,
          SettledCatchUpMetrics.fallbackCount(SettledCatchUpMetrics.Reason.ABOVE_SETTLED_BOUNDARY));
      // The node logger sends WARNING to stderr without the level name.
      assertTrue(log.contains("above the settled boundary"), log);
    }
  }

  @Test
  void theHandoffAtQuorumTipMinusKIsWritten(@TempDir Path dir) {
    try (ChainDb db = open(dir)) {
      List<Point> handoffs = new ArrayList<>();
      SettledCatchUpBoot.Deps d = deps(db, handoffs, List.of("127.0.0.1:1", "127.0.0.1:2"));
      SettledCatchUpBoot.Report report =
          SettledCatchUpBoot.run("multi-peer", () -> d, on(), cfg -> engine(d, cfg, 11, 3));
      assertTrue(report.ran(), report.toString());
      assertEquals(1, handoffs.size());
    }
  }

  // ---- distinct peers and log lines --------------------------------------------------------

  @Test
  void theSamePeerListedTwiceCountsOnce(@TempDir Path dir) {
    try (ChainDb db = open(dir)) {
      List<Point> handoffs = new ArrayList<>();
      SettledCatchUpBoot.Deps d = deps(db, handoffs, List.of("127.0.0.1:1", "127.0.0.1:1"));
      SettledCatchUpBoot.Report report =
          SettledCatchUpBoot.run("multi-peer", () -> d, on(), cfg -> engine(d, cfg, 11, 3));
      assertFalse(report.ran());
      assertEquals(SettledCatchUpMetrics.Reason.TOO_FEW_PEERS, report.fallbackReason());
      assertEquals(
          3, SettledCatchUpBoot.parsePeers(List.of("a:1", "a:1", "b:1", "a:1", "b:2")).size());
    }
  }

  @Test
  void aRunThatStoredNothingDoesNotReportBlocks(@TempDir Path dir) {
    try (ChainDb db = open(dir)) {
      SettledCatchUpStore s = store(db, new RecordingSink());
      String line = TurboResidueCatchUp.doneLine(1, 40, 0, s);
      assertFalse(line.contains("(0 blocks"), line);
      assertTrue(line.contains("no new block"), line);
    }
  }
}
