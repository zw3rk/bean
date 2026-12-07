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
package com.zw3rk.bean.diagnostics.snapshot;

import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.diagnostics.CheckpointDiagnostics.FoldCompleted;
import com.zw3rk.bean.diagnostics.CheckpointDiagnostics.ImmutableFrontier;
import com.zw3rk.bean.diagnostics.CheckpointDiagnostics.RealDbSoakObserver;
import com.zw3rk.bean.diagnostics.CheckpointDiagnostics.RealDbSoakRequest;
import com.zw3rk.bean.diagnostics.CheckpointDiagnostics.RealDbSoakResult;
import com.zw3rk.bean.diagnostics.CheckpointDiagnostics.RealDbSoakStatus;
import com.zw3rk.bean.diagnostics.CheckpointDiagnostics.SettledWriter;
import com.zw3rk.bean.diagnostics.CheckpointDiagnostics.SnapshotLoaded;
import com.zw3rk.bean.diagnostics.CheckpointDiagnostics.SoakConfiguration;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpoint;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointSoakEngine;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointSoakEngine.RestoredTrackers;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointStore;
import com.zw3rk.bean.diagnostics.checkpoint.SettledLedgerCheckpointer;
import com.zw3rk.bean.ledger.conway.DRepActivity;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PParamsScalars;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/** Internal production wiring behind {@code CheckpointDiagnostics.runRealDbSoak}. */
public final class RealDbSoakRunner {

  private static final LedgerPoint GENESIS_POINT = new LedgerPoint(0, new byte[32]);
  // HC74: the operator's store is opened read-only (no migration, no segment 0 on an empty store,
  // no index republish on close). The scan budget is enforced per run by maxBlocksScanned; this is
  // only the open's own sanity cap (ImmutableDb.openReadOnly accepts at most 10^9).
  private static final long MAX_OPEN_BLOCKS = 1_000_000_000L;
  private static final long SLOT_COEFFICIENT_INVERSE = 20L;
  private static final long MAX_LOVELACE_SUPPLY = 45_000_000_000_000_000L;

  private RealDbSoakRunner() {}

  /**
   * {@code compared} is false when the arm could not compare (no budget, no checkpoint written, no
   * trackers); {@code match} is meaningful only when it is true (ZD220/ZD221).
   */
  record SettledWriterResult(
      boolean compared, boolean match, long blocksScanned, long immutableBytesScanned) {
    /** The arm was not asked for: nothing to cross-check, nothing missing. */
    static SettledWriterResult notRequested() {
      return new SettledWriterResult(true, true, 0, 0);
    }

    static SettledWriterResult couldNotCompare(long blocks, long bytes) {
      return new SettledWriterResult(false, false, blocks, bytes);
    }
  }

  /** Run without throwing setup/decode failures across the public diagnostics boundary. */
  public static RealDbSoakResult run(
      RealDbSoakRequest request, PrintStream progress, RealDbSoakObserver observer) {
    if (!Files.isDirectory(request.immutableDb(), LinkOption.NOFOLLOW_LINKS)) {
      return failed("missing immutable-db directory: " + request.immutableDb());
    }
    if (!Files.exists(request.snapshot())) {
      return failed("missing snapshot input: " + request.snapshot());
    }
    if (Files.exists(request.workDirectory(), LinkOption.NOFOLLOW_LINKS)
        && !Files.isDirectory(request.workDirectory(), LinkOption.NOFOLLOW_LINKS)) {
      return failed(
          "work directory is a symbolic link or non-directory: " + request.workDirectory());
    }
    try {
      requireRealPathSeparation(request);
      return runChecked(request, progress, observer);
    } catch (Exception | LinkageError failure) {
      String detail =
          "real-db soak setup/decode failed: "
              + failure.getClass().getSimpleName()
              + ": "
              + String.valueOf(failure.getMessage());
      progress.println(detail);
      return failed(detail);
    }
  }

  private static RealDbSoakResult runChecked(
      RealDbSoakRequest request, PrintStream progress, RealDbSoakObserver observer)
      throws Exception {
    BoundedPathTree.require(
        request.immutableDb(),
        request.maxImmutableBytes(),
        request.maxImmutableEntries(),
        "immutable-db");
    SnapshotBundleLoader.Bundle snapshot =
        SnapshotBundleLoader.load(
            request.snapshot(),
            path -> {
              if (!Files.exists(path)) {
                throw new IOException("missing snapshot input: " + path);
              }
              return SnapshotBundleLoader.unverifiedSelection(path);
            },
            request.maxSnapshotBytes());
    if (snapshot.stateBytes() == null
        || snapshot.basePoint() == null
        || snapshot.tablesFile() == null
        || !Files.isRegularFile(snapshot.tablesFile(), LinkOption.NOFOLLOW_LINKS)) {
      return failed("snapshot is missing state, chain point, or regular tables file");
    }

    EpochSchedule epochs = EpochSchedule.forNetwork(request.network());
    observer.onEvent(
        new SnapshotLoaded(
            snapshot.basePoint().slot(),
            epochs.epochOf(snapshot.basePoint().slot()),
            snapshot.tablesFile()));
    int networkId = request.network().equals("mainnet") ? 1 : 0;
    Files.createDirectories(request.workDirectory());
    if (!Files.isDirectory(request.workDirectory(), LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException(
          "work directory is a symbolic link or non-directory: " + request.workDirectory());
    }
    requireRealPathSeparation(request);
    Path runDirectory = Files.createTempDirectory(request.workDirectory(), "real-db-soak-");
    try (ChainDb chainDb =
        new ChainDb(
            ImmutableDb.openReadOnly(request.immutableDb(), MAX_OPEN_BLOCKS),
            request.volatileDepth())) {
      Optional<StoredBlock> tip = chainDb.settledTip();
      if (tip.isEmpty()) {
        return failed("immutable-db is empty");
      }
      Optional<StoredBlock> first = chainDb.next(null);
      observer.onEvent(
          new ImmutableFrontier(
              chainDb.size(),
              first.isPresent()
                  ? OptionalLong.of(first.orElseThrow().slotNo())
                  : OptionalLong.empty(),
              tip.orElseThrow().slotNo(),
              epochs.epochOf(tip.orElseThrow().slotNo())));

      try (SnapshotUtxoStores.Stores stores =
          SnapshotUtxoStores.build(
              runDirectory,
              request.workDirectory().resolve("utxo"),
              snapshot.tablesFile(),
              networkId,
              null,
              snapshot.basePoint(),
              GENESIS_POINT,
              new SnapshotUtxoStores.RawBaseFactory() {
                @Override
                public RawUtxoStore fromTables(Path tables, int id, Path directory)
                    throws IOException {
                  return SnapshotRawUtxoBootstrap.fromTables(
                      tables, id, directory, request.maxTablesBytes());
                }

                @Override
                public RawUtxoStore fromGenesis(Path genesis, Path directory) {
                  throw new UnsupportedOperationException("real-db soak requires snapshot tables");
                }
              })) {
        LiveUtxo overlay = stores.snapshotUtxo();
        if (overlay == null) {
          return failed("snapshot did not produce a live UTxO overlay");
        }

        LedgerStateTracker freshSigma =
            tracker(
                snapshot.stateBytes(),
                overlay,
                request.network(),
                Optional.empty(),
                request.volatileDepth());
        if (freshSigma == null) {
          return failed("snapshot did not produce a ledger-state tracker");
        }
        byte[] snapshotPParams = SnapshotLoader.rawProtocolParams(snapshot.stateBytes());
        long lifetime = SnapshotLoader.loadGovActionLifetime(snapshotPParams);
        // The snapshot's dRepActivity, for the whole soak like the lifetime: see governanceTracker.
        long dRepActivity = dRepActivityOrUnknown(snapshotPParams);
        GovernanceTracker freshGovernance =
            governance(snapshot.stateBytes(), epochs, lifetime, dRepActivity, progress);
        // WS50: seed before any fold -- see seedDrepDelegationMajor.
        seedDrepDelegationMajor(freshGovernance, freshSigma, snapshot.stateBytes(), progress);

        LedgerStateTracker settledSigma =
            request.checkSettledWriter()
                ? tracker(
                    snapshot.stateBytes(),
                    overlay,
                    request.network(),
                    Optional.empty(),
                    request.volatileDepth())
                : null;
        GovernanceTracker settledGovernance =
            request.checkSettledWriter()
                ? governance(snapshot.stateBytes(), epochs, lifetime, dRepActivity, progress)
                : null;
        if (settledGovernance != null) {
          seedDrepDelegationMajor(settledGovernance, settledSigma, snapshot.stateBytes(), progress);
        }

        LedgerCheckpointSoakEngine.RestoredTrackersFactory restore =
            (validated, overlayAtBoundary) -> {
              LedgerStateTracker sigma =
                  tracker(
                      snapshot.stateBytes(),
                      overlayAtBoundary,
                      request.network(),
                      Optional.of(validated),
                      request.volatileDepth());
              if (sigma == null) {
                throw new IllegalStateException("checkpoint restore did not produce a tracker");
              }
              GovStateCheckpointCodec.GovStateCheckpoint governance =
                  LedgerCheckpointResume.restoreGovernance(validated);
              return new RestoredTrackers(
                  sigma,
                  governanceTracker(
                      governance.gov(),
                      governance.voteDelegation(),
                      epochs,
                      lifetime,
                      dRepActivity));
            };

        LedgerCheckpointSoakEngine.Config config =
            new LedgerCheckpointSoakEngine.Config(
                request.boundaryStride(),
                request.maxShadows(),
                request.shadowRetireAfter(),
                request.maxBlocksScanned(),
                request.maxImmutableBytes());
        observer.onEvent(new SoakConfiguration(config.boundaryStride(), config.shadowMax()));
        long foldStarted = System.nanoTime();
        LedgerCheckpointSoakEngine.SoakReport report =
            LedgerCheckpointSoakEngine.run(
                chainDb,
                overlay,
                freshSigma,
                freshGovernance,
                epochs,
                snapshot.basePoint(),
                runDirectory,
                restore,
                config,
                progress);
        observer.onEvent(new FoldCompleted(System.nanoTime() - foldStarted));
        if (settledSigma != null) {
          // WS44: the settled writer folds σ alone; it reads the collateral-fee record the
          // engine's overlay wrote for the fresh σ.
          settledSigma.setCollateralFeeSource(freshSigma.collateralFeeSource());
        }
        SettledWriterResult settledWriter =
            request.checkSettledWriter()
                ? runSettledWriter(
                    chainDb,
                    runDirectory,
                    settledSigma,
                    settledGovernance,
                    freshSigma,
                    freshGovernance,
                    epochs,
                    snapshot.basePoint(),
                    request.maxBlocksScanned() - report.blocksScanned(),
                    request.maxImmutableBytes() - report.immutableBytesScanned(),
                    progress,
                    observer)
                : SettledWriterResult.notRequested();
        long blocksScanned = Math.addExact(report.blocksScanned(), settledWriter.blocksScanned());
        long immutableBytesScanned =
            Math.addExact(report.immutableBytesScanned(), settledWriter.immutableBytesScanned());
        boolean settledWriterMatch = settledWriter.compared() && settledWriter.match();
        RealDbSoakStatus status = classify(report.clean(), settledWriter);
        String detail =
            switch (status) {
              case CLEAN -> "clean: zero checkpoint divergence";
              case INCONCLUSIVE ->
                  "inconclusive: the checkpoint arm is clean but the settled-writer arm could not"
                      + " compare (scan budget exhausted or no checkpoint written); rerun with a"
                      + " larger budget";
              default -> "diverged: checkpoint or settled-writer mismatch";
            };
        return new RealDbSoakResult(
            status,
            detail,
            report.snapshotBaseSlot(),
            report.immutableTipSlot(),
            report.blocksFolded(),
            blocksScanned,
            immutableBytesScanned,
            report.boundariesCrossed(),
            report.rederiveChecks(),
            report.rederiveDivergences(),
            report.shadowCrossings(),
            report.shadowDivergences(),
            report.tipShadowMatch(),
            settledWriterMatch);
      }
    } finally {
      deleteScratch(runDirectory);
    }
  }

  /**
   * A checkpoint-arm divergence or a compared settled-writer mismatch is DIVERGED; otherwise an
   * arm that could not compare is INCONCLUSIVE rather than a pass (it used to book "nothing
   * written" as clean and "no budget" as diverged); otherwise CLEAN.
   */
  static RealDbSoakStatus classify(boolean checkpointArmClean, SettledWriterResult settledWriter) {
    if (!checkpointArmClean || (settledWriter.compared() && !settledWriter.match())) {
      return RealDbSoakStatus.DIVERGED;
    }
    return settledWriter.compared() ? RealDbSoakStatus.CLEAN : RealDbSoakStatus.INCONCLUSIVE;
  }

  private static void requireRealPathSeparation(RealDbSoakRequest request) throws IOException {
    Path work = realPathIncludingMissingSuffix(request.workDirectory());
    Path immutable = request.immutableDb().toRealPath();
    Path snapshot = request.snapshot().toRealPath();
    if (overlaps(work, immutable) || overlaps(work, snapshot)) {
      throw new IllegalArgumentException(
          "workDirectory and input paths must be separate real-path trees");
    }
  }

  private static Path realPathIncludingMissingSuffix(Path path) throws IOException {
    Path existing = path;
    Deque<Path> missing = new ArrayDeque<>();
    while (!Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
      Path name = existing.getFileName();
      if (name == null) {
        throw new IOException("work directory has no existing ancestor: " + path);
      }
      missing.addFirst(name);
      existing = existing.getParent();
      if (existing == null) {
        throw new IOException("work directory has no existing ancestor: " + path);
      }
    }
    Path resolved = existing.toRealPath();
    for (Path name : missing) {
      resolved = resolved.resolve(name);
    }
    return resolved.normalize();
  }

  private static boolean overlaps(Path first, Path second) {
    return first.startsWith(second) || second.startsWith(first);
  }

  /**
   * K-KPARAM: the undo log is as deep as the store this soak drives (the request's volatile depth),
   * not mainnet's k.
   */
  private static LedgerStateTracker tracker(
      byte[] snapshot,
      LiveUtxo overlay,
      String network,
      Optional<LedgerCheckpointResume.Validated> resume,
      int undoDepthK) {
    return SnapshotLedgerStateFactory.build(
        snapshot,
        overlay,
        network,
        true,
        Optional.empty(),
        resume,
        SLOT_COEFFICIENT_INVERSE,
        MAX_LOVELACE_SUPPLY,
        undoDepthK);
  }

  /**
   * WS50: seed both DRep-delegation indexes with the served pparams' protocol major, the same two
   * calls the live node makes at boot before any certificate fold ({@code
   * StatefulValidationWiring#drepMajorAtBoot} for the live pair, {@code LedgerStage#armSettledPair}
   * for the settled one -- this soak's fresh and settled pairs are both snapshot boots, never a
   * TRUST resume, so both take the "snapshot boot: the served pparams' major" branch of {@code
   * drepMajorAtBoot}). Unseeded, {@link GovernanceTracker} and {@link LedgerStateTracker} both
   * default the DRep-delegation major to the Conway-genesis value (9) regardless of the snapshot's
   * real era, so a PV10+ snapshot's delegation reverse-index folds under the bootstrap-phase
   * migration rule instead of the one actually in force (WS39: "Fresh and settled agree with each
   * other, so the soak does not diverge, but it does not represent a PV10 network"). Best-effort:
   * an unreadable major keeps the compiled-in default, as the live path's own supplier does.
   */
  private static void seedDrepDelegationMajor(
      GovernanceTracker governance,
      LedgerStateTracker sigma,
      byte[] snapshotStateBytes,
      PrintStream progress) {
    try {
      int major =
          Math.toIntExact(
              Enact.protocolVersionOf(SnapshotLoader.rawProtocolParams(snapshotStateBytes))
                  .major());
      governance.seedProtocolMajor(major);
      sigma.setDRepDelegationProtocolMajor(major, governance.delegationState().registeredDReps());
    } catch (RuntimeException unreadable) {
      progress.println(
          "  DRep-delegation protocol major unreadable (keeping the default): " + unreadable);
    }
  }

  private static GovernanceTracker governance(
      byte[] snapshot,
      EpochSchedule epochs,
      long lifetime,
      long dRepActivity,
      PrintStream progress) {
    var decoded = SnapshotGovStateLoader.decode(SnapshotLoader.rawConwayGovState(snapshot));
    VoteDelegationState delegations;
    try {
      delegations = VoteDelegationState.ofDelegations(SnapshotLoader.loadVoteDelegations(snapshot));
    } catch (RuntimeException unavailable) {
      progress.println("  vote delegations unavailable (seeding empty): " + unavailable);
      delegations = VoteDelegationState.EMPTY;
    }
    return governanceTracker(
        withSnapshotDRepActivity(
            decoded.govState(), () -> SnapshotLoader.rawVState(snapshot), progress),
        delegations,
        epochs,
        lifetime,
        dRepActivity);
  }

  /**
   * {@code seeded} with the DRep expiries and the dormant-epoch counter of the snapshot's {@code
   * VState} ({@link SnapshotGovStateLoader#decodeDRepActivity}), as the node puts them on the seed
   * of its live and its settled governance tracker ({@code
   * GovernanceBoot.withSnapshotDRepActivity}).
   *
   * <p>RATIFY leaves a DRep out of the ratio when it is not registered or when {@code
   * reCurrentEpoch > drepExpiry} (cardano-ledger {@code a8202cd7f3} {@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:264-267}; the same lines in the
   * relays' {@code cardano-ledger-conway-1.22.1.0}), so the boot gate does not resume from a
   * governance checkpoint whose state tracks no expiry ({@link LedgerCheckpointResume#validate}). A
   * soak tracker seeded without them writes exactly that checkpoint at every boundary, and the
   * engine would report each one as a divergence of the gate.
   *
   * <p>A {@code VState} that does not decode leaves the state without them, and says so: the node
   * boots from that snapshot the same way, and the gate's refusals are then the soak's finding.
   */
  static GovState withSnapshotDRepActivity(
      GovState seeded, java.util.function.Supplier<byte[]> rawVState, PrintStream progress) {
    DRepActivity activity;
    try {
      activity = SnapshotGovStateLoader.decodeDRepActivity(rawVState.get());
    } catch (RuntimeException unavailable) {
      progress.println(
          "  snapshot DRep expiries unavailable (the governance state tracks none, and the boot"
              + " gate will not resume from its checkpoints): "
              + unavailable);
      return seeded;
    }
    progress.printf(
        "  DRep expiries seeded from the snapshot: %d registered DReps, %d dormant epoch(s)%n",
        activity.expiries().size(), activity.numDormantEpochs());
    return seeded.withDRepActivity(activity);
  }

  /**
   * A governance tracker of this soak over {@code gov}: the fresh pair's, the settled pair's and
   * each restored pair's, so all three fold a block the same way. It reads {@code dRepActivity} as
   * the node's tracker does ({@code GovernanceBoot.buildGovernance}); without it a fold that moves
   * a DRep expiry (a DRep's vote or certificate) stops tracking the expiries ({@code
   * GovernanceTracker.foldDRepActivity}), and the boot gate refuses every later checkpoint.
   *
   * <p>{@code lifetime} and {@code dRepActivity} are the snapshot's for the whole soak. The soak
   * runs no RATIFY: it enacts no parameter change, prunes no proposal and counts no dormant epoch,
   * so its expiries are not the chain's past the first of those. Fresh, settled and restored
   * trackers agree with each other, which is what the soak compares.
   */
  static GovernanceTracker governanceTracker(
      GovState gov,
      VoteDelegationState delegations,
      EpochSchedule epochs,
      long lifetime,
      long dRepActivity) {
    GovernanceTracker tracker =
        new GovernanceTracker(gov, delegations, epochs::epochOf, () -> lifetime);
    tracker.setDRepActivity(() -> dRepActivity);
    return tracker;
  }

  /**
   * {@code dRepActivity} of a Conway pparams array, or {@code -1} when it cannot be read: the fold
   * then stops tracking DRep expiries rather than set one from a guess (as {@code
   * GovernanceBoot.dRepActivityOrUnknown}).
   */
  static long dRepActivityOrUnknown(byte[] pparams) {
    try {
      Long activity = PParamsScalars.decode(pparams).scalars().get("dRepActivity");
      return activity == null || activity < 0 ? -1L : activity;
    } catch (RuntimeException unreadable) {
      return -1L;
    }
  }

  private static SettledWriterResult runSettledWriter(
      ChainDb chainDb,
      Path workDirectory,
      LedgerStateTracker settledSigma,
      GovernanceTracker settledGovernance,
      LedgerStateTracker freshSigma,
      GovernanceTracker freshGovernance,
      EpochSchedule epochs,
      LedgerPoint basePoint,
      long maxBlocksScanned,
      long maxImmutableBytesScanned,
      PrintStream progress,
      RealDbSoakObserver observer)
      throws Exception {
    if (settledSigma == null || settledGovernance == null) {
      return SettledWriterResult.couldNotCompare(0, 0);
    }
    if (maxBlocksScanned < 1 || maxImmutableBytesScanned < 1) {
      progress.println("settled writer has no remaining aggregate immutable scan budget");
      return SettledWriterResult.couldNotCompare(0, 0);
    }
    Path settledDirectory = workDirectory.resolve("settled-writer");
    Files.createDirectories(settledDirectory);
    StoredBlock tip = chainDb.settledTip().orElseThrow();
    new PraosNonceCheckpoint(
            tip.slotNo(),
            tip.hash(),
            epochs.epochOf(tip.slotNo()),
            new PraosNonces(
                Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL),
            Map.of())
        .writeTo(PraosNonceCheckpoint.defaultPath(settledDirectory));
    SettledLedgerCheckpointer writer =
        new SettledLedgerCheckpointer(settledSigma, settledGovernance, settledDirectory, basePoint);
    SettledLedgerCheckpointer.AdvanceResult advance =
        writer.advanceBounded(chainDb, maxBlocksScanned, maxImmutableBytesScanned);
    if (advance.writtenSlot().isEmpty()) {
      observer.onEvent(new SettledWriter(OptionalLong.empty(), true, true, "", ""));
      return SettledWriterResult.couldNotCompare(
          advance.blocksScanned(), advance.immutableBytesScanned());
    }
    LedgerCheckpoint loaded = LedgerCheckpointStore.load(settledDirectory).orElseThrow();
    byte[] expectedSigma = LedgerStateCheckpointCodec.encode(freshSigma.ledgerState().snapshot());
    byte[] expectedGovernance =
        GovStateCheckpointCodec.encode( // AD153: include the snapshot pulser, as production does
            freshGovernance.govState(),
            freshGovernance.delegationState(),
            freshGovernance.snapshotPulserEpoch(),
            freshGovernance.snapshotPulserRaw());
    boolean sigmaMatch = Arrays.equals(loaded.sigma(), expectedSigma);
    boolean governanceMatch = Arrays.equals(loaded.governance(), expectedGovernance);
    observer.onEvent(
        new SettledWriter(
            toOptionalLong(advance.writtenSlot()),
            sigmaMatch,
            governanceMatch,
            sigmaMatch
                ? ""
                : LedgerCheckpointSoakEngine.describeDiff(expectedSigma, loaded.sigma()),
            governanceMatch
                ? ""
                : LedgerCheckpointSoakEngine.describeDiff(
                    expectedGovernance, loaded.governance())));
    return new SettledWriterResult(
        true,
        sigmaMatch && governanceMatch,
        advance.blocksScanned(),
        advance.immutableBytesScanned());
  }

  static OptionalLong toOptionalLong(Optional<Long> slot) {
    return slot.isPresent() ? OptionalLong.of(slot.orElseThrow()) : OptionalLong.empty();
  }

  private static RealDbSoakResult failed(String detail) {
    return new RealDbSoakResult(
        RealDbSoakStatus.SETUP_ERROR, detail, -1, -1, 0, 0, 0, 0, 0, 0, 0, 0, false, false);
  }

  private static void deleteScratch(Path root) throws IOException {
    if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
      return;
    }
    Files.walkFileTree(
        root,
        new SimpleFileVisitor<>() {
          @Override
          public FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
              throws IOException {
            Files.delete(file);
            return FileVisitResult.CONTINUE;
          }

          @Override
          public FileVisitResult postVisitDirectory(Path directory, IOException failure)
              throws IOException {
            if (failure != null) {
              throw failure;
            }
            Files.delete(directory);
            return FileVisitResult.CONTINUE;
          }
        });
  }
}
