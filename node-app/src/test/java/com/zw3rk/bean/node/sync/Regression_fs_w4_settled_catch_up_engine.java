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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.ForgeSyncGate;
import com.zw3rk.bean.node.LiveEpochNonce;
import com.zw3rk.bean.node.NodeConfig;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Workstream W4 of lode/plan/2026-10-07-fast-sync-node-default.md, the review's red tests: the real
 * fetch engine and the real {@link SettledCatchUpStore} driven by {@link SettledCatchUpBoot}
 * against in-process peers (real handshakes, ChainSync and BlockFetch over loopback).
 *
 * <ul>
 *   <li>R1: the producer cannot forge during the stage (live posture, {@code --forge-veto
 *       monitor}).
 *   <li>R2: a header peer on a fork the other peers do not hold.
 *   <li>R3: judged blocks equal stored blocks.
 *   <li>R5: a peer that handshakes and never answers; {@code running=false} mid-pass; the budget.
 *   <li>R6: every early end is a WARNING and a count; an Error is not a fallback.
 *   <li>D9: the stage does not run below the minimum number of responding peers.
 * </ul>
 */
final class Regression_fs_w4_settled_catch_up_engine {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0xA0);
  private static final byte[] SNAPSHOT_HASH = SyntheticConwayChain.filled(32, 0xB0);
  private static final long K = 8;
  private static final int HEIGHT = 60;

  /** One stage run's inputs and observations. */
  private static final class Stage {
    final List<String> peers;
    final ChainDb db;
    final RecordingSink sink = new RecordingSink();
    final List<Point> handoffs = Collections.synchronizedList(new ArrayList<>());
    final AtomicLong judged = new AtomicLong();
    BooleanSupplier running = () -> true;
    LongConsumer tipPublisher = slot -> {};
    boolean producing = false;
    int minPeers = 2;
    long budgetMillis = 600_000L;
    long probeDeadlineMillis = 15_000L;
    Runnable onFirstApply = () -> {};
    java.util.function.Consumer<Integer> onApply = n -> {};
    SettledCatchUpBoot.Report report;
    private final AtomicInteger applies = new AtomicInteger();

    Stage(List<String> peers, ChainDb db) {
      this.peers = peers;
      this.db = db;
    }

    SettledCatchUpBoot.Report run(Point snapshot) {
      SettledCatchUpStore.Applier real = SettledCatchUpWiring.applier(db, sink);
      SettledCatchUpStore.Applier counting =
          (block, point, raw) -> {
            int n = applies.incrementAndGet();
            if (n == 1) {
              onFirstApply.run();
            }
            onApply.accept(n);
            real.apply(block, point, raw);
          };
      SettledCatchUpStore.Checks checks =
          new SettledCatchUpStore.Checks(
              null, null, batch -> judged.addAndGet(batch.size()), counting);
      SettledCatchUpBoot.Deps deps =
          new SettledCatchUpBoot.Deps(
              peers,
              FastSyncTestSupport.MAGIC,
              21600,
              K,
              snapshot,
              db,
              producing,
              running,
              tipPublisher,
              minPeers,
              checks,
              tip -> {
                handoffs.add(tip);
                return true;
              },
              budgetMillis);
      SettledCatchUpBoot.Settings settings =
          new SettledCatchUpBoot.Settings(
              name -> SettledCatchUpBoot.PROPERTY.equals(name) ? "true" : null,
              name -> null,
              probeDeadlineMillis);
      return SettledCatchUpBoot.run(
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
    }
  }

  private static ChainDb open(Path dir, String name) {
    return new ChainDb(new ImmutableDb(dir.resolve(name)), 2160);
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
  @Timeout(180)
  void threeHealthyPeersStoreTheSettledResidueAndHandOff(@TempDir Path dir) throws Exception {
    try (ChainDb dbA = open(dir, "A");
        ChainDb dbB = open(dir, "B");
        ChainDb dbC = open(dir, "C");
        ChainDb stage = open(dir, "stage")) {
      Chain a = FastSyncTestSupport.buildChain(dbA, SNAPSHOT_HASH, ISSUER, HEIGHT, -1);
      FastSyncTestSupport.buildChain(dbB, SNAPSHOT_HASH, ISSUER, HEIGHT, -1);
      FastSyncTestSupport.buildChain(dbC, SNAPSHOT_HASH, ISSUER, HEIGHT, -1);
      try (Peer pa = new Peer(dbA, a, false);
          Peer pb = new Peer(dbB, a, false);
          Peer pc = new Peer(dbC, a, false)) {
        Stage s = new Stage(List.of(pa.hostPort(), pb.hostPort(), pc.hostPort()), stage);
        SettledCatchUpBoot.Report report = s.run(a.points().get(0));

        assertTrue(report.ran(), "the stage ran: " + report);
        assertEquals(null, report.fallbackReason());
        assertEquals(HEIGHT - K, report.blocksStored(), "every settled block up to tip minus k");
        assertEquals(HEIGHT - K, stage.tip().map(StoredBlock::blockNo).orElse(-1L));
        assertEquals(1, s.handoffs.size(), "one handoff, at the last stored block");
        assertEquals(s.sink.applied.size(), HEIGHT - K, "every stored block went through the sink");
        // R3: nothing is dropped between the judge and the store.
        assertEquals(HEIGHT - K, s.judged.get(), "judged blocks equal stored blocks");
      }
    }
  }

  @Test
  @Timeout(180)
  void theProducerCannotForgeDuringTheStage(@TempDir Path dir) throws Exception {
    // R1. The live posture is --forge-veto monitor. ProducerWiring reads the network tip and the
    // observation time from LiveEpochNonce. Before the stage tells it, the gate fails open.
    try (ChainDb dbA = open(dir, "A");
        ChainDb dbB = open(dir, "B");
        ChainDb stage = open(dir, "stage")) {
      Chain a = FastSyncTestSupport.buildChain(dbA, SNAPSHOT_HASH, ISSUER, HEIGHT, -1);
      FastSyncTestSupport.buildChain(dbB, SNAPSHOT_HASH, ISSUER, HEIGHT, -1);
      try (Peer pa = new Peer(dbA, a, false);
          Peer pb = new Peer(dbB, a, false)) {
        LiveEpochNonce nonce = new LiveEpochNonce();
        Stage s = new Stage(List.of(pa.hostPort(), pb.hostPort()), stage);
        s.producing = true;
        s.tipPublisher = nonce::observeNetworkTip;
        List<ForgeSyncGate.LegacySkip> skipsDuringStage =
            Collections.synchronizedList(new ArrayList<>());
        s.onApply =
            n ->
                skipsDuringStage.add(
                    forgeSkip(nonce, stage.tip().map(StoredBlock::slotNo).orElse(Long.MIN_VALUE)));
        SettledCatchUpBoot.Report report = s.run(a.points().get(0));

        assertTrue(report.ran(), "the stage ran: " + report);
        assertFalse(skipsDuringStage.isEmpty());
        for (ForgeSyncGate.LegacySkip skip : skipsDuringStage) {
          assertEquals(
              ForgeSyncGate.LegacySkip.BEHIND_NETWORK,
              skip,
              "the forge gate must say behind the network at every block of the stage");
        }
        // The same producer forges once the follower has caught up and publishes the tip it sees.
        long caughtUpSlot = a.points().get(HEIGHT).slotNo();
        nonce.observeNetworkTip(caughtUpSlot);
        assertEquals(ForgeSyncGate.LegacySkip.NONE, forgeSkip(nonce, caughtUpSlot));
      }
    }
  }

  /** The inputs ProducerWiring's mayForge feeds legacyForgeSkip on the live posture. */
  private static ForgeSyncGate.LegacySkip forgeSkip(LiveEpochNonce nonce, long beanTipSlot) {
    long observedAt = nonce.networkTipObservedAtMillis();
    boolean netFresh =
        observedAt == Long.MIN_VALUE || System.currentTimeMillis() - observedAt < 90_000;
    return ForgeSyncGate.legacyForgeSkip(
        NodeConfig.ForgeVetoMode.MONITOR,
        beanTipSlot,
        nonce.networkTipSlot(),
        10_000L, // wall-clock slot, ahead of every slot of the test chain
        netFresh,
        null,
        null,
        false,
        com.zw3rk.bean.consensus.ChainOrder.conway(),
        observedAt != Long.MIN_VALUE);
  }

  @Test
  @Timeout(180)
  void aHeaderPeerOnAForkStoresOnlyTheAgreedPrefixAndWritesNoCheckpoint(@TempDir Path dir)
      throws Exception {
    // R2. Peer F serves the header stream on a fork from block 21; B and C hold the plain chain.
    int forkFrom = 21;
    try (ChainDb dbF = open(dir, "F");
        ChainDb dbB = open(dir, "B");
        ChainDb dbC = open(dir, "C");
        ChainDb stage = open(dir, "stage")) {
      Chain f = FastSyncTestSupport.buildChain(dbF, SNAPSHOT_HASH, ISSUER, HEIGHT, forkFrom);
      Chain plain = FastSyncTestSupport.buildChain(dbB, SNAPSHOT_HASH, ISSUER, HEIGHT, -1);
      FastSyncTestSupport.buildChain(dbC, SNAPSHOT_HASH, ISSUER, HEIGHT, -1);
      try (Peer pf = new Peer(dbF, f, false);
          Peer pb = new Peer(dbB, plain, false);
          Peer pc = new Peer(dbC, plain, false)) {
        Stage s = new Stage(List.of(pf.hostPort(), pb.hostPort(), pc.hostPort()), stage);
        String log = stderrOf(() -> s.report = s.run(plain.points().get(0)));

        assertEquals(
            SettledCatchUpMetrics.Reason.BOUNDARY_UNCONFIRMED,
            s.report.fallbackReason(),
            "the boundary is not held by a majority: " + log);
        assertEquals(
            forkFrom - 1,
            stage.tip().map(StoredBlock::blockNo).orElse(-1L),
            "the store ends at the last block every peer holds");
        for (int i = forkFrom; i <= HEIGHT; i++) {
          assertTrue(
              stage.get(f.points().get(i).hash()).isEmpty(),
              "fork block " + i + " must not be stored");
        }
        assertTrue(s.handoffs.isEmpty(), "no nonce checkpoint is written");
        assertEquals(forkFrom - 1, s.sink.applied.size(), "the sink holds the agreed prefix only");
      }
    }
  }

  @Test
  @Timeout(120)
  void aPeerThatHandshakesAndNeverAnswersEndsTheStageWithinTheDeadline(@TempDir Path dir)
      throws Exception {
    // R5. With a stalled first peer and one healthy peer, one peer answers; the minimum is two.
    try (ChainDb dbB = open(dir, "B");
        ChainDb stage = open(dir, "stage")) {
      Chain b = FastSyncTestSupport.buildChain(dbB, SNAPSHOT_HASH, ISSUER, HEIGHT, -1);
      try (Peer stalled = new Peer(dbB, b, true);
          Peer pb = new Peer(dbB, b, false)) {
        Stage s = new Stage(List.of(stalled.hostPort(), pb.hostPort()), stage);
        s.probeDeadlineMillis = 1_000L;
        long t0 = System.nanoTime();
        SettledCatchUpBoot.Report report = s.run(b.points().get(0));
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        assertFalse(report.ran());
        assertEquals(SettledCatchUpMetrics.Reason.TOO_FEW_PEERS, report.fallbackReason());
        assertTrue(elapsedMs < 20_000, "ended within the deadlines, took " + elapsedMs + " ms");
        assertTrue(stage.tip().isEmpty(), "nothing stored");
      }
    }
  }

  @Test
  @Timeout(180)
  void aStalledPeerDoesNotStopTheStageWhenEnoughPeersAnswer(@TempDir Path dir) throws Exception {
    try (ChainDb dbB = open(dir, "B");
        ChainDb dbC = open(dir, "C");
        ChainDb stage = open(dir, "stage")) {
      Chain b = FastSyncTestSupport.buildChain(dbB, SNAPSHOT_HASH, ISSUER, HEIGHT, -1);
      FastSyncTestSupport.buildChain(dbC, SNAPSHOT_HASH, ISSUER, HEIGHT, -1);
      try (Peer stalled = new Peer(dbB, b, true);
          Peer pb = new Peer(dbB, b, false);
          Peer pc = new Peer(dbC, b, false)) {
        Stage s = new Stage(List.of(stalled.hostPort(), pb.hostPort(), pc.hostPort()), stage);
        s.probeDeadlineMillis = 1_000L;
        SettledCatchUpBoot.Report report = s.run(b.points().get(0));
        assertTrue(report.ran(), "two healthy peers are enough: " + report);
        assertEquals(HEIGHT - K, report.blocksStored());
      }
    }
  }

  @Test
  @Timeout(180)
  void runningFalseMidPassStopsWithinOneBatch(@TempDir Path dir) throws Exception {
    try (ChainDb dbA = open(dir, "A");
        ChainDb dbB = open(dir, "B");
        ChainDb stage = open(dir, "stage")) {
      Chain a = FastSyncTestSupport.buildChain(dbA, SNAPSHOT_HASH, ISSUER, HEIGHT, -1);
      FastSyncTestSupport.buildChain(dbB, SNAPSHOT_HASH, ISSUER, HEIGHT, -1);
      try (Peer pa = new Peer(dbA, a, false);
          Peer pb = new Peer(dbB, a, false)) {
        AtomicBoolean running = new AtomicBoolean(true);
        Stage s = new Stage(List.of(pa.hostPort(), pb.hostPort()), stage);
        s.running = running::get;
        s.onFirstApply = () -> running.set(false);
        long before = SettledCatchUpMetrics.fallbackCount(SettledCatchUpMetrics.Reason.SHUTDOWN);
        String log = stderrOf(() -> s.report = s.run(a.points().get(0)));

        assertEquals(SettledCatchUpMetrics.Reason.SHUTDOWN, s.report.fallbackReason());
        long stored = stage.tip().map(StoredBlock::blockNo).orElse(0L);
        assertTrue(
            stored < HEIGHT - K,
            "the stage stopped before the boundary, it stored " + stored + " of " + (HEIGHT - K));
        assertTrue(s.handoffs.isEmpty(), "no checkpoint after an early end");
        // The node logger sends WARNING and ERROR to stderr and INFO to stdout, so a line captured
        // from stderr is at least a WARNING.
        assertTrue(
            log.contains("stage ended early (shutdown)"), "an early end is a WARNING: " + log);
        assertEquals(
            before + 1,
            SettledCatchUpMetrics.fallbackCount(SettledCatchUpMetrics.Reason.SHUTDOWN),
            "the fallback counter moved once");
      }
    }
  }

  @Test
  @Timeout(180)
  void theWallClockBudgetStopsTheStage(@TempDir Path dir) throws Exception {
    try (ChainDb dbA = open(dir, "A");
        ChainDb dbB = open(dir, "B");
        ChainDb stage = open(dir, "stage")) {
      Chain a = FastSyncTestSupport.buildChain(dbA, SNAPSHOT_HASH, ISSUER, HEIGHT, -1);
      FastSyncTestSupport.buildChain(dbB, SNAPSHOT_HASH, ISSUER, HEIGHT, -1);
      try (Peer pa = new Peer(dbA, a, false);
          Peer pb = new Peer(dbB, a, false)) {
        Stage s = new Stage(List.of(pa.hostPort(), pb.hostPort()), stage);
        s.budgetMillis = 1L; // spent before the first batch arrives
        SettledCatchUpBoot.Report report = s.run(a.points().get(0));
        assertEquals(SettledCatchUpMetrics.Reason.BUDGET, report.fallbackReason());
        assertTrue(s.handoffs.isEmpty());
      }
    }
  }

  @Test
  @Timeout(180)
  void anErrorEndsTheBootAndIsNotAFallback(@TempDir Path dir) throws Exception {
    try (ChainDb dbA = open(dir, "A");
        ChainDb dbB = open(dir, "B");
        ChainDb stage = open(dir, "stage")) {
      Chain a = FastSyncTestSupport.buildChain(dbA, SNAPSHOT_HASH, ISSUER, HEIGHT, -1);
      FastSyncTestSupport.buildChain(dbB, SNAPSHOT_HASH, ISSUER, HEIGHT, -1);
      try (Peer pa = new Peer(dbA, a, false);
          Peer pb = new Peer(dbB, a, false)) {
        Stage s = new Stage(List.of(pa.hostPort(), pb.hostPort()), stage);
        s.onApply =
            n -> {
              if (n == 3) {
                throw new AssertionError("an Error inside the fold");
              }
            };
        assertThrows(AssertionError.class, () -> s.run(a.points().get(0)));
      }
    }
  }

  @Test
  @Timeout(120)
  void belowTheMinimumNumberOfRespondingPeersTheStageDoesNotRun(@TempDir Path dir)
      throws Exception {
    try (ChainDb dbA = open(dir, "A");
        ChainDb stage = open(dir, "stage")) {
      Chain a = FastSyncTestSupport.buildChain(dbA, SNAPSHOT_HASH, ISSUER, HEIGHT, -1);
      try (Peer pa = new Peer(dbA, a, false)) {
        Stage s = new Stage(List.of(pa.hostPort()), stage);
        SettledCatchUpBoot.Report report = s.run(a.points().get(0));
        assertFalse(report.ran());
        assertEquals(SettledCatchUpMetrics.Reason.TOO_FEW_PEERS, report.fallbackReason());
        assertTrue(stage.tip().isEmpty());
        assertNotNull(report);
      }
    }
  }
}
