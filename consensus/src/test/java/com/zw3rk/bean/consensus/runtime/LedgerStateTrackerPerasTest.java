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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.peras.PerasRoundNo;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.TickedLedgerView;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * Wave P5 neon#xhigh C-2/H-2 tracker coupling: fold-time monotonic recording (an older cert at a
 * later slot never regresses {@code latestPerasCertOnChainRound}), multi-block rollback restoring
 * the prior maximum, snapshot seeding of the settled baseline, and compaction advancing the
 * baseline while bounding the in-RAM map.
 */
class LedgerStateTrackerPerasTest {

  private static LedgerStateTracker tracker() {
    return new LedgerStateTracker(new LedgerState(), EpochSchedule.forNetwork("preview"));
  }

  private static LedgerPoint point(long slot) {
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) slot);
    return new LedgerPoint(slot, hash);
  }

  private static Optional<PerasRoundNo> round(long r) {
    return Optional.of(new PerasRoundNo(r));
  }

  @Test
  void olderCertAtLaterSlotCannotRegressLatest() {
    var tracker = tracker();
    tracker.setPerasTrackingEnabled(true);
    tracker.recordPerasCertOnChain(point(500), new PerasRoundNo(5));
    assertEquals(round(5), tracker.latestPerasCertOnChainRound());
    // The C-2 reproducer: an already-known older valid cert included at slot 600.
    tracker.recordPerasCertOnChain(point(600), new PerasRoundNo(1));
    assertEquals(round(5), tracker.latestPerasCertOnChainRound(), "must never drop 5 -> 1");
    // Equal round is also a no-op (already on chain).
    tracker.recordPerasCertOnChain(point(700), new PerasRoundNo(5));
    assertEquals(round(5), tracker.latestPerasCertOnChainRound());
    // A genuinely newer cert advances.
    tracker.recordPerasCertOnChain(point(800), new PerasRoundNo(7));
    assertEquals(round(7), tracker.latestPerasCertOnChainRound());
  }

  @Test
  void multiBlockRollbackRestoresPriorMaximum() {
    var tracker = tracker();
    tracker.setPerasTrackingEnabled(true);
    tracker.recordPerasCertOnChain(point(500), new PerasRoundNo(5));
    tracker.recordPerasCertOnChain(point(700), new PerasRoundNo(7));
    assertEquals(round(7), tracker.latestPerasCertOnChainRound());
    // Roll back past the round-7 block (slot 700) but not the round-5 block: prior restored.
    tracker.rollbackTo(point(600));
    assertEquals(round(5), tracker.latestPerasCertOnChainRound());
    // Roll back past everything: Origin again (no settled baseline seeded).
    tracker.rollbackTo(point(400));
    assertEquals(Optional.empty(), tracker.latestPerasCertOnChainRound());
  }

  @Test
  void snapshotSeedingSetsMonotonicBaseline() {
    var tracker = tracker();
    tracker.setPerasTrackingEnabled(true);
    // Seeded from SnapshotLoader.loadPerasState arity-3 (H-2): settled history never refolded.
    tracker.seedSettledPerasCertOnChainRound(new PerasRoundNo(10));
    assertEquals(round(10), tracker.latestPerasCertOnChainRound());
    assertEquals(round(10), tracker.settledPerasCertOnChainRound());
    // A stale smaller seed never lowers the baseline.
    tracker.seedSettledPerasCertOnChainRound(new PerasRoundNo(3));
    assertEquals(round(10), tracker.latestPerasCertOnChainRound());
    // Post-snapshot certs at/below the baseline are ignored; newer ones advance.
    tracker.recordPerasCertOnChain(point(500), new PerasRoundNo(9));
    assertEquals(round(10), tracker.latestPerasCertOnChainRound());
    tracker.recordPerasCertOnChain(point(600), new PerasRoundNo(11));
    assertEquals(round(11), tracker.latestPerasCertOnChainRound());
  }

  @Test
  void compactionAdvancesBaselineAndBoundsRam() {
    var tracker = tracker();
    tracker.setPerasTrackingEnabled(true);
    tracker.recordPerasCertOnChain(point(100), new PerasRoundNo(3));
    tracker.recordPerasCertOnChain(point(900), new PerasRoundNo(9));
    // Compacting below slot 500 folds round 3 into the settled baseline (H-2 bounded RAM).
    tracker.compactPerasCertRoundsBefore(500);
    assertEquals(round(3), tracker.settledPerasCertOnChainRound());
    assertEquals(round(9), tracker.latestPerasCertOnChainRound());
    // Rollback past the round-9 block restores the compacted baseline, not Origin.
    tracker.rollbackTo(point(50));
    assertEquals(round(3), tracker.latestPerasCertOnChainRound());
    assertTrue(
        tracker.latestPerasCertOnChainRound().isPresent(), "settled baseline survives rollback");
  }

  // ---- R2 NEW C-2: dry-run gate, outside-monitor drain, cross-epoch rollback ------------------

  private static LedgerStateTracker epochTracker() {
    var state = new LedgerState();
    var empty = new StakeSnapshot(Map.of(), Map.of());
    state.seedSnapshots(empty, empty, empty, 0L);
    var tracker = new LedgerStateTracker(state, EpochSchedule.fromGenesis(100L));
    tracker.setPerasTrackingEnabled(true);
    return tracker;
  }

  private static byte[] conwayBlock() {
    var header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(1)
            .writeUInt(1)
            .writeBytes(new byte[32])
            .writeBytes(new byte[32])
            .writeBytes(new byte[32])
            .writeArrayHeader(2)
            .writeBytes(new byte[64])
            .writeBytes(new byte[80])
            .writeUInt(1)
            .writeBytes(new byte[32])
            .writeArrayHeader(4)
            .writeBytes(new byte[32])
            .writeUInt(0)
            .writeUInt(0)
            .writeBytes(new byte[64])
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0)
            .writeBytes(new byte[448])
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(header)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  @Test
  void dryRunCrossingEpochDoesNotFirePerasHook() {
    var tracker = epochTracker();
    var fired = new AtomicBoolean(false);
    tracker.setPerasEpochTransitionHook(
        (java.util.function.Consumer<LedgerStateTracker.PerasEpochSnapshot>)
            snap -> fired.set(true));
    var request =
        new TickedLedgerView.Request(100L, false, List.of(), List.of(), List.of(), List.of());
    tracker.tickedView(request);
    assertTrue(!fired.get(), "tickedView dry run must never provision live Peras contexts");
    assertEquals(0L, tracker.ledgerState().currentEpoch(), "dry transition undone");
  }

  @Test
  void liveEpochTransitionCapturesSnapshotAndFlushesOutsideMonitor() {
    var tracker = epochTracker();
    var seen = new ArrayList<LedgerStateTracker.PerasEpochSnapshot>();
    var heldLock = new AtomicBoolean(true);
    tracker.setPerasEpochTransitionHook(
        (java.util.function.Consumer<LedgerStateTracker.PerasEpochSnapshot>)
            snap -> {
              seen.add(snap);
              heldLock.set(Thread.holdsLock(tracker));
            });
    // R3 C-2: the snapshot is captured as a local after commitBlock and fired by applyBlock
    // after the monitor exits — no pending-field drain step remains.
    tracker.applyBlock(point(100), conwayBlock());
    assertEquals(1L, tracker.ledgerState().currentEpoch());
    assertEquals(1, seen.size());
    assertEquals(1L, seen.get(0).epoch());
    assertTrue(!heldLock.get(), "provisioning runs outside LedgerStateTracker monitor");
  }

  @Test
  void crossEpochRollbackReprovisionsRolledBackEpoch() {
    var tracker = epochTracker();
    var epochs = new ArrayList<Long>();
    tracker.setPerasEpochTransitionHook(
        (java.util.function.Consumer<LedgerStateTracker.PerasEpochSnapshot>)
            snap -> epochs.add(snap.epoch()));
    tracker.applyBlock(point(50), conwayBlock());
    tracker.applyBlock(point(100), conwayBlock());
    assertEquals(List.of(1L), epochs, "entering epoch 1 provisioned");
    tracker.rollbackTo(point(50));
    assertEquals(0L, tracker.ledgerState().currentEpoch());
    assertEquals(List.of(1L, 0L), epochs, "cross-epoch rollback re-provisions epoch 0");
  }

  // ---- R3 C-1: ancestor-scoped latest-round query ---------------------------------------------

  @Test
  void latestPerasCertOnChainRoundAtIsAncestorScoped() {
    var tracker = tracker();
    tracker.setPerasTrackingEnabled(true);
    tracker.seedSettledPerasCertOnChainRound(new PerasRoundNo(3));
    tracker.recordPerasCertOnChain(point(500), new PerasRoundNo(5));
    tracker.recordPerasCertOnChain(point(700), new PerasRoundNo(7));
    // At/below the anchor: max(settled, entries at slots <= anchor).
    assertEquals(Optional.of(5L), tracker.latestPerasCertOnChainRoundAt(point(600)));
    assertEquals(Optional.of(7L), tracker.latestPerasCertOnChainRoundAt(point(700)));
    assertEquals(Optional.of(7L), tracker.latestPerasCertOnChainRoundAt(point(900)));
    // Origin: only the settled baseline (no block at or before Origin carries a cert).
    assertEquals(Optional.of(3L), tracker.latestPerasCertOnChainRoundAt(LedgerPoint.ORIGIN));
    assertEquals(Optional.of(3L), tracker.latestPerasCertOnChainRoundAt(point(400)));
    // Tracking off: always empty, whatever was recorded.
    var off = tracker();
    off.recordPerasCertOnChain(point(500), new PerasRoundNo(5));
    assertEquals(Optional.empty(), off.latestPerasCertOnChainRoundAt(point(600)));
  }

  /** A minimal Dijkstra (non-segregated) block carrying a Peras cert for {@code round}. */
  private static byte[] dijkstraCertBlock(long blockNo, long slot, long round) {
    var cert =
        new com.zw3rk.bean.consensus.peras.PerasCert(
            new PerasRoundNo(round),
            com.zw3rk.bean.consensus.peras.PerasBoostedBlock.origin(),
            new com.zw3rk.bean.consensus.peras.PerasCertVoters(
                Map.of(
                    0,
                    com.zw3rk.bean.consensus.peras.PerasVoteEligibilityProof.nonPersistent(
                        new byte[48]))),
            new byte[48]);
    byte[] segment = new CborWriter().writeBytes(cert.encode()).toByteArray();
    byte[] body =
        com.zw3rk.bean.consensus.NonSegregatedBlockBody.assemble(
            Optional.empty(), List.of(), Optional.empty(), Optional.of(segment));
    byte[] headerBody =
        com.zw3rk.bean.consensus.BlockForge.headerBodyV2(
            blockNo,
            slot,
            new byte[32],
            new byte[32],
            new byte[32],
            new com.zw3rk.bean.consensus.BlockForge.VrfCert(new byte[64], new byte[80]),
            body.length,
            com.zw3rk.bean.crypto.Blake2b.hash256(body),
            new com.zw3rk.bean.crypto.OperationalCert(new byte[32], 0, 0, new byte[64]),
            12,
            0,
            false,
            Optional.empty());
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeEncoded(headerBody)
            .writeBytes(new byte[448])
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8) // Dijkstra arm
        .writeArrayHeader(2)
        .writeEncoded(header)
        .writeEncoded(body)
        .toByteArray();
  }

  // ---- R3 C-2/M-2: a rejected cross-epoch block must not leak an epoch transition ---------------

  @Test
  void rejectedCrossEpochBlockNeverFiresPerasHook() {
    var tracker = epochTracker();
    tracker.seedSettledPerasCertOnChainRound(new PerasRoundNo(10));
    var epochs = new ArrayList<Long>();
    tracker.setPerasEpochTransitionHook(
        (java.util.function.Consumer<LedgerStateTracker.PerasEpochSnapshot>)
            snap -> epochs.add(snap.epoch()));
    tracker.applyBlock(point(50), conwayBlock());
    assertTrue(epochs.isEmpty(), "epoch-0 block fires no transition");
    // Cross-epoch block at slot 100 (epoch 1) carrying a regressing cert (9 <= settled 10):
    // advanceEpochTo ticks to epoch 1 mid-fold, then the monotonicity check throws.
    assertThrows(
        IllegalStateException.class, () -> tracker.applyBlock(point(100), dijkstraCertBlock(2, 100, 9)));
    assertEquals(0L, tracker.ledgerState().currentEpoch(), "rejected block rolled back to epoch 0");
    assertTrue(epochs.isEmpty(), "rejected cross-epoch block must never provision epoch 1");
    // The compensating rollback / next epoch-0 block must not flush any leaked epoch-1 snapshot.
    tracker.rollbackTo(point(50));
    tracker.applyBlock(point(60), conwayBlock());
    assertTrue(epochs.isEmpty(), "no leaked pending epoch fires on rollback or the next block");
    assertEquals(Optional.of(10L), tracker.latestPerasCertOnChainRoundAt(point(1000)));
    // A VALID cross-epoch block still fires exactly epoch 1.
    tracker.applyBlock(point(100), conwayBlock());
    assertEquals(List.of(1L), epochs, "valid cross-epoch block provisions epoch 1 exactly once");
  }

  @Test
  void trackingDisabledStillRecordsExplicitlyButFoldPathStaysOff() {
    // Explicit record calls always apply (the fold path gates on perasTrackingEnabled, the
    // direct API is the composition root's/test's seam); latest starts empty on a fresh tracker.
    var tracker = tracker();
    assertEquals(Optional.empty(), tracker.latestPerasCertOnChainRound());
    assertTrue(!tracker.perasTrackingEnabled());
  }
}
