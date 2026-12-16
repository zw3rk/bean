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

import static com.zw3rk.bean.node.FullNodeMain.genesisClockOverridesNamedTable;
import static com.zw3rk.bean.node.FullNodeMain.networkSystemStart;
import static com.zw3rk.bean.node.FullNodeMain.seedMempoolProtocolMajor;
import static com.zw3rk.bean.node.FullNodeMain.slotTimeFromGenesis;

import com.zw3rk.bean.consensus.GenesisVrfReplay;
import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.consensus.TPraosVrf;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.CollateralFeeRecorder;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotBundleLoader;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.sync.SyncTimers;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.CollateralFeeStore;
import com.zw3rk.bean.storage.EbTxStore;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongFunction;

/**
 * Snapshot and overlay boot for {@link FullNodeMain}: loading and verifying the snapshot bundle,
 * the snapshot validators, resuming the UTxO overlay, replaying the settled chain into the core
 * sink, and the from-genesis overlay and certificate-state rebuilds.
 *
 * <p>ARCH-GOD: moved verbatim out of {@code FullNodeMain} (a pure move; no behaviour change). The
 * logger keeps {@code FullNodeMain}'s name so the log lines are unchanged.
 */
final class SnapshotBoot {

  // The logger keeps FullNodeMain's name so every moved log line reads exactly as before.
  private static final System.Logger LOG = System.getLogger(FullNodeMain.class.getName());

  private SnapshotBoot() {}

  /**
   * Boot stage: the fast-restart local settled replay on the snapshot path. Extracted verbatim from
   * {@link FullNodeMain#run}.
   */
  static void replaySettledChainIntoCoreSink(
      byte[] snapshotStateBytes,
      BlockSink settledReplayCoreSink,
      LiveUtxo snapshotUtxo,
      ChainDb chainDb,
      BlockSink replaySink,
      HeaderMonitor replayNonceMonitor,
      SyncTimers syncTimers,
      BlockSink orderingSink) {
    // Fast-restart local replay (lode/research/consensus/fast-restart-rca.md): on the snapshot
    // path a live ledger tracker forces a UTxO fresh-fold from the snapshot (#157 — σ is not
    // persisted, so resuming the overlay ahead of it desyncs σ). Without this, the follow then
    // re-fetched EVERY block in [snapshot, tip] over the NETWORK (~23 slots/s, ~28 min every
    // restart) even though that settled residue is already on local disk (ChainDb's settler
    // drains
    // it to the ImmutableDb). Replay that local settled chain through the CORE state sink now —
    // fold-only, idempotent per point, UTxO + σ in lockstep — so the sink advances to the settled
    // tip at disk speed and the follow below resumes at the tip, fetching only the volatile tail.
    // No-op for a pure relay (its overlay resumed near the tip) and for a fresh snapshot boot (an
    // empty store — the follow / opt-in turbo then fetches the residue). The from-genesis path
    // has
    // its own analog (FromGenesisCertStateReplay, #117); this is the snapshot-path counterpart.
    if (snapshotStateBytes != null
        && settledReplayCoreSink != null
        && snapshotUtxo != null
        && snapshotUtxo.currentPoint() != null) {
      // The replayed headers also evolve the single-peer header monitor (NonceFoldSink): without
      // the fold a boot from a pre-freeze snapshot after the randomness freeze leaves the
      // candidate at its snapshot value, so the next epoch nonce η is wrong (enforce wedge at
      // the boundary + wrong --next). A null monitor keeps the pure ledger replay for sinks
      // that never serve nonce-derived queries (ParallelSettledReplay null-guards the sink).
      BlockSink nonceAwareSink = new NonceFoldSink(replaySink, replayNonceMonitor);
      // RT3: refuse to fold a gapped store. A restart that fresh-folds from the snapshot needs
      // every block above it; history retention used to prune them (its floor was the overlay's
      // resume point, which this path does not resume from), and the replay then folded the
      // retained suffix straight onto the snapshot: a UTxO missing every pruned block, which
      // refused the canonical chain ("no collateral inputs in the UTxO") and wedged the node.
      refuseGappedReplay(chainDb, snapshotUtxo.currentPoint());
      // R6/F3: refuse a monitor/overlay (P, C] gap. The header monitor is seeded at the snapshot
      // (P) but the replay folds from the resumed overlay (C) — on a TRUST/relay resume C > P,
      // the (P, C] headers never reach the monitor, and nextEpochNonceFrozen() is confidently
      // wrong (a wrong-η enforce wedge or a wrong --next). A virgin monitor proves the gap: it
      // was seeded at P and folded nothing, so (P, C] is truly missed.
      refuseMonitorNonceGap(snapshotStateBytes, snapshotUtxo.currentPoint(), replayNonceMonitor);
      // Part 3 (owner directive: as CPU-bound / as fast as possible): decode the local settled
      // chain
      // in parallel across the cores while applying it in chain order — byte-identical to the
      // serial
      // fold (ParallelSettledReplayTest pins UTxO + σ + η parity), just no longer
      // single-threaded.
      // Escape hatch -Dcardano.bean.replay.parallel=false restores the serial driver.
      // B1 (live 2026-12-01): hold the adoption ordering lock across the whole rebuild — repair,
      // walk, and shortfall check. ProductionStage already started the forge, so without the lock
      // a self-adoption could land between the rollback and the window fold and re-wedge the node.
      // The per-call guard on the replay sink serializes single applies but not the sequence.
      try (BlockSink.AdoptionScope ignored = ordering(orderingSink)) {
        if (Boolean.parseBoolean(System.getProperty("cardano.bean.replay.parallel", "true"))) {
          ParallelSettledReplay.rebuild(
              chainDb, nonceAwareSink, snapshotUtxo.currentPoint(), syncTimers);
        } else {
          SettledSinkReplay.rebuild(
              chainDb, nonceAwareSink, snapshotUtxo.currentPoint(), syncTimers);
        }
      }
    }
  }

  /**
   * The slot length of the CON-2 header wall-clock ceiling: the genesis {@code slotLength} when the
   * genesis clock applies ({@code genesis != null}), else one second. AD136: taken from the
   * millisecond view, which keeps a fractional genesis slotLength (0.2 s); the whole-seconds view
   * truncates it to a zero-length slot.
   */
  static Duration headerClockSlotLength(ShelleyGenesis genesis) {
    return genesis == null ? Duration.ofSeconds(1) : Duration.ofMillis(genesis.slotLengthMillis());
  }

  /**
   * The ordering lock for a boot replay: the coordinator's adoption lock (the one {@code
   * adoptLocal} and every reorg's sink phase take) or a no-op. Same downcast as {@link
   * DeepReanchorRederive}: the replay sinks the boot passes are per-call guards, not the
   * coordinator itself, so the coordinator arrives separately (null in tests, which need no
   * lock). Reentrant, so nesting a replay inside an already-held lock stays safe. Lock order
   * (E21): lock first, then the chainDb monitor briefly per store read — the replay never holds
   * the monitor across a sink call, so there is no cycle.
   */
  private static BlockSink.AdoptionScope ordering(BlockSink orderingSink) {
    return orderingSink instanceof AdoptionSinkCoordinator c
        ? c.orderingLock()
        : BlockSink.AdoptionScope.NONE;
  }

  /**
   * R7/B1: seed a virgin single-peer monitor at the resume point from the resume's nonce
   * checkpoint, closing the (P, C] gap the gap guard below would otherwise refuse. Seeds only on
   * an exact, provable match — the checkpoint names exactly {@code resumeFrom} (slot and hash),
   * its epoch is the epoch that slot falls in (the ZD11/ZD62 state-to-point pairing), and it is
   * resumable on this store ({@link FullNodeMain#resumableCheckpoint}: on our chain, not ahead of
   * our tip). Anything else (absent, another point, a mismatched epoch, unresumable) leaves the
   * monitor virgin and returns {@code false}, so the guard below still refuses a genuinely
   * unprovable gap. A non-virgin monitor (whatever fed it owns the (P, C] accounting) and a null
   * monitor (the multi-peer replay, which never reads it) are left alone. Returns whether the
   * monitor was seeded. Package-visible for tests.
   */
  static boolean seedMonitorAtResume(
      HeaderMonitor monitor,
      LedgerPoint resumeFrom,
      Optional<PraosNonceCheckpoint> nonceCk,
      EpochSchedule epochs,
      ChainDb chainDb) {
    if (monitor == null
        || monitor.hasFolded()
        || resumeFrom == null
        || nonceCk == null
        || nonceCk.isEmpty()
        || epochs == null
        || chainDb == null) {
      return false;
    }
    PraosNonceCheckpoint ck = nonceCk.get();
    if (ck.slot() != resumeFrom.slot() || !Arrays.equals(ck.hash(), resumeFrom.hash())) {
      return false;
    }
    if (ck.epoch() != epochs.epochOf(ck.slot())) {
      return false;
    }
    if (FullNodeMain.resumableCheckpoint(chainDb, ck).isEmpty()) {
      return false;
    }
    monitor.seedFromCheckpoint(ck);
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "↻ seeded the header monitor at the resume point (slot %d, epoch %d) from the nonce"
                + " checkpoint — the (snapshot, resume] headers need no re-fold",
            ck.slot(), ck.epoch()));
    return true;
  }

  /**
   * RT3: stop the boot when the chain store no longer holds the blocks right above {@code base},
   * the point the replay folds from (the gap test of {@link DeepReanchorRederive#baseGap}).
   * Package-visible for tests.
   */
  static void refuseGappedReplay(ChainDb chainDb, LedgerPoint base) {
    Optional<String> gap = DeepReanchorRederive.baseGap(chainDb, base);
    if (gap.isPresent()) {
      throw new IllegalStateException(
          "the ledger folds from slot "
              + base.slot()
              + " at this boot, but "
              + gap.get()
              + " (history retention). Folding the rest would leave the UTxO without those blocks."
              + " Move the --db-dir aside and boot from a fresh snapshot. To keep a pruned store"
              + " restartable, run with -Dcardano.bean.ledger.checkpoint=true"
              + " -Dcardano.bean.ledger.checkpoint.trust=true, so a restart resumes at the settled"
              + " ledger checkpoint instead of folding from the snapshot.");
    }
  }

  /**
   * R6/F3: stop the boot when the replay would fold ahead of the header monitor's seed. The monitor
   * is seeded at the snapshot (P) but the replay folds from the resumed overlay ({@code resumeFrom},
   * C) — on a TRUST/relay resume C is past P, the (P, C] headers never reach the monitor, and
   * {@code nextEpochNonceFrozen()} is then confidently wrong (a wrong-η enforce wedge or a wrong
   * {@code --next}). A virgin monitor proves the gap: seeded at P, folded nothing, so (P, C] is
   * truly missed. A {@code null} monitor (a pure ledger replay for sinks that never serve
   * nonce-derived queries) or a non-virgin one (whatever fed it owns the (P, C] accounting) is not
   * refused. An unloadable snapshot point ({@code null}, at-origin) cannot name P, so it is not
   * refused either — the RT3 gap check above still guards the ledger side. Package-visible for
   * tests.
   */
  static void refuseMonitorNonceGap(
      byte[] snapshotStateBytes, LedgerPoint resumeFrom, HeaderMonitor monitor) {
    if (monitor == null || monitor.hasFolded()) {
      return;
    }
    LedgerPoint base = SnapshotLoader.loadChainPoint(snapshotStateBytes);
    if (base != null && !resumeFrom.equals(base)) {
      throw new IllegalStateException(
          "the settled replay folds from the resumed overlay at slot "
              + resumeFrom.slot()
              + " but the header monitor was seeded at the snapshot at slot "
              + base.slot()
              + ": the headers in between would never fold into the monitor, leaving the next"
              + " epoch nonce confidently wrong. Fresh-fold the overlay from the snapshot (move the"
              + " --db-dir aside and boot from the snapshot) instead of resuming ahead of it.");
    }
  }

  /**
   * Boot stage: the from-genesis (snapshot-less) UTxO volatile-window resume. Extracted verbatim
   * from {@link FullNodeMain#run}; see the comment inside for why it is confined to the LSM path.
   */
  static void replayFromGenesisUtxoWindow(
      byte[] snapshotStateBytes,
      LiveUtxo snapshotUtxo,
      BlockSink foldedUtxoSink,
      ChainDb chainDb,
      BlockSink orderingSink) {
    // From-genesis (snapshot-LESS) resume: re-apply the local UTxO volatile window (RCA:
    // lode/research/storage/utxo-resume-loses-volatile-window.md). The block above re-applies the
    // local chain into the whole core sink ONLY on the snapshot path; the from-genesis boot
    // re-folds σ (FromGenesisCertStateReplay) and η (FromGenesisEpochNonce) from the whole local
    // chain but leaves the off-heap UTxO overlay at its durable checkpoint, and the follow then
    // seeds at the LOCAL chain tip and validates forward — so nothing ever re-applies the window
    // (checkpoint, local-tip] into the UTxO. Since fix (1) bounded the fold to the durable tip
    // (the window is no longer settled into the runs), every recent (< k deep) UTxO — that day's
    // wallet funding — was dropped on every from-db resume until a genesis resync. Re-apply that
    // window here into the UTxO sub-sink ONLY (foldedUtxoSink — NOT the composed followSink,
    // whose
    // σ/η/gov are already at the tip and must not be re-fed), reusing SettledSinkReplay. Bounded
    // (< k blocks), idempotent per point, and fail-graceful (a per-block throw stops at the last
    // good point). Off the SnapshotUtxoLsm path the corruption class cannot arise (no durable
    // runs), so this is confined to it — the same guard as the DeepReanchorRederive wiring.
    if (snapshotStateBytes == null
        && snapshotUtxo instanceof SnapshotUtxoLsm lsmResume
        && foldedUtxoSink != null
        && lsmResume.currentPoint() != null) {
      // B1 (live 2026-12-01): same ordering lock as the settled replay above — the from-genesis
      // window re-folds through the same repair, and the forge is live here too.
      try (BlockSink.AdoptionScope ignored = ordering(orderingSink)) {
        ResumeUtxoReplay.rebuild(chainDb, foldedUtxoSink, lsmResume.currentPoint());
      }
    }
  }

  /**
   * The OverlayResumePolicy outcome: the possibly-advanced snapshotPoint + the #157 σ-resume flag.
   */
  record OverlayResume(Point snapshotPoint, boolean sigmaResume) {}

  /**
   * Whether a TRUST resume may keep the checkpoint. Beside the validated checkpoint it needs the
   * sidecar at the same point with a usable pulser freeze (WS25 High 3, WS38 L2) and, WS46 (b), the
   * committee hot keys at that point: the gov checkpoint does not carry them, and the snapshot's
   * keys miss every authorization made since. WS48: and a freeze that names the committee it seats,
   * which the resume restores (the snapshot's misses every committee enacted since).
   * Package-visible for the regression test.
   */
  static boolean trustLedger(
      boolean trustResume, java.nio.file.Path dbDir, Point checkpointPoint, EpochSchedule epochs) {
    if (!trustResume) {
      return false;
    }
    if (!RatifyMonitor.checkpointCarriesPulserFreeze(dbDir, checkpointPoint, epochs)) {
      LOG.log(
          System.Logger.Level.WARNING,
          "↻ #157 TRUST resume refused: checkpoint has no persisted pulser freeze —"
              + " fresh-folding from the snapshot (forced DRComplete)");
      return false;
    }
    if (com.zw3rk.bean.diagnostics.checkpoint.PulserFreezeSidecarStore.loadCommitteeHotKeys(
            dbDir, checkpointPoint)
        .isEmpty()) {
      LOG.log(
          System.Logger.Level.WARNING,
          "↻ #157 TRUST resume refused: the checkpoint sidecar carries no committee hot keys —"
              + " fresh-folding from the snapshot (WS46)");
      return false;
    }
    if (!RatifyMonitor.checkpointCarriesCommittee(dbDir, checkpointPoint)) {
      LOG.log(
          System.Logger.Level.WARNING,
          "↻ #157 TRUST resume refused: the checkpoint's freeze does not name its committee —"
              + " fresh-folding from the snapshot (WS48)");
      return false;
    }
    return true;
  }

  /**
   * Reconcile a reopened snapshot-path overlay with the checkpoint policy (OverlayResumePolicy):
   * TRUST-resume keeps the overlay at the validated checkpoint (σ/gov/η resume there); an untrusted
   * checkpoint resumes only when the chain store holds its block (else rebuild from the snapshot);
   * with a live σ tracker a divergent overlay is fresh-folded from the snapshot base (#157).
   * Extracted verbatim from the boot sequence (GOD-2); behaviour-identical. Verified by
   * FullNodeSnapshotBootHarnessTest, incl. the double-boot resume scenario.
   */
  static OverlayResume resumeSnapshotOverlay(
      LiveUtxo snapshotUtxo,
      LedgerPoint basePoint,
      byte[] snapshotStateBytes,
      boolean trustResume,
      ChainDb chainDb,
      Point snapshotPoint,
      java.nio.file.Path dbDir,
      Point checkpointPoint,
      EpochSchedule epochs) {
    boolean sigmaResumeEngaged = false;
    if (snapshotUtxo != null && basePoint != null && snapshotUtxo.currentPoint() != null) {
      LedgerPoint resume = snapshotUtxo.currentPoint();
      // TRUST without the pulser sidecar ratifies the next boundary from this epoch's votes
      // (WS25 High 3). A sidecar whose point is not the checkpoint's is ignored. Fresh-fold
      // from the snapshot instead; the snapshot's forced DRComplete is the pulser.
      //
      // WS38 L2: the gate must apply the SAME epoch-match check installPulserSidecar applies
      // (the 3-arg overload), or a sidecar that passes this gate can still fail the install —
      // engaging TRUST with no freeze, which starts H1's missing-pulser cascade at the very next
      // boundary.
      boolean trustLedger = trustLedger(trustResume, dbDir, checkpointPoint, epochs);
      OverlayResumePolicy.Start start =
          OverlayResumePolicy.decide(snapshotStateBytes != null, resume, basePoint, trustLedger);
      if (start == OverlayResumePolicy.Start.RESUME_FROM_CHECKPOINT && trustLedger) {
        // #157 producer TRUST resume: keep the overlay at the validated settled point and let the
        // boot replay fold only (settledPoint, tip] from local disk (the settled residue + the #20
        // volatile fragment). Unlike the relay resume below we do NOT roll the chain back — the
        // whole
        // local chain beyond the settled point is folded forward, so σ + UTxO advance in lockstep.
        snapshotPoint = Point.at(resume.slot(), resume.hash());
        sigmaResumeEngaged = true;
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "↻ #157 TRUST resume: keeping the live UTxO overlay at the validated checkpoint"
                    + " slot %d — σ+gov+η resume here; folding only (checkpoint, tip] locally",
                resume.slot()));
      } else {
        switch (start) {
          case RESUME_FROM_CHECKPOINT -> {
            var tip = chainDb.tip();
            boolean aligned =
                tip.isEmpty()
                    || Arrays.equals(tip.get().hash(), resume.hash())
                    || chainDb.rollbackTo(resume.hash());
            if (aligned) {
              snapshotPoint = Point.at(resume.slot(), resume.hash());
              LOG.log(
                  System.Logger.Level.INFO,
                  String.format(
                      "↻ resuming the live UTxO from slot %d (checkpoint)", resume.slot()));
            } else {
              snapshotUtxo.reset(
                  basePoint); // ChainDb lacks the checkpoint's block → rebuild from snapshot
            }
          }
          case FRESH_FOLD_FROM_SNAPSHOT -> {
            // Only act if the overlay is actually ahead — else it is already at the base, nothing
            // to
            // do. Ahead + a ledger tracker ⇒ discard the resumed overlay and rebuild from the
            // snapshot.
            if (resume.slot() > basePoint.slot() && !resume.equals(basePoint)) {
              snapshotUtxo.reset(basePoint);
              LOG.log(
                  System.Logger.Level.INFO,
                  String.format(
                      "↻ ledger tracker active — fresh-folding the live UTxO from snapshot slot %d"
                          + " (overlay resume would desync σ, #157)",
                      basePoint.slot()));
            }
          }
        }
      }
    }
    return new OverlayResume(snapshotPoint, sigmaResumeEngaged);
  }

  /**
   * Reconcile a reopened from-genesis overlay with the local chain store (the pure
   * GenesisOverlayResume decision): reset-to-genesis on genuine divergence, realign when ahead on
   * the same chain, resume on benign checkpoint-lag. Extracted verbatim from the boot sequence
   * (GOD-2); behaviour-identical. Verified by the double-boot from-genesis harness scenario.
   */
  static void reconcileFromGenesisOverlay(LiveUtxo snapshotUtxo, ChainDb chainDb, Path dbDir) {
    // A recovered closure asked for a re-fold. A diverged overlay looks IDENTICAL to a healthy
    // one by its points, so only this marker can turn the restart into a repair.
    boolean refoldRequired = com.zw3rk.bean.node.leios.LeiosRefoldMarker.present(dbDir);
    if (refoldRequired) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 Leios REFOLD PENDING — rebuilding the UTxO overlay from genesis over the local"
              + " chain store, then clearing "
              + com.zw3rk.bean.node.leios.LeiosRefoldMarker.path(dbDir));
    }
    LedgerPoint resume = snapshotUtxo.currentPoint();
    Optional<LedgerPoint> tip = chainDb.tip().map(b -> new LedgerPoint(b.slotNo(), b.hash()));
    // A point is on the chain store's chain iff the store holds a block at its hash whose slot
    // matches — spanning the volatile + immutable stores (ChainDb.get). A pure read; no mutation.
    java.util.function.Predicate<LedgerPoint> onChain =
        p -> chainDb.get(p.hash()).filter(b -> b.slotNo() == p.slot()).isPresent();
    // AD15: an ahead checkpoint realigns only with PROOF that it descends from the store tip: the
    // tip (slot AND hash) must lie in the lineage recorded with the checkpoint. A fork that
    // diverged below the tip, or a checkpoint from a build without a lineage, is unproven and
    // takes the reset.
    boolean aheadLineageProven = tip.map(snapshotUtxo::checkpointLineageContains).orElse(false);
    switch (GenesisOverlayResume.decide(
        Optional.ofNullable(resume), tip, onChain, refoldRequired, aheadLineageProven)) {
      case RESET_TO_GENESIS -> {
        // A genuine divergence (a fork, or an ahead checkpoint over an empty/wiped store): the
        // checkpoint is on a chain the local store does not hold and there is no tip to realign
        // onto. Reset to genesis so the overlay rebuilds cleanly from slot 0 (avoids serving a
        // stale, off-chain UTxO set — magic-164 2026-06-25).
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "↻ from-genesis: reopened durable UTxO overlay (checkpoint slot %d) diverges from"
                    + " the chain store (%s) — its checkpoint is not on the chain we hold;"
                    + " resetting the overlay to genesis so it rebuilds cleanly from slot 0 (avoids"
                    + " serving a stale, off-chain UTxO set — magic-164 2026-06-25)",
                resume == null ? -1 : resume.slot(),
                tip.map(t -> "tip slot " + t.slot()).orElse("empty")));
        snapshotUtxo.reset(LedgerPoint.GENESIS);
        // The rebuild this marker asked for is now under way — clear it, or EVERY boot rebuilds.
        com.zw3rk.bean.node.leios.LeiosRefoldMarker.clear(dbDir);
      }
      case REALIGN_TO_TIP -> {
        // #84 — the benign volatile-lost restart: the overlay checkpoint #83's periodic persist
        // wrote at the live tip is AHEAD of the chain store's durable tip (a non-clean restart
        // dropped the store's <k blocks), but both sit on the SAME chain. Realign the overlay
        // DOWN to the chain-store tip (the #74 rewind primitive) — discarding only the ahead part
        // (tip, checkpoint] (which the follow re-fetches forward) and PRESERVING the runs ≤ tip —
        // instead of resetting to genesis (which forced a never-finishing from-genesis rebuild on
        // every restart; live: checkpoint slot 2391390 vs chain-store tip 2343292, magic-164
        // 2026-06-26). tip is necessarily present here (REALIGN_TO_TIP requires a non-empty tip).
        LedgerPoint to = tip.orElseThrow();
        boolean rewound = snapshotUtxo.realignTo(to);
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "↻ from-genesis: reopened durable UTxO overlay (checkpoint slot %d) is ahead of the"
                    + " chain store (tip slot %d) but on the same chain — %s to the tip and"
                    + " re-following the (tip, checkpoint] window forward (no from-genesis"
                    + " rebuild)",
                resume == null ? -1 : resume.slot(),
                to.slot(),
                rewound ? "realigned the overlay" : "the overlay was already at/behind the tip"));
      }
      case RESUME -> {
        if (resume != null
            && resume.slot() != 0
            && tip.map(t -> t.slot() > resume.slot()).orElse(false)) {
          // A benign lag (checkpoint below the tip, on-chain): log that we resume over the
          // existing runs (no rebuild) so an operator can tell this apart from the realign/reset
          // paths in the logs.
          LOG.log(
              System.Logger.Level.INFO,
              String.format(
                  "↻ from-genesis: reopened durable UTxO overlay (checkpoint slot %d) lags the"
                      + " chain store (tip slot %d) but is on-chain — resuming over the existing"
                      + " runs and re-applying the lag-gap from local storage (no from-genesis"
                      + " rebuild)",
                  resume.slot(), tip.get().slot()));
        }
      }
    }
  }

  /**
   * #117/#193/WP9 from-genesis CertState rebuild: replay the local durable chain (genesis→tip)
   * through the tracker before the follow starts — including EB-carried certs resolved
   * sidecar-first (with the legacy slot-only fallback) and a never-throwing targeted closure fetch
   * that persists through to the sidecar. Extracted verbatim from the boot sequence (GOD-2);
   * behaviour-identical. The from-genesis guard stays at the call site.
   */
  static long rebuildFromGenesisCertState(
      ChainDb chainDb,
      LedgerStateTracker ledgerStateTracker,
      EbTxStore ebTxStore,
      NodeConfig.LeiosWire wire,
      NetworkTarget target,
      List<String> peerRoots) {
    return rebuildFromGenesisCertState(
        chainDb, ledgerStateTracker, ebTxStore, wire, target, peerRoots, null, null, 0, null);
  }

  /**
   * As above, with the WS44 collateral-fee record. The rebuild folds σ alone, so it reads each
   * phase-2-invalid transaction's forfeited collateral from {@code collateralFees} (the tracker is
   * already wired to it). A store that is not {@linkplain CollateralFeeStore#completeFromGenesis
   * complete from genesis} — the chain was followed before the record existed — is backfilled once,
   * on this boot: the same walk folds a scratch UTxO built from {@code genesisUtxo} (the
   * from-genesis base the live overlay was built from) through a {@link CollateralFeeRecorder}
   * <em>before</em> σ, so every record is written just before σ reads it. The live overlay is not
   * touched. The scratch overlay lives under {@code scratchDir} and is deleted afterwards. A
   * scratch-UTxO failure never stops the boot: σ keeps folding and quarantines on the records it
   * then lacks, and the store stays incomplete so the next boot tries again. A cold boot (an empty
   * chain store) is complete by construction: the live UTxO sink records every block from genesis.
   */
  static long rebuildFromGenesisCertState(
      ChainDb chainDb,
      LedgerStateTracker ledgerStateTracker,
      EbTxStore ebTxStore,
      NodeConfig.LeiosWire wire,
      NetworkTarget target,
      List<String> peerRoots,
      CollateralFeeStore collateralFees,
      RawUtxoStore genesisUtxo,
      int networkId,
      Path scratchDir) {
    return rebuildFromGenesisCertState(
        chainDb,
        ledgerStateTracker,
        ebTxStore,
        wire,
        target,
        peerRoots,
        collateralFees,
        genesisUtxo,
        networkId,
        scratchDir,
        null,
        null,
        null,
        null);
  }

  /**
   * As above, folding {@code governance} and the RATIFY {@code monitor} together with σ, in the
   * live composite's order ({@link FromGenesisCertStateReplay#stateFold}), so a warm restart
   * rebuilds governance, the committee, the parameters and the monitor's freezes as well as σ, and
   * σ gets the deposit returns the monitor answers at each boundary (WS56). The one-time collateral
   * backfill walk folds its scratch UTxO in front of the same three. Both {@code null} is the
   * σ-only rebuild.
   */
  static long rebuildFromGenesisCertState(
      ChainDb chainDb,
      LedgerStateTracker ledgerStateTracker,
      EbTxStore ebTxStore,
      NodeConfig.LeiosWire wire,
      NetworkTarget target,
      List<String> peerRoots,
      CollateralFeeStore collateralFees,
      RawUtxoStore genesisUtxo,
      int networkId,
      Path scratchDir,
      GovernanceTracker governance,
      RatifyMonitor monitor,
      java.util.function.LongFunction<com.zw3rk.bean.consensus.leios.LeiosParams>
          leiosParamsForEpoch,
      com.zw3rk.bean.consensus.runtime.EpochSchedule leiosEpochs) {
    final BlockSink fold =
        FromGenesisCertStateReplay.stateFold(ledgerStateTracker, governance, monitor);
    // #193: fold EB-carried certs the RB-only replay would miss, resolved from the durable
    // sidecar (populated by the live persist-through below on prior runs). Empty on a cold boot
    // or a non-Leios net (ebTxStore == null) ⇒ behaviour-identical to the historical RB-only
    // 2-arg rebuild. This is the boot-path seam FromGenesisCertStateReplay documents.
    // WP9: the boot replay's targeted closure fetch deposits into its own relay store (the
    // live demo store is built later), persisting through to the sidecar (#193) so the fetch
    // is durable; the resolver unions sidecar + fetch deposits.
    final com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore bootFetchStore =
        wire != NodeConfig.LeiosWire.NONE
            ? new com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore()
            : null;
    if (bootFetchStore != null && ebTxStore != null) {
      bootFetchStore.setEbTxObserver(
          (slot, ebHash, txs) -> {
            try {
              if (!txs.isEmpty() && !ebTxStore.contains(slot, ebHash)) {
                ebTxStore.put(slot, ebHash, txs);
              }
            } catch (RuntimeException persistFailed) {
              LOG.log(
                  System.Logger.Level.WARNING,
                  "⚠️ boot closure-fetch persist failed at slot " + slot + ": " + persistFailed);
            }
          });
    }
    EbFoldingBlockSink.ClosureResolver bootEbTxs =
        (slot, ebHash) -> {
          if (ebTxStore != null) {
            // S-EBTX-GROW: the replay asks only for certified EBs' closures (the parent a CertRB
            // certifies), so this is where the whole local chain's certified set is rebuilt.
            ebTxStore.markCertified(slot, ebHash);
            Optional<List<byte[]>> sidecar = ebTxStore.get(slot, ebHash);
            if (sidecar.isPresent() && !sidecar.get().isEmpty()) {
              return sidecar;
            }
            // P1: a store written by a pre-(slot, EB hash) bean holds slot-only records. Serve
            // them so an in-place upgrade keeps its EB history, but say so loudly — a slot-only
            // resolution cannot tell two EBs announced at the same slot apart.
            Optional<List<byte[]>> legacy = ebTxStore.getLegacyBySlot(slot);
            if (legacy.isPresent() && !legacy.get().isEmpty()) {
              LOG.log(
                  System.Logger.Level.WARNING,
                  String.format(
                      "⚠️ LEIOS legacy EB closure: slot %d resolved WITHOUT an EB-hash binding"
                          + " (pre-P1 sidecar record) — it may not be the certified EB's closure."
                          + " Refold with a rebuilt sidecar to converge.",
                      slot));
              return legacy;
            }
          }
          return bootFetchStore != null ? bootFetchStore.txsFor(slot, ebHash) : Optional.empty();
        };
    final com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSources bootClosureSources =
        com.zw3rk.bean.node.leios.LeiosClosureSourceResolver.resolve(target, peerRoots);
    EbFoldingBlockSink.ClosureFetcher bootFetcher =
        bootFetchStore == null
            ? EbFoldingBlockSink.ClosureFetcher.NONE
            : (announceSlot, ebHash) -> {
              try {
                // MULTI-SOURCE (2026-08-26): the boot replay sweeps every closure source too.
                // This is the path that re-folds a diverged ledger, so it is the LAST place
                // that should be able to miss a closure one other peer would have served.
                // Explicitly NOT offer-only gated (the no-book sweep overload): the replay runs
                // before any offer intake exists, so no book could tell it who offered what —
                // gating it would wedge the boot under offerOnly instead of protecting a relay.
                // The live paths (CertRB backstop, prefetch, ladder) enforce offer-only once
                // the book exists.
                // consensus#2513: the no-book overload is still offer-only gated (a null book
                // dials nothing under offerOnly), so this certified fetch presents the ring as
                // offerers via LeiosBootWiring.certifiedOfferBook — the replay only ever asks
                // for EBs a certificate in the chain already proves exist.
                var bootPoint =
                    new com.zw3rk.bean.network.protocols.leios.demo.DemoPoint(
                        announceSlot, ebHash);
                return bootClosureSources.sweep(
                    bootPoint,
                    com.zw3rk.bean.network.protocols.leios.demo.LeiosEbFollower
                        .TARGETED_REPLY_TIMEOUT_NANOS,
                    (source, point, replyTimeoutNanos) ->
                        LeiosBootWiring.fetchClosureAt(
                            source,
                            point,
                            bootFetchStore,
                            replyTimeoutNanos,
                            leiosParamsForEpoch,
                            leiosEpochs),
                    com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSources.AttemptObserver
                        .NONE,
                    LeiosBootWiring.certifiedOfferBook(bootPoint, bootClosureSources));
              } catch (RuntimeException never) {
                // ClosureFetcher contract: NEVER throws. fetchClosure already swallows
                // connection/protocol
                // failures internally (returns false); this backstop keeps any future fetchClosure
                // regression from escaping into the fold sink and wedging the follow — a miss is
                // handled
                // loudly by the body-only continue + the shared per-EB closure budget. (DEF-5:
                // KEEP.)
                return false;
              }
            };
    boolean backfill = collateralFees != null && !collateralFees.completeFromGenesis();
    if (backfill && chainDb.size() == 0) {
      collateralFees.markCompleteFromGenesis(); // cold boot: the live sink records from genesis
      backfill = false;
    }
    if (backfill && (genesisUtxo == null || scratchDir == null)) {
      LOG.log(
          System.Logger.Level.WARNING,
          "⚠️ collateral-fee record incomplete and no genesis UTxO base to backfill it from — σ"
              + " quarantines at the first phase-2-invalid transaction it cannot read");
      backfill = false;
    }
    final long folded;
    if (backfill) {
      folded =
          backfillCollateralFees(
              chainDb,
              fold,
              bootEbTxs,
              bootFetcher,
              collateralFees,
              genesisUtxo,
              networkId,
              scratchDir);
    } else {
      folded = FromGenesisCertStateReplay.rebuildThrough(chainDb, fold, bootEbTxs, bootFetcher);
    }
    // AD13: a replay that stopped early did not see every block; its certified set is incomplete.
    if (folded >= chainDb.size()) {
      markCertifiedSetAfterReplay(chainDb, ebTxStore);
    }
    return folded;
  }

  /**
   * S-EBTX-GROW: the replay walked every block the local chain holds and marked the EB each CertRB
   * certifies, so the in-memory certified set is now complete for the chain on disk. Only now may
   * the sidecar collect uncertified EBs; the live fold marks the rest.
   *
   * <p>E34-F3: a front-pruned store makes the replay refuse (STO25-1) and mark nothing, so the set
   * stays incomplete and collection stays off rather than dropping certified closures. Returns
   * whether the set was marked complete.
   */
  static boolean markCertifiedSetAfterReplay(ChainDb chainDb, EbTxStore ebTxStore) {
    if (ebTxStore == null || !FromGenesisCertStateReplay.holdsFromGenesis(chainDb)) {
      return false;
    }
    ebTxStore.markCertifiedSetComplete();
    return true;
  }

  /**
   * WS44 one-time backfill: the from-genesis rebuild's walk, through a scratch UTxO (recording each
   * block's forfeited collateral) and then {@code fold} (σ, with governance and the RATIFY monitor
   * when the boot has them — WS56). Marks the store complete only if the scratch UTxO folded every
   * block.
   */
  private static long backfillCollateralFees(
      ChainDb chainDb,
      BlockSink fold,
      EbFoldingBlockSink.ClosureResolver bootEbTxs,
      EbFoldingBlockSink.ClosureFetcher bootFetcher,
      CollateralFeeStore collateralFees,
      RawUtxoStore genesisUtxo,
      int networkId,
      Path scratchDir) {
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "↻ from-genesis: the collateral-fee record is not complete from genesis — backfilling"
                + " it ONCE: re-folding a scratch UTxO beside σ over %d local block(s) (the live"
                + " overlay is untouched)",
            chainDb.size()));
    long started = System.nanoTime();
    deleteRecursively(scratchDir); // a crashed earlier backfill's leftovers
    LsmUtxoStore scratchOverlay;
    try {
      scratchOverlay =
          LsmUtxoStore.create(
              scratchDir.resolve("overlay"),
              com.zw3rk.bean.storage.BloomFilter.DEFAULT_BITS_PER_KEY);
    } catch (java.io.IOException | RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "⚠️ collateral-fee backfill could not open its scratch UTxO; σ-only rebuild instead"
              + " (σ quarantines on the records it lacks): "
              + e);
      deleteRecursively(scratchDir);
      return FromGenesisCertStateReplay.rebuildThrough(chainDb, fold, bootEbTxs, bootFetcher);
    }
    boolean intact;
    long folded;
    try {
      SnapshotUtxoLsm scratch =
          new SnapshotUtxoLsm(
              null, networkId, genesisUtxo, scratchOverlay, LedgerPoint.GENESIS, null);
      CollateralBackfillSink sink =
          new CollateralBackfillSink(
              new CollateralFeeRecorder(scratch, CollateralFeeRecorder.of(scratch), collateralFees),
              fold);
      folded = FromGenesisCertStateReplay.rebuildThrough(chainDb, sink, bootEbTxs, bootFetcher);
      intact = sink.utxoIntact();
    } finally {
      try {
        scratchOverlay.close();
      } catch (RuntimeException ignored) {
        // scratch only; the directory is deleted next
      }
      deleteRecursively(scratchDir);
    }
    // ZD165: a front-pruned store makes the replay refuse (STO25-1) and fold ZERO blocks with the
    // scratch UTxO still "intact" — that is not a complete-from-genesis record, and marking it so
    // would consume the one-time backfill for good. Complete only if the chain really starts at
    // genesis (an empty chain is complete by construction, as at the cold-boot call site).
    boolean fromGenesis = FromGenesisCertStateReplay.holdsFromGenesis(chainDb);
    boolean complete = intact && fromGenesis && folded >= chainDb.size(); // AD13: not partial
    if (complete) {
      collateralFees.markCompleteFromGenesis();
    }
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "✓ from-genesis: collateral-fee backfill %s — %d block(s), %d block(s) with a record,"
                + " %.1f s",
            complete
                ? "complete"
                : fromGenesis ? "INCOMPLETE (retried next boot)" : "SKIPPED (front-pruned store)",
            folded,
            collateralFees.blockCount(),
            (System.nanoTime() - started) / 1e9));
    return folded;
  }

  /**
   * The backfill's sink: the recording scratch UTxO first, then σ (with governance and the monitor
   * in front of and behind it, WS56), for every block. A scratch-UTxO failure is contained (logged
   * once, the UTxO half stops) so the boot never fails on it; σ's own failures propagate exactly as
   * the rebuild's do.
   */
  private static final class CollateralBackfillSink implements BlockSink {
    private final BlockSink utxo;
    private final BlockSink sigma;
    private boolean utxoIntact = true;

    CollateralBackfillSink(BlockSink utxo, BlockSink sigma) {
      this.utxo = utxo;
      this.sigma = sigma;
    }

    boolean utxoIntact() {
      return utxoIntact;
    }

    private void utxo(Runnable apply) {
      if (!utxoIntact) {
        return;
      }
      try {
        apply.run();
      } catch (RuntimeException e) {
        utxoIntact = false;
        LOG.log(
            System.Logger.Level.WARNING,
            "⚠️ collateral-fee backfill: the scratch UTxO failed and stops here; σ continues and"
                + " quarantines on the records it lacks: "
                + e);
      }
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      utxo(() -> utxo.applyBlock(point, rawBlock));
      sigma.applyBlock(point, rawBlock);
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> ebTxBodies) {
      utxo(() -> utxo.applyBlock(point, rawBlock, ebTxBodies));
      sigma.applyBlock(point, rawBlock, ebTxBodies);
    }

    @Override
    public void applyCertifiedBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> closure) {
      utxo(() -> utxo.applyCertifiedBlock(point, rawBlock, closure));
      sigma.applyCertifiedBlock(point, rawBlock, closure);
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      utxo(() -> utxo.rollbackTo(point));
      sigma.rollbackTo(point);
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return sigma.appliedPoint();
    }
  }

  private static void deleteRecursively(Path dir) {
    if (dir == null || !java.nio.file.Files.exists(dir)) {
      return;
    }
    try (java.util.stream.Stream<Path> walk = java.nio.file.Files.walk(dir)) {
      walk.sorted(java.util.Comparator.reverseOrder())
          .forEach(
              p -> {
                try {
                  java.nio.file.Files.deleteIfExists(p);
                } catch (java.io.IOException ignored) {
                  // a leftover scratch file is deleted at the next backfill's start
                }
              });
    } catch (java.io.IOException ignored) {
      // as above
    }
  }

  /** The snapshot-path validators: phase-1/2 block validation + the Praos header monitor. */
  record Validators(BlockValidator blockValidator, HeaderMonitor headerMonitor) {}

  /**
   * Arm full validation from a loaded snapshot: upgrade the mempool to full Conway phase-1 over the
   * live UTxO view, build the BlockValidator (phase-2 enforce follows the posture), seed
   * validity-interval admission (snapshot slot + wall-clock slot where the network has a known
   * system start), and construct the Praos HeaderMonitor (fatal under enforce if it cannot be
   * built; absent — with a loud banner — on networks without a known system start). Extracted
   * verbatim from the boot sequence (GOD-2); behaviour-identical. Verified by
   * FullNodeSnapshotBootHarnessTest (non-null under enforce) and FullNodeBootHarnessTest (the
   * from-genesis path never calls this).
   */
  static Validators buildSnapshotValidators(
      byte[] snapshotStateBytes,
      LiveUtxo snapshotUtxo,
      Mempool mempool,
      int networkId,
      String network,
      boolean enforceValidation,
      boolean enforceBootstrapWitnesses,
      LedgerPoint basePoint,
      NetworkTarget target,
      PraosParams praos,
      com.zw3rk.bean.consensus.VrfKeyBinding vrfKeyBinding,
      Optional<ShelleyGenesis> shelleyGenesis,
      LongFunction<LeiosParams> leiosParamsForEpoch) {
    HeaderMonitor headerMonitor = null;
    ProtocolParams pparams = SnapshotLoader.loadProtocolParams(snapshotStateBytes);
    // A respun Musashi (--network leios, or an unnamed create-testnet-data net) takes its clock,
    // epoch length and forecast-horizon era parameters from the loaded genesis. Named public
    // networks keep the per-magic table, Byron prefix included.
    boolean genesisClock = shelleyGenesis.isPresent() && genesisClockOverridesNamedTable(network);
    SlotTime slotTime =
        genesisClock ? slotTimeFromGenesis(shelleyGenesis.get()) : SlotTime.forNetwork(network);
    // Wire the network SlotTime so the mempool's phase-2 builds validRange in POSIX (the ledger's
    // unit), not raw slots — else a time-locked tx falsely fails phase-2 and is wrongly rejected.
    mempool.setFullValidation(snapshotUtxo.liveView(), pparams, networkId, slotTime);
    // BEAN-AR2-26: and the snapshot's enacted protocol major (served pparams index 12).
    try {
      seedMempoolProtocolMajor(
          mempool,
          Math.toIntExact(
              Enact.protocolVersionOf(SnapshotLoader.rawProtocolParams(snapshotStateBytes))
                  .major()));
    } catch (RuntimeException unreadable) {
      LOG.log(
          System.Logger.Level.WARNING,
          "snapshot protocol version unreadable; the mempool costs phase-2 at the compiled-in"
              + " default until an enactment reaches it: "
              + unreadable);
    }
    BlockValidator blockValidator =
        new BlockValidator(snapshotUtxo.liveView(), pparams, networkId, enforceValidation);
    if (snapshotUtxo instanceof SnapshotUtxoLsm lsm) {
      // MONITOR captures this at hand-off. The live view above still follows the tip.
      blockValidator.setParentUtxoPin(lsm::pinnedLiveView);
      blockValidator.setParentPinClock(lsm::parentPinStale);
    }
    // D12: the judged-by-handed-view counter on /metrics.
    com.zw3rk.bean.node.perf.MetricsSections.shared()
        .register("boundary-view", blockValidator::boundaryViewMetrics);
    blockValidator.setBootstrapWitnessEnforce(enforceBootstrapWitnesses);
    // Phase-2: convert validity-interval slots → POSIX time in the ScriptContext (the ledger's
    // unit) so time-checking validators agree with the network.
    blockValidator.setSlotTime(slotTime);
    // Peer-adoption fast path: the block validator reuses Phase-2 verdicts this mempool already
    // verified at admission instead of re-running UPLC evaluation (fail-closed; any contract miss
    // falls back to full evaluation).
    blockValidator.setPhase2ReuseCache(mempool.phase2ReuseCache());
    // L-PRET: the POOL rule bounds a pool_retirement certificate's epoch against the CURRENT epoch
    // (cepoch < e <= cepoch + eMax), the one piece of chain context neither rule sequence already
    // had. Both the follow path and admission resolve it from the slot they already judge at. An
    // unnamed network leaves both inert — the bound must accept when its context is unknown, never
    // reject (#156).
    EpochSchedule snapshotEpochs = null;
    try {
      snapshotEpochs =
          genesisClock
              ? EpochSchedule.fromGenesis(shelleyGenesis.get().epochLength())
              : EpochSchedule.forNetwork(network);
    } catch (IllegalArgumentException unknownNetwork) {
      LOG.log(
          System.Logger.Level.INFO,
          "pool-retirement epoch bound: no epoch schedule for network '"
              + network
              + "' — the POOL eMax bound stays off");
    }
    if (snapshotEpochs != null) {
      blockValidator.setEpochOfSlot(snapshotEpochs::epochOf);
      mempool.setEpochOfSlot(snapshotEpochs::epochOf);
    }
    // HE-C6 flip (2026-06-27): phase-2 block-path enforce now FOLLOWS the enforce posture by
    // default (alongside header + phase-1). HE-C5 is discharged — per-epoch deployed cost models
    // (EpochCostModelTable) + enacted PV (EnactedProtocolVersion) made the from-genesis is_valid
    // aggregate a TRUE oracle, byte-exact across all eras (safeDirection=0/dangerous=0 over 5.7M
    // redeemers). Override this layer alone with -Dcardano.bean.phase2.enforce=true|false (see
    // BlockValidator.PHASE2_ENFORCE_PROPERTY); the mempool enforces phase-2 independently
    // (admission cannot fork).
    configurePhase2Posture(blockValidator, enforceValidation);
    LOG.log(
        System.Logger.Level.WARNING,
        enforceValidation
            ? "⚠ phase-1 block validation: ENFORCE mode — bean will REJECT blocks failing"
                + " phase-1 (only safe after a divergence-clean soak)"
            : "phase-1 block validation: monitor mode (logs divergences, never rejects)");
    if (basePoint != null) {
      mempool.setCurrentSlot(basePoint.slot()); // seed validity-interval admission at the snapshot
    }
    // TX-4 (OWNER 2026-11-02, "align to tip+1"): the mempool judges validity intervals at the
    // successor of the tip, as cardano-node's mempool does — it ticks its tip's ledger state to
    // `succ (tip slot)` and never reads the wall clock (ouroboros-consensus 2416493b,
    // Mempool/Impl/Common.hs tickLedgerState; Mempool/Update.hs implSyncWithLedger). An earlier
    // comment here claimed the opposite and wired a wall-clock slot; it is gone. The wall clock
    // below is the HEADER monitor's future-slot ceiling (CON-2), a different concern.
    Optional<Instant> systemStart =
        genesisClock
            ? networkSystemStart(target.magic(), shelleyGenesis)
            : networkSystemStart(target.magic());
    // CONS-1 (first increment): Praos header validation in MONITOR mode — validate each followed
    // header's operational cert, KES signature, VRF certificate and (where the issuer's stake is
    // known) the leader-stake threshold, logging any divergence without ever rejecting. The
    // monitor maintains the snapshot's PraosState nonce, evolving it per header and across epoch
    // boundaries, so validation extends past the snapshot epoch (the leadership threshold is
    // deferred there until the per-epoch stake distribution is maintained — see HeaderMonitor).
    // Gated to Preview/Preprod (where f = 1/20 and the linear epoch schedule hold). Defensive:
    // any
    // decode failure disables the monitor, never the node.
    if (systemStart.isPresent() && snapshotEpochs != null) {
      try {
        headerMonitor =
            new HeaderMonitor(
                SnapshotLoader.loadNonces(snapshotStateBytes),
                SnapshotLoader.loadEpoch(snapshotStateBytes),
                snapshotEpochs,
                SnapshotLoader.loadPoolDistr(snapshotStateBytes),
                SnapshotLoader.loadOcertCounters(snapshotStateBytes),
                // K-FPARAM / C-KESGEN: the genesis f, ⌈4k/f⌉ and KES bounds — the same instance
                // the forge and the multi-peer validators use.
                praos.activeSlotCoeff(),
                praos.randomnessStabilisationWindow(),
                praos.slotsPerKesPeriod(),
                praos.maxKesEvolutions());
        // HE-A1: in enforce mode the single-peer follow halts on a header bean rejects (a failed
        // Praos verify or an opcert-counter violation), rather than only logging the divergence.
        headerMonitor.setEnforce(enforceValidation);
        headerMonitor.setVrfKeyBinding(vrfKeyBinding); // #202: resolved once at boot
        // CON-2: the same wall-clock ceiling the multi-peer validators enforce — a pre-mined
        // future chain is counted (and refused in enforce mode) before it can evolve η.
        // Networks without a system start keep the unwired fail-open ceiling, as before.
        if (systemStart.isPresent()) {
          SlotClock headerClock =
              new SlotClock(
                  systemStart.get(),
                  headerClockSlotLength(genesisClock ? shelleyGenesis.get() : null));
          headerMonitor.setWallClockSlot(() -> headerClock.currentSlot(Clock.systemUTC()));
        }
        if (leiosParamsForEpoch != null) {
          headerMonitor.setLeiosParams(leiosParamsForEpoch);
        }
        // HDR27-1: upstream's HeaderSizeTooLarge envelope check. The block validator's view
        // follows enactments per epoch; without one (a block-free boot) the snapshot's own
        // served bound applies.
        if (blockValidator != null) {
          headerMonitor.setMaxBlockHeaderSizeAt(blockValidator::maxBlockHeaderSizeAt);
        } else {
          long snapMaxBh =
              SnapshotLoader.loadProtocolParams(snapshotStateBytes).maxBlockHeaderSize();
          headerMonitor.setMaxBlockHeaderSize(() -> snapMaxBh);
        }
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "🔎 Praos header monitor armed for epoch %d (%s)",
                SnapshotLoader.loadEpoch(snapshotStateBytes),
                enforceValidation ? "enforce — rejects diverging headers" : "monitor"));
      } catch (RuntimeException e) {
        // A-HIGH-14: under the enforce posture a monitor that cannot be built is FATAL.
        // Swallowing it to null left the node with no header validation, no tip-divergence forge
        // gate, and no follow-η source (resolveFollowEpochNonce(null, …) ⇒ the producer
        // self-maintains η from the snapshot seed, so every block it forges carries a wrong η and
        // is rejected) — all while the banner read "enforce (halts)". Monitor mode may still
        // degrade, but the banner then says so.
        EnforcementPosture.requireWiredUnderEnforce(
            enforceValidation, "Praos header validation (HeaderMonitor)", false, e);
        LOG.log(
            System.Logger.Level.WARNING,
            "Praos header monitor disabled (MONITOR mode — the follow path will NOT validate"
                + " headers): "
                + e);
      }
    } else {
      // No wall-clock system start for this network magic ⇒ no HeaderMonitor at all. Not fatal
      // (the devnet/Leios magics legitimately run without one), but it must never be silent: the
      // banner reports the layer UNWIRED, and this line names it at the point of the decision.
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "⚠ no Praos header monitor for network magic %d (no known system start) — the follow"
                  + " path does NOT validate headers on this network",
              target.magic()));
    }
    return new Validators(blockValidator, headerMonitor);
  }

  private static void configurePhase2Posture(
      BlockValidator blockValidator, boolean enforceValidation) {
    blockValidator.setPhase2Enforce(
        EnforcementPosture.resolvePhase2Enforce(
            enforceValidation, System.getProperty(BlockValidator.PHASE2_ENFORCE_PROPERTY)));
  }

  /**
   * B5: the from-genesis boot's MONITOR block validator. Upstream validates every block on every
   * path; without this a snapshot-less producer (magic-164) had no phase-1 block validation, no
   * branch-gate judge and no anchored-ledger judge. It is built beside the from-genesis mempool,
   * over the same live UTxO view, on the genesis parameters; {@link FromGenesisParamFollower}
   * hands it the network's parameters once B1 exists (after the genesis replay brings them to the
   * tip's epoch) and at every enactment after. Its phase-1 posture stays MONITOR by default
   * (the 6-arg form; {@code --enforce-from-genesis} selects the 7-arg form's ENFORCE); phase-2 follows
   * the configured validation posture and its explicit system-property override. C5: the
   * multi-peer branch ledger
   * gate judges with it and, ENFORCE by default, refuses a branch on the phase-1 divergences it
   * reports. Mirrors {@link
   * #buildSnapshotValidators} minus the snapshot-only parts (the header monitor).
   */
  static BlockValidator buildFromGenesisValidator(
      LiveUtxo snapshotUtxo,
      ProtocolParams genesisParams,
      int networkId,
      ShelleyGenesis genesis,
      boolean enforceValidation) {
    return buildFromGenesisValidator(
        snapshotUtxo.liveView(), snapshotUtxo, genesisParams, networkId, genesis, enforceValidation);
  }

  /** As above over a {@link LiveUtxo}, with explicit phase-1 enforcement (see the 7-arg form). */
  static BlockValidator buildFromGenesisValidator(
      LiveUtxo snapshotUtxo,
      ProtocolParams genesisParams,
      int networkId,
      ShelleyGenesis genesis,
      boolean enforceValidation,
      boolean enforcePhase1) {
    return buildFromGenesisValidator(
        snapshotUtxo.liveView(),
        snapshotUtxo,
        genesisParams,
        networkId,
        genesis,
        enforceValidation,
        enforcePhase1);
  }

  /** As above over an explicit view; {@code pinSource} (nullable) supplies the MONITOR's pins. */
  static BlockValidator buildFromGenesisValidator(
      java.util.Map<
              com.zw3rk.bean.ledger.conway.Transaction.Input,
              com.zw3rk.bean.ledger.conway.UtxoEntry>
          liveView,
      LiveUtxo pinSource,
      ProtocolParams genesisParams,
      int networkId,
      ShelleyGenesis genesis) {
    return buildFromGenesisValidator(liveView, pinSource, genesisParams, networkId, genesis, true);
  }

  static BlockValidator buildFromGenesisValidator(
      java.util.Map<
              com.zw3rk.bean.ledger.conway.Transaction.Input,
              com.zw3rk.bean.ledger.conway.UtxoEntry>
          liveView,
      LiveUtxo pinSource,
      ProtocolParams genesisParams,
      int networkId,
      ShelleyGenesis genesis,
      boolean enforceValidation) {
    return buildFromGenesisValidator(
        liveView, pinSource, genesisParams, networkId, genesis, enforceValidation, false);
  }

  /**
   * As above, with explicit phase-1 enforcement ({@code --enforce-from-genesis}, ANDed with the
   * global posture by the caller so the {@code --monitor} kill-switch still disarms it). Phase-2
   * keeps following {@code enforceValidation} (and its system-property override), exactly as the
   * 6-arg form; only the phase-1 verdict flips from log to reject.
   */
  static BlockValidator buildFromGenesisValidator(
      java.util.Map<
              com.zw3rk.bean.ledger.conway.Transaction.Input,
              com.zw3rk.bean.ledger.conway.UtxoEntry>
          liveView,
      LiveUtxo pinSource,
      ProtocolParams genesisParams,
      int networkId,
      ShelleyGenesis genesis,
      boolean enforceValidation,
      boolean enforcePhase1) {
    BlockValidator blockValidator =
        new BlockValidator(liveView, genesisParams, networkId, enforcePhase1);
    configurePhase2Posture(blockValidator, enforceValidation);
    if (pinSource instanceof SnapshotUtxoLsm lsm) {
      blockValidator.setParentUtxoPin(lsm::pinnedLiveView);
      blockValidator.setParentPinClock(lsm::parentPinStale);
    }
    blockValidator.setSlotTime(slotTimeFromGenesis(genesis));
    blockValidator.setEpochOfSlot(EpochSchedule.fromGenesis(genesis.epochLength())::epochOf);
    return blockValidator;
  }

  /**
   * The single-peer from-genesis header monitor: the same seed the multi-peer per-peer validators
   * take on a snapshot-less net — η₀ over the shelley-genesis bytes, the genesis epoch schedule,
   * the genesis Praos params, and the empty initial pool stake / op-cert counters (at genesis no
   * pool has minted, so the empty map is upstream's complete baseline; a resumed store records
   * first-seen counters instead — see {@code StorageStage.armHeaderMonitorOcertBaseline}).
   * MONITOR by default ({@code --enforce-from-genesis} selects ENFORCE, ANDed with the global
   * posture by the caller so the {@code --monitor} kill-switch still disarms it). The per-epoch
   * live stake distribution arrives later through the shared G1b wiring ({@code
   * ValidationStage} feeds every wired monitor), so leadership-σ past epoch 0 is deferred, never
   * refused, in MONITOR mode. Returns {@code null} with a loud warning when the seed cannot be
   * read — except under ENFORCE, where an unwired monitor is FATAL (A-HIGH-14: the banner must
   * never read "enforce" over no validation).
   */
  static HeaderMonitor buildFromGenesisHeaderMonitor(
      ShelleyGenesis genesis,
      Path shelleyGenesisFile,
      String network,
      NetworkTarget target,
      PraosParams praos,
      com.zw3rk.bean.consensus.VrfKeyBinding vrfKeyBinding,
      LongFunction<LeiosParams> leiosParamsForEpoch,
      boolean enforce) {
    EpochSchedule epochs =
        FullNodeMain.followEpochSchedule(true, Optional.of(genesis), network);
    byte[] eta0;
    try {
      eta0 = TPraosVrf.initialNonce(Files.readAllBytes(shelleyGenesisFile));
    } catch (IOException | RuntimeException e) {
      EnforcementPosture.requireWiredUnderEnforce(
          enforce, "Praos header validation (HeaderMonitor)", false, e);
      LOG.log(
          System.Logger.Level.WARNING,
          "from-genesis Praos header monitor disabled (MONITOR mode — the follow path will NOT"
              + " validate headers): shelley-genesis seed unreadable: "
              + e);
      return null;
    }
    PraosNonces seed =
        new GenesisVrfReplay(eta0, epochs, genesis.securityParam(), genesis.activeSlotsCoeff())
            .nonces();
    HeaderMonitor monitor =
        new HeaderMonitor(
            seed,
            0L,
            epochs,
            new PoolDistribution(List.of(), 0L),
            Map.of(),
            praos.activeSlotCoeff(),
            praos.randomnessStabilisationWindow(),
            praos.slotsPerKesPeriod(),
            praos.maxKesEvolutions());
    monitor.setEnforce(enforce);
    monitor.setVrfKeyBinding(vrfKeyBinding); // #202: resolved once at boot
    if (leiosParamsForEpoch != null) {
      monitor.setLeiosParams(leiosParamsForEpoch);
    }
    // CON-2: the wall-clock ceiling, exactly as the snapshot monitor wires it; networks without
    // a known system start keep the unwired fail-open ceiling.
    FullNodeMain.networkSystemStart(target.magic(), Optional.of(genesis))
        .ifPresent(
            start -> {
              SlotClock headerClock =
                  new SlotClock(start, Duration.ofSeconds(genesis.slotLengthSeconds()));
              monitor.setWallClockSlot(() -> headerClock.currentSlot(Clock.systemUTC()));
            });
    return monitor;
  }

  /**
   * Resolve the snapshot verification policy (GOD-2 extraction). Split from {@link
   * #loadVerifiedSnapshot} so the boot can also name the policy on the posture banner (F-SNAPWARN).
   */
  static MithrilSnapshotVerification.VerificationPolicy snapshotVerificationPolicy(
      boolean producerMode,
      NetworkTarget target,
      boolean insecureSnapshot,
      boolean enforcePinnedSnapshotRoots) {
    return NodeBootstrap.snapshotVerificationPolicy(
        producerMode,
        target.magic(),
        insecureSnapshot,
        NodeConfig.isEnvTrue(System.getenv("BEAN_ALLOW_INSECURE_PUBLIC_PRODUCER_SNAPSHOT")),
        enforcePinnedSnapshotRoots);
  }

  /** Load the snapshot bundle under the resolved verification policy (GOD-2 extraction). */
  static SnapshotBundleLoader.Bundle loadVerifiedSnapshot(
      MithrilSnapshotVerification.VerificationPolicy snapshotVerificationPolicy,
      NetworkTarget target,
      boolean enforcePinnedSnapshotRoots,
      Path snapshotState,
      Path ancillaryVkey)
      throws Exception {
    return NodeBootstrap.loadSnapshotBundle(
        snapshotState,
        ancillaryVkey,
        snapshotVerificationPolicy,
        NodeBootstrap.pinnedSnapshotNetwork(target.magic(), enforcePinnedSnapshotRoots));
  }
}
