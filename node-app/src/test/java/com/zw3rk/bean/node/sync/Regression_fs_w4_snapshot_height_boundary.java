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
import com.zw3rk.bean.node.sync.FastSyncTestSupport.Chain;
import com.zw3rk.bean.node.sync.FastSyncTestSupport.Peer;
import com.zw3rk.bean.node.sync.FastSyncTestSupport.RecordingSink;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Workstream W4, supervisor round 3 finding 1 (the probe became this regression). Plan 3.4: the
 * handoff block H is "at or below quorum tip − k". The pass budget is {@code (quorum tip − k) −
 * snapshot height}, and the snapshot height comes from ONE peer's unvalidated reply ({@code
 * TurboResidueCatchUp#discoverSnapshotHeight}: the block number of the first header that peer
 * serves after S, minus one). The first listed peer here answers with a header that carries a low
 * block number. Two honest peers hold the plain chain. If the stage stores a block above quorum tip
 * − k, or hands off above it, this probe fails.
 */
final class Regression_fs_w4_snapshot_height_boundary {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0xA0);
  private static final byte[] SNAPSHOT_HASH = SyntheticConwayChain.filled(32, 0xB0);
  private static final long K = 8;
  private static final int HEIGHT = 60;
  private static final int SNAPSHOT_AT = 20;

  private static ChainDb open(Path dir, String name) {
    return new ChainDb(new ImmutableDb(dir.resolve(name)), 2160);
  }

  /** What one run with a lying first peer left behind. */
  private record Observed(
      SettledCatchUpBoot.Report report,
      long storedTip,
      List<Point> handoffs,
      String log,
      String info) {}

  private static Observed runWithLiar(Path dir, int minPeers) throws Exception {
    return run(dir, minPeers, true, SNAPSHOT_AT);
  }

  private static Observed run(Path dir, int minPeers, boolean withLiar, int snapshotAt)
      throws Exception {
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    PrintStream saved = System.err;
    PrintStream savedOut = System.out;
    try (ChainDb dbA = open(dir, "A");
        ChainDb dbB = open(dir, "B");
        ChainDb dbLiar = open(dir, "liar");
        ChainDb stage = open(dir, "stage")) {
      Chain plain = FastSyncTestSupport.buildChain(dbA, SNAPSHOT_HASH, ISSUER, HEIGHT, -1);
      FastSyncTestSupport.buildChain(dbB, SNAPSHOT_HASH, ISSUER, HEIGHT, -1);

      // The snapshot point S is block 20 of the plain chain (true height 20).
      Point snapshot = plain.points().get(snapshotAt);
      byte[] snapshotBlock = plain.blocks().get(snapshot);
      long sSlot = snapshot.slotNo();
      byte[] sPrev = SyntheticConwayChain.prevHashOf(snapshotBlock);
      int sVrf = 0x30 + (snapshotAt & 0x3f);

      // The liar holds S and one successor whose header says block number 5, so it reports that S
      // is at height 4. Nothing used to check that answer.
      assertTrue(
          dbLiar.addBlock(
              new ChainDb.Block(
                  4,
                  sSlot,
                  snapshot.hash(),
                  sPrev,
                  SyntheticConwayChain.ns8Header(snapshotAt, sSlot, sPrev, sVrf, ISSUER, 3),
                  snapshotBlock)));
      byte[] lie = SyntheticConwayChain.block(5, sSlot + 20, snapshot.hash(), 0x71, ISSUER, 3);
      assertTrue(
          dbLiar.addBlock(
              new ChainDb.Block(
                  5,
                  sSlot + 20,
                  SyntheticConwayChain.hashOf(lie),
                  snapshot.hash(),
                  SyntheticConwayChain.ns8Header(5, sSlot + 20, snapshot.hash(), 0x71, ISSUER, 3),
                  lie)));
      Chain liarWire =
          new Chain(
              List.of(snapshot, Point.at(sSlot + 20, SyntheticConwayChain.hashOf(lie))),
              Map.of(snapshot, snapshotBlock));

      try (Peer liar = new Peer(dbLiar, liarWire, false);
          Peer pa = new Peer(dbA, plain, false);
          Peer pb = new Peer(dbB, plain, false)) {
        RecordingSink sink = new RecordingSink();
        List<Point> handoffs = Collections.synchronizedList(new ArrayList<>());
        SettledCatchUpStore.Checks checks =
            new SettledCatchUpStore.Checks(
                null, null, batch -> {}, SettledCatchUpWiring.applier(stage, sink));
        SettledCatchUpBoot.Deps deps =
            new SettledCatchUpBoot.Deps(
                withLiar
                    ? List.of(liar.hostPort(), pa.hostPort(), pb.hostPort())
                    : List.of(pa.hostPort(), pb.hostPort()),
                FastSyncTestSupport.MAGIC,
                21600,
                K,
                snapshot,
                stage,
                false,
                () -> true,
                slot -> {},
                minPeers,
                checks,
                tip -> {
                  handoffs.add(tip);
                  return true;
                },
                600_000L);
        SettledCatchUpBoot.Settings settings =
            new SettledCatchUpBoot.Settings(
                name -> SettledCatchUpBoot.PROPERTY.equals(name) ? "true" : null,
                name -> null,
                15_000L);
        SettledCatchUpBoot.Report report;
        try {
          System.setErr(new PrintStream(err, true));
          System.setOut(new PrintStream(out, true));
          report =
              SettledCatchUpBoot.run(
                  "multi-peer",
                  () -> deps,
                  settings,
                  cfg ->
                      SettledCatchUpBoot.realEngine(
                          new TurboResidueCatchUp.Config(
                              cfg.peers(),
                              cfg.networkMagic(),
                              cfg.byronSlotsPerEpoch(),
                              2,
                              6,
                              cfg.securityParam(),
                              8,
                              cfg.guards())));
        } finally {
          System.setErr(saved);
          System.setOut(savedOut);
        }
        long storedTip = stage.tip().map(StoredBlock::blockNo).orElse(-1L);
        return new Observed(report, storedTip, handoffs, err.toString(), out.toString());
      }
    }
  }

  private static void assertWithinBoundary(Observed o) {
    long boundary = HEIGHT - K; // quorum tip (60, held by two of three) minus k
    String seen = "report=" + o.report() + " storedTip=" + o.storedTip() + " boundary=" + boundary;
    assertTrue(
        o.storedTip() <= boundary,
        "the stage stored a block above quorum tip - k (the volatile window): " + seen);
    assertTrue(o.handoffs().isEmpty(), "a nonce checkpoint was written: " + seen);
  }

  @Test
  @Timeout(180)
  void onePeerThatUnderReportsTheSnapshotHeightMustNotMoveTheHandoffAboveQuorumTipMinusK(
      @TempDir Path dir) throws Exception {
    long before =
        SettledCatchUpMetrics.fallbackCount(SettledCatchUpMetrics.Reason.SNAPSHOT_HEIGHT_MISMATCH);
    Observed o = runWithLiar(dir, 2);
    assertWithinBoundary(o);
    // Two peers disagree about the height of S: that is a WARNING and a count, not silence.
    assertEquals(
        SettledCatchUpMetrics.Reason.SNAPSHOT_HEIGHT_MISMATCH, o.report().fallbackReason());
    assertEquals(
        before + 1,
        SettledCatchUpMetrics.fallbackCount(SettledCatchUpMetrics.Reason.SNAPSHOT_HEIGHT_MISMATCH));
    // The node logger sends WARNING to stderr and INFO to stdout, without the level name.
    assertTrue(o.log().contains("disagree about the height"), o.log());
  }

  @Test
  @Timeout(180)
  void whenOnlyTheLiarIsAskedTheFirstBlockStillStopsTheStage(@TempDir Path dir) throws Exception {
    // One answer is enough with minPeers 1 (the engine alone); the store then catches the lie
    // because block 21 does not follow the claimed height 4.
    Observed o = runWithLiar(dir, 1);
    assertWithinBoundary(o);
    assertEquals(
        SettledCatchUpMetrics.Reason.SNAPSHOT_HEIGHT_MISMATCH, o.report().fallbackReason());
  }

  @Test
  @Timeout(180)
  void aSettledResidueBelowOneFetchUnitIsOneInfoLineNotSilence(@TempDir Path dir) throws Exception {
    // Snapshot at block 55 of 60 with k = 8: the settled residue is empty. The stage does not run
    // and says so once, at INFO. It is not a fallback and not a warning.
    Observed o = run(dir, 2, false, 55);
    assertEquals(-1L, o.storedTip());
    assertTrue(o.info().contains("below one fetch unit"), o.info());
    assertFalse(o.log().contains("[turbo-residue]"), "no warning: " + o.log());
    assertFalse(o.log().contains("[settled-catch-up]"), "no warning: " + o.log());
  }
}
