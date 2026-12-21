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

import static com.zw3rk.bean.node.BootServices.buildFromGenesisEpochNonce;
import static com.zw3rk.bean.node.BootServices.startMithrilSigner;
import static com.zw3rk.bean.node.FullNodeMain.buildLedgerStateTracker;
import static com.zw3rk.bean.node.FullNodeMain.seedFromGenesisDRepMajor;
import static com.zw3rk.bean.node.GovernanceBoot.bindLiveLedgerIntoQueries;
import static com.zw3rk.bean.node.SnapshotBoot.rebuildFromGenesisCertState;

import com.zw3rk.bean.consensus.ledger.LiveLedger;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.runtime.RatifyDecisionLog;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume;
import com.zw3rk.bean.diagnostics.checkpoint.SettledLedgerCheckpointer;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotLedgerStateFactory;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.node.FullNodeMain.GovernanceWiring;
import com.zw3rk.bean.node.genesis.ConwayGenesis;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.localclient.ChainNodeQueryState;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.CollateralFeeStore;
import com.zw3rk.bean.storage.EbTxStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Boot stage 5 of {@link FullNodeMain#run}: assemble the governance wiring, build the live ledger
 * state tracker, arm the stateful validation sources, arm the settled checkpointer, rebuild the
 * from-genesis certificate state, build the from-genesis epoch nonce, start the Mithril signer, and
 * bind the live ledger into the local state queries.
 *
 * <p>ARCH-GOD: moved verbatim out of {@code FullNodeMain.run}. The logger keeps {@code
 * FullNodeMain}'s name so the log lines are unchanged.
 */
final class LedgerStage {

  // The logger keeps FullNodeMain's name so every moved log line reads exactly as before.
  private static final System.Logger LOG = System.getLogger(FullNodeMain.class.getName());

  private LedgerStage() {}

  /** The context this stage hands to the stages after it. */
  record LedgerContext(
      BlockValidator blockValidatorForEnact,
      FromGenesisEpochNonce fromGenesisEpochNonce,
      GovernanceEnactor govEnactor,
      GovernanceWiring govWiring,
      GovernanceTracker governanceTracker,
      LedgerStateTracker ledgerStateTracker,
      Mempool mempoolForEnact,
      ProtocolVersionEnactor pvEnactor,
      // WS39: wraps the live follow composite; identity when no settled checkpointer is armed.
      java.util.function.UnaryOperator<com.zw3rk.bean.consensus.runtime.BlockSink> settledBracket,
      // WS56: the RATIFY monitor this stage armed for the from-genesis rebuild (null when the boot
      // has no RATIFY seed), and whether it did; ValidationStage then uses it instead of building
      // one.
      RatifyMonitor ratifyMonitor,
      boolean ratifyMonitorArmed,
      // PARAM-RESTORE: the from-genesis re-fold really rebuilt the governed schedules (it ran over
      // a store that holds block 0 with the monitor armed), and how many blocks it started with.
      boolean refoldComplete,
      long refoldedBlocks,
      // C4: the re-fold was tried at all (a snapshot-less boot with a shelley genesis and a ledger
      // tracker); false makes the authority say so instead of blaming the store or the monitor.
      boolean refoldAttempted,
      // PARAM-RESTORE (phase 2): what seeding the schedules from the snapshot array and the
      // checkpoint's parameter history did on this boot.
      ParamRestore.Seeded paramSeed,
      // B1 (shadow only): the from-genesis parameter shadow, or null.
      GenesisParamShadow genesisParams,
      // The from-genesis mempool's parameter follower (OWNER 2026-11-02), or null.
      FromGenesisParamFollower paramFollower,
      // S4a (fold-l0): the LiveLedger, filled by FollowSinkStage once the composite (and its
      // ordering lock and tip publisher) exists; empty while the pre-follow tracker wiring
      // serves the readers.
      java.util.concurrent.atomic.AtomicReference<LiveLedger> liveLedger) {}

  /**
   * WS39: the settled checkpointer over its own σ+gov pair, and the decorator the live follow
   * composite must be wrapped in. Applying {@code bracket} also makes the live pair report its
   * decisions, so it is applied once, to the composite every live block goes through.
   */
  record SettledArm(
      SettledLedgerCheckpointer checkpointer,
      java.util.function.UnaryOperator<com.zw3rk.bean.consensus.runtime.BlockSink> bracket) {}

  /**
   * The settled checkpointer's governance tracker, from the seed the live one is built from ({@code
   * GovernanceBoot.buildGovernance}): the TRUST checkpoint, else the snapshot's governance seed,
   * else empty. Package-visible for the regression.
   */
  static GovernanceTracker settledGovernance(
      Optional<LedgerCheckpointResume.Validated> resume,
      SnapshotLedgerStateFactory.GovernanceSeed govSeed,
      VoteDelegationState seedVoteDelegation,
      EpochSchedule govEpochs,
      java.util.function.LongSupplier liveGovActionLifetime) {
    return settledGovernance(
        resume, govSeed, seedVoteDelegation, govEpochs, liveGovActionLifetime, Optional.empty());
  }

  /**
   * As above, with the committee cold → hot keys seeded as the live tracker's are ({@link
   * GovernanceBoot#seedCommitteeHotKeys}). WS46 (b): the settled checkpointer stores these keys at
   * the settled point, so they must be the snapshot's (or the resumed checkpoint's) plus the fold,
   * not the fold alone.
   */
  static GovernanceTracker settledGovernance(
      Optional<LedgerCheckpointResume.Validated> resume,
      SnapshotLedgerStateFactory.GovernanceSeed govSeed,
      VoteDelegationState seedVoteDelegation,
      EpochSchedule govEpochs,
      java.util.function.LongSupplier liveGovActionLifetime,
      Optional<java.util.Map<Credential, Optional<Credential>>> resumedCommitteeHotKeys) {
    return settledGovernance(
        resume,
        govSeed,
        seedVoteDelegation,
        govEpochs,
        liveGovActionLifetime,
        resumedCommitteeHotKeys,
        null);
  }

  /**
   * As above, also seeding the snapshot DRep pulser ({@code GovernanceTracker#seedSnapshotPulser},
   * WS87 supervisor review 2026-10-02) — the settled checkpointer's own, independent tracker is a
   * SEPARATE instance from the live one {@code GovernanceBoot.buildGovernance} seeds, so it must be
   * given the same pulser data directly rather than reading it off that other tracker. {@code
   * snapshotStateBytes} is the fresh-boot source (null on a TRUST resume, where the checkpoint's
   * own format-3 fields are carried forward instead, exactly as the live tracker's are).
   */
  static GovernanceTracker settledGovernance(
      Optional<LedgerCheckpointResume.Validated> resume,
      SnapshotLedgerStateFactory.GovernanceSeed govSeed,
      VoteDelegationState seedVoteDelegation,
      EpochSchedule govEpochs,
      java.util.function.LongSupplier liveGovActionLifetime,
      Optional<java.util.Map<Credential, Optional<Credential>>> resumedCommitteeHotKeys,
      byte[] snapshotStateBytes) {
    GovernanceTracker settled =
        settledGovernanceTracker(
            resume,
            govSeed,
            seedVoteDelegation,
            govEpochs,
            liveGovActionLifetime,
            snapshotStateBytes);
    GovernanceBoot.seedCommitteeHotKeys(settled, resumedCommitteeHotKeys, govSeed);
    return settled;
  }

  private static GovernanceTracker settledGovernanceTracker(
      Optional<LedgerCheckpointResume.Validated> resume,
      SnapshotLedgerStateFactory.GovernanceSeed govSeed,
      VoteDelegationState seedVoteDelegation,
      EpochSchedule govEpochs,
      java.util.function.LongSupplier liveGovActionLifetime,
      byte[] snapshotStateBytes) {
    if (resume.isPresent()) {
      var gc = LedgerCheckpointResume.restoreGovernance(resume.get());
      GovernanceTracker settled =
          new GovernanceTracker(
              gc.gov(), gc.voteDelegation(), govEpochs::epochOf, liveGovActionLifetime);
      gc.snapshotEpoch()
          .ifPresent(epoch -> settled.seedSnapshotPulser(epoch, gc.snapshotPulserRaw()));
      // CON11-1: as the live tracker above — attribute the settled tracker's first fold to the
      // seeded parent point's epoch.
      settled.seedPoint(resume.get().settledPoint());
      return settled;
    } else if (govSeed != null) {
      GovernanceTracker settled =
          new GovernanceTracker(
              govSeed.seed().govState(),
              seedVoteDelegation,
              govEpochs::epochOf,
              liveGovActionLifetime);
      if (snapshotStateBytes != null) {
        try {
          settled.seedSnapshotPulser(
              com.zw3rk.bean.ledger.conway.SnapshotLoader.loadEpoch(snapshotStateBytes),
              com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.loadPulserGovActionStatesRaw(
                  com.zw3rk.bean.ledger.conway.SnapshotLoader.rawConwayGovState(
                      snapshotStateBytes)));
        } catch (RuntimeException e) {
          LOG.log(
              System.Logger.Level.WARNING,
              "settled checkpointer: snapshot pulser unavailable (format-3 fields stay empty): "
                  + e);
        }
      }
      return settled;
    } else {
      // As GovernanceBoot builds the live tracker without a seed: with the meta capture, so a
      // proposal tabled after the snapshot carries the same gasProposedIn / gasExpiresAfter.
      return new GovernanceTracker(
          GovState.EMPTY, VoteDelegationState.EMPTY, govEpochs::epochOf, liveGovActionLifetime);
    }
  }

  /**
   * CKD instrumentation, off unless {@code -Dcardano.bean.ledger.checkpoint.shareStats=true}: every
   * 10 minutes, one line with both trackers' indexed outputs and how many of the settled tracker's
   * entries are the live tracker's instances. Diagnostics only; it reads under each tracker's
   * monitor.
   */
  /**
   * CKD heap instrumentation, off unless {@code -Dcardano.bean.ledger.checkpoint.heapGauges=true}:
   * registers the per-structure size gauges for the settled tracker and checkpointer on {@code
   * /metrics} (live+settled index/credential/gov sizes, checkpointer resumable slot). Every
   * scrape-time read is O(1); diagnostics only.
   */
  static void startHeapGauges(
      LedgerStateTracker live,
      LedgerStateTracker settled,
      com.zw3rk.bean.consensus.runtime.GovernanceTracker liveGov,
      com.zw3rk.bean.consensus.runtime.GovernanceTracker settledGov,
      java.util.concurrent.atomic.AtomicReference<
              com.zw3rk.bean.diagnostics.checkpoint.SettledLedgerCheckpointer>
          checkpointerRef) {
    if (!com.zw3rk.bean.node.localclient.CheckpointHeapGauges.enabled()) {
      return;
    }
    com.zw3rk.bean.node.localclient.CheckpointHeapGauges.register(
        () -> readHeapSnapshot(live, settled, liveGov, settledGov, checkpointerRef));
  }

  /**
   * One scrape-time snapshot of the live and settled pairs plus the checkpointer cursor. Reads
   * under each tracker's monitor through the same accessors the share-stats log uses; all sizes are
   * O(1) (map/set sizes, a volatile slot).
   */
  static com.zw3rk.bean.node.localclient.CheckpointHeapGauges.Snapshot readHeapSnapshot(
      LedgerStateTracker live,
      LedgerStateTracker settled,
      com.zw3rk.bean.consensus.runtime.GovernanceTracker liveGov,
      com.zw3rk.bean.consensus.runtime.GovernanceTracker settledGov,
      java.util.concurrent.atomic.AtomicReference<
              com.zw3rk.bean.diagnostics.checkpoint.SettledLedgerCheckpointer>
          checkpointerRef) {
    try {
      com.zw3rk.bean.ledger.conway.LedgerState liveState = live.ledgerState();
      com.zw3rk.bean.ledger.conway.LedgerState settledState = settled.ledgerState();
      com.zw3rk.bean.ledger.conway.GovState liveGovState = liveGov.govState();
      com.zw3rk.bean.ledger.conway.GovState settledGovState = settledGov.govState();
      com.zw3rk.bean.ledger.conway.VoteDelegationState liveDeleg = liveGov.delegationState();
      com.zw3rk.bean.ledger.conway.VoteDelegationState settledDeleg = settledGov.delegationState();
      com.zw3rk.bean.diagnostics.checkpoint.SettledLedgerCheckpointer checkpointer =
          checkpointerRef == null ? null : checkpointerRef.get();
      long resumable = checkpointer == null ? -1L : checkpointer.resumableSlot().orElse(-1L);
      return new com.zw3rk.bean.node.localclient.CheckpointHeapGauges.Snapshot(
          liveState.incrementalStakeIndexedOutputs(),
          settledState.incrementalStakeIndexedOutputs(),
          liveState.stakeCredentialCount(),
          settledState.stakeCredentialCount(),
          liveGovState.tabledCount(),
          settledGovState.tabledCount(),
          liveDeleg.drepDelegs().size(),
          settledDeleg.drepDelegs().size(),
          liveDeleg.registeredDReps().size(),
          settledDeleg.registeredDReps().size(),
          resumable,
          checkpointer == null ? 0L : 1L);
    } catch (RuntimeException e) {
      return com.zw3rk.bean.node.localclient.CheckpointHeapGauges.Snapshot.empty();
    }
  }

  static void startShareStatsLog(LedgerStateTracker live, LedgerStateTracker settled) {
    if (!Boolean.getBoolean("cardano.bean.ledger.checkpoint.shareStats")) {
      return;
    }
    Thread.ofVirtual()
        .name("ckd-share-stats")
        // WS78: node-wide diagnostics: an unhandled failure halts the node.
        .uncaughtExceptionHandler(com.zw3rk.bean.network.mux.NodeFatal.HANDLER)
        .start(
            () -> {
              while (!Thread.currentThread().isInterrupted()) {
                try {
                  Thread.sleep(600_000);
                  long liveSize = live.ledgerState().incrementalStakeIndexedOutputs();
                  long[] s = settled.incrementalStakeShareStats(live.ledgerState());
                  LOG.log(
                      System.Logger.Level.INFO,
                      String.format(
                          "📊 CKD: live index %d, settled index %d, shared %d (%.1f%%)",
                          liveSize, s[0], s[1], s[0] == 0 ? 100.0 : 100.0 * s[1] / s[0]));
                } catch (InterruptedException e) {
                  return;
                } catch (RuntimeException e) {
                  LOG.log(System.Logger.Level.WARNING, "CKD share stats skipped: " + e);
                }
              }
            });
  }

  /**
   * WS39: arm the settled checkpointer so its own pair reaches the state the live pair reaches at
   * the same settled point. {@code drepMajor} is the major the live pair is seeded with on this
   * boot ({@link StatefulValidationWiring#drepMajorAtBoot}). Package-visible for the regression.
   */
  /**
   * Peras C-4 epoch provisioning from the live tracker: build the {@code (curr, prev)} bounded
   * contexts from the ledger state's current epoch nonces, per-epoch {@code PoolDistribution}s and
   * registered 96-byte BLS keys, install them on the session resolver (lock-free; every ledger read
   * happens BEFORE the replace, strictly outside any resolver lock per CON4-3), re-run
   * cryptographically-verified WAL restore, and tick the vote round to {@code tipSlot}.
   * Best-effort: any missing input (no nonces yet, empty distribution, uncompressed W49 keys)
   * leaves admission deferring cleanly ({@code DEFERRED_NO_CONTEXT}) instead of failing boot. No-op
   * returns {@code false}.
   */
  static boolean provisionPerasEpochContexts(
      PerasDiffusionWiring.Session session,
      LedgerStateTracker tracker,
      EpochSchedule epochs,
      byte[] snapshotStateBytes,
      EpochNonceView nonceView,
      long tipSlot) {
    return provisionPerasEpochContexts(
        session,
        tracker,
        epochs,
        snapshotStateBytes,
        session.perasSnapshotEpoch(),
        nonceView,
        tipSlot);
  }

  /**
   * R2 NEW C-2: nonce resolution for provisioning. The topology-appropriate {@code nonceView} is
   * consulted FIRST (it tracks the live chain across every epoch); the boot snapshot's nonces are a
   * fallback ONLY when {@code currEpoch == snapshotEpoch} — never unconditionally, which froze
   * every later epoch at the boot snapshot's η.
   *
   * @return {@code [currNonce, prevNonce]} (either may be {@code null})
   */
  static com.zw3rk.bean.ledger.conway.Nonce[] resolvePerasNonces(
      long currEpoch, byte[] snapshotStateBytes, long snapshotEpoch, EpochNonceView nonceView) {
    com.zw3rk.bean.ledger.conway.Nonce currNonce = null;
    com.zw3rk.bean.ledger.conway.Nonce prevNonce = null;
    if (nonceView != null) {
      byte[] currBytes = nonceView.forEpoch(currEpoch);
      byte[] prevBytes = currEpoch > 0 ? nonceView.forEpoch(currEpoch - 1) : null;
      if (currBytes != null && currBytes.length == 32) {
        currNonce = new com.zw3rk.bean.ledger.conway.Nonce(currBytes.clone());
      }
      if (prevBytes != null && prevBytes.length == 32) {
        prevNonce = new com.zw3rk.bean.ledger.conway.Nonce(prevBytes.clone());
      }
    }
    // R3 M-1: curr and prev fall back to the boot snapshot INDEPENDENTLY (both only at the
    // snapshot epoch). FinishStage's nonce view serves E_boot but not E_boot-1; gating prev on
    // currNonce == null skipped the snapshot prev fallback and wiped the boot-provisioned prev.
    if (snapshotStateBytes != null && currEpoch == snapshotEpoch) {
      try {
        var nonces = com.zw3rk.bean.ledger.conway.SnapshotLoader.loadNonces(snapshotStateBytes);
        if (currNonce == null) {
          currNonce = nonces.epoch();
        }
        if (prevNonce == null) {
          prevNonce = nonces.previousEpochNonce();
        }
      } catch (RuntimeException unreadable) {
        // leave null: provisioning defers cleanly until a nonce view serves the epoch
      }
    }
    return new com.zw3rk.bean.ledger.conway.Nonce[] {currNonce, prevNonce};
  }

  /**
   * R2 NEW C-2: BLS seat keys by pool-id hex — compressed (96-byte) keys only, from BOTH the live
   * current pool parameters and the Dijkstra tag-19 Leios voting keys (L-3.2: a pool whose only BLS
   * key travelled as a tag-19 registration still seats). Tag-19 wins on overlap (the later
   * registration).
   */
  static java.util.Map<String, byte[]> perasBlsKeysByPool(
      java.util.Map<String, com.zw3rk.bean.ledger.conway.PoolParameters> currentPoolParams,
      java.util.Map<String, com.zw3rk.bean.ledger.conway.LedgerState.LeiosKeyState> poolLeiosKeys) {
    java.util.Map<String, byte[]> blsByPoolHex = new java.util.HashMap<>();
    if (currentPoolParams != null) {
      for (var entry : currentPoolParams.entrySet()) {
        entry
            .getValue()
            .blsKey()
            .filter(key -> key.publicKey().length == 96)
            .ifPresent(key -> blsByPoolHex.put(entry.getKey(), key.publicKey()));
      }
    }
    if (poolLeiosKeys != null) {
      for (var entry : poolLeiosKeys.entrySet()) {
        byte[] key = entry.getValue().blsPubKey();
        if (key != null && key.length == 96) {
          blsByPoolHex.put(entry.getKey(), key.clone());
        }
      }
    }
    return blsByPoolHex;
  }

  static boolean provisionPerasEpochContexts(
      PerasDiffusionWiring.Session session,
      LedgerStateTracker tracker,
      EpochSchedule epochs,
      byte[] snapshotStateBytes,
      long snapshotEpoch,
      EpochNonceView nonceView,
      long tipSlot) {
    try {
      var state = tracker.ledgerState();
      if (state == null) {
        return false;
      }
      long currEpoch = state.currentEpoch();
      if (currEpoch < 0 || epochs == null) {
        return false;
      }
      return provisionPerasEpochContextsCore(
          session,
          epochs,
          currEpoch,
          currEpoch > 0 ? state.poolDistributionForEpoch(currEpoch - 1) : Optional.empty(),
          state.poolDistributionForEpoch(currEpoch),
          perasBlsKeysByPool(state.currentPoolParams(), state.poolLeiosKeys()),
          snapshotStateBytes,
          snapshotEpoch,
          nonceView,
          tipSlot);
    } catch (RuntimeException provisioningFailed) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🍐 peras: epoch-context provisioning deferred: " + provisioningFailed.getMessage());
      return false;
    }
  }

  /**
   * R2 NEW C-2: provision from the tracker's captured lightweight snapshot (runs OUTSIDE the
   * tracker monitor; distributions/params/keys were copied under it).
   */
  static boolean provisionPerasEpochContextsFromSnapshot(
      PerasDiffusionWiring.Session session,
      LedgerStateTracker.PerasEpochSnapshot snap,
      EpochSchedule epochs,
      byte[] snapshotStateBytes,
      long snapshotEpoch,
      EpochNonceView nonceView) {
    try {
      if (snap == null || snap.epoch() < 0 || epochs == null) {
        return false;
      }
      return provisionPerasEpochContextsCore(
          session,
          epochs,
          snap.epoch(),
          snap.prevPoolDistribution(),
          snap.poolDistribution(),
          perasBlsKeysByPool(snap.currentPoolParams(), snap.poolLeiosKeys()),
          snapshotStateBytes,
          snapshotEpoch,
          nonceView,
          snap.tipSlot());
    } catch (RuntimeException provisioningFailed) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🍐 peras: epoch-context provisioning deferred: " + provisioningFailed.getMessage());
      return false;
    }
  }

  private static boolean provisionPerasEpochContextsCore(
      PerasDiffusionWiring.Session session,
      EpochSchedule epochs,
      long currEpoch,
      Optional<com.zw3rk.bean.ledger.conway.PoolDistribution> prevDistribution,
      Optional<com.zw3rk.bean.ledger.conway.PoolDistribution> currDistribution,
      java.util.Map<String, byte[]> blsByPoolHex,
      byte[] snapshotStateBytes,
      long snapshotEpoch,
      EpochNonceView nonceView,
      long tipSlot) {
    var nonces = resolvePerasNonces(currEpoch, snapshotStateBytes, snapshotEpoch, nonceView);
    var currNonce = nonces[0];
    var prevNonce = nonces[1];
    if (currNonce == null || blsByPoolHex.isEmpty()) {
      return false;
    }
    var params = session.params();
    long roundLength = params.roundLength();
    if (roundLength <= 0) {
      return false;
    }
    var currContext =
        perasContextForEpoch(
            epochs, currEpoch, currNonce, currDistribution, blsByPoolHex, params, roundLength);
    if (currContext == null) {
      return false;
    }
    com.zw3rk.bean.consensus.peras.PerasEpochContextResolver.BoundedContext prevContext = null;
    if (currEpoch > 0 && prevNonce != null) {
      prevContext =
          perasContextForEpoch(
              epochs,
              currEpoch - 1,
              prevNonce,
              prevDistribution,
              blsByPoolHex,
              params,
              roundLength);
    }
    int restored = session.provisionEpochContexts(currContext, prevContext);
    session.advanceVoteRoundForSlot(tipSlot);
    LOG.log(
        System.Logger.Level.INFO,
        "🍐 peras: epoch contexts provisioned for epoch "
            + currEpoch
            + " (prev="
            + (prevContext != null)
            + ", restored own votes="
            + restored
            + ")");
    return true;
  }

  private static com.zw3rk.bean.consensus.peras.PerasEpochContextResolver.BoundedContext
      perasContextForEpoch(
          com.zw3rk.bean.ledger.conway.LedgerState state,
          EpochSchedule epochs,
          long epoch,
          com.zw3rk.bean.ledger.conway.Nonce nonce,
          java.util.Map<String, byte[]> blsByPoolHex,
          com.zw3rk.bean.consensus.peras.PerasParams params,
          long roundLength) {
    return perasContextForEpoch(
        epochs,
        epoch,
        nonce,
        state.poolDistributionForEpoch(epoch),
        blsByPoolHex,
        params,
        roundLength);
  }

  private static com.zw3rk.bean.consensus.peras.PerasEpochContextResolver.BoundedContext
      perasContextForEpoch(
          EpochSchedule epochs,
          long epoch,
          com.zw3rk.bean.ledger.conway.Nonce nonce,
          Optional<com.zw3rk.bean.ledger.conway.PoolDistribution> distribution,
          java.util.Map<String, byte[]> blsByPoolHex,
          com.zw3rk.bean.consensus.peras.PerasParams params,
          long roundLength) {
    if (distribution.isEmpty()) {
      return null;
    }
    com.zw3rk.bean.consensus.peras.PerasCommittee committee;
    try {
      committee =
          com.zw3rk.bean.consensus.peras.PerasCommittee.fromPoolDistribution(
              epoch,
              nonce,
              distribution.get(),
              blsByPoolHex,
              params.targetCommitteeSize(),
              com.zw3rk.bean.consensus.peras.NonPersistentWeightMode.SPEC_MODEL);
    } catch (RuntimeException emptyCommittee) {
      return null;
    }
    long startSlot = epochs.firstSlotOf(epoch);
    long endSlot = epochs.firstSlotOf(epoch + 1);
    long startRound = Long.divideUnsigned(startSlot, roundLength);
    long endRound = Long.divideUnsigned(endSlot, roundLength);
    long startRoundSlot;
    try {
      startRoundSlot = Math.multiplyExact(startRound, roundLength);
    } catch (ArithmeticException overflow) {
      return null;
    }
    return new com.zw3rk.bean.consensus.peras.PerasEpochContextResolver.BoundedContext(
        epoch,
        new com.zw3rk.bean.consensus.peras.PerasRoundNo(startRound),
        new com.zw3rk.bean.consensus.peras.PerasRoundNo(endRound),
        committee,
        startRoundSlot,
        roundLength);
  }

  /**
   * R2 NEW C-3: one live Peras clock/GC tick — advance the vote round from the adopted tip slot AND
   * the wall-clock arrival instant (so quiet slots move the round too), then, when the settled slot
   * advanced past {@code lastPrunedSettledSlot}, prune certs/votes and compact the tracker's cert
   * rounds. Independent of {@code ledgerCheckpointMode} (default-OFF). Static and parameter-driven
   * so the regression test drives it directly.
   */
  static void drivePerasLiveTick(
      PerasDiffusionWiring.Session session,
      LedgerStateTracker tracker,
      long tipSlot,
      long settledSlot,
      java.util.concurrent.atomic.AtomicLong lastPrunedSettledSlot) {
    drivePerasLiveTick(session, tracker, tipSlot, settledSlot, lastPrunedSettledSlot, null, null);
  }

  /**
   * As {@link #drivePerasLiveTick(PerasDiffusionWiring.Session, LedgerStateTracker, long, long,
   * java.util.concurrent.atomic.AtomicLong)} plus the R3 H-2 re-provision retry: on {@code --peers}
   * the tracker's epoch hook fires inside the reorg BEFORE {@code LiveEpochNonce.set} publishes the
   * new epoch's nonce, so provisioning silently no-ops for the rest of the epoch. Whenever the
   * resolver's curr epoch lags the tracker's folded epoch (forward crossing OR cross-epoch
   * rollback), capture a fresh snapshot from the tracker and re-run provisioning — idempotent and
   * zero-work once converged (resolver curr == tracker epoch).
   */
  static void drivePerasLiveTick(
      PerasDiffusionWiring.Session session,
      LedgerStateTracker tracker,
      long tipSlot,
      long settledSlot,
      java.util.concurrent.atomic.AtomicLong lastPrunedSettledSlot,
      EpochSchedule epochs,
      byte[] snapshotStateBytes) {
    session.advanceVoteRoundForSlot(tipSlot);
    session.advanceVoteRoundFromClock();
    if (settledSlot > lastPrunedSettledSlot.get()) {
      session.pruneSettledBefore(settledSlot);
      tracker.compactPerasCertRoundsBefore(settledSlot);
      lastPrunedSettledSlot.set(settledSlot);
    }
    // R3 H-2: re-provision when the resolver lags the tracker's epoch (nonce published late).
    if (epochs != null && tracker.perasTrackingEnabled() && tracker.ledgerState() != null) {
      long trackerEpoch = tracker.ledgerState().currentEpoch();
      var resolverCurr =
          session
              .resolver()
              .snapshot()
              .curr()
              .map(com.zw3rk.bean.consensus.peras.PerasEpochContextResolver.BoundedContext::epoch);
      if (trackerEpoch >= 0 && resolverCurr.map(e -> e != trackerEpoch).orElse(true)) {
        var snap = tracker.capturePerasEpochSnapshotAt(tipSlot);
        if (snap != null && snap.epoch() == trackerEpoch) {
          provisionPerasEpochContextsFromSnapshot(
              session,
              snap,
              epochs,
              snapshotStateBytes,
              session.perasSnapshotEpoch(),
              session.epochNonceView());
        }
      }
    }
  }

  /**
   * R2 NEW C-3: the daemon driver behind {@link #drivePerasLiveTick} — polls the adopted tip and
   * the ImmutableDb settled tip once a second for the node's whole life (stops when the session
   * closes). Best-effort: a tick failure logs and retries next round.
   */
  static void startPerasLiveDriver(
      PerasDiffusionWiring.Session session,
      LedgerStateTracker tracker,
      ChainDb chainDb,
      long baseSlot) {
    startPerasLiveDriver(session, tracker, chainDb, baseSlot, null, null);
  }

  /** As above, with the epoch schedule + boot snapshot bytes for the R3 H-2 re-provision retry. */
  static void startPerasLiveDriver(
      PerasDiffusionWiring.Session session,
      LedgerStateTracker tracker,
      ChainDb chainDb,
      long baseSlot,
      EpochSchedule epochs,
      byte[] snapshotStateBytes) {
    var lastPruned = new java.util.concurrent.atomic.AtomicLong(-1L);
    Thread clockThread =
        Thread.ofPlatform()
            .daemon(true)
            .name("peras-live-clock")
            .uncaughtExceptionHandler(com.zw3rk.bean.network.mux.NodeFatal.HANDLER)
            .start(
            () -> {
              while (!session.isClosed() && !Thread.currentThread().isInterrupted()) {
                try {
                  long tipSlot =
                      tracker
                          .appliedPointLockFree()
                          .map(com.zw3rk.bean.ledger.conway.LedgerPoint::slot)
                          .orElse(baseSlot);
                  long settledSlot = chainDb.settledTip().map(b -> b.slotNo()).orElse(-1L);
                  drivePerasLiveTick(
                      session, tracker, tipSlot, settledSlot, lastPruned, epochs, snapshotStateBytes);
                } catch (RuntimeException tickFailed) {
                  LOG.log(
                      System.Logger.Level.WARNING,
                      "🍐 peras: live clock/GC tick deferred: " + tickFailed.getMessage());
                }
                try {
                  Thread.sleep(1_000L);
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                  return;
                }
              }
            });
    // R3 L-1: register the thread on the session so Session.close() interrupts it immediately.
    session.registerLiveClockThread(clockThread);
  }

  static SettledArm armSettledPair(
      LedgerStateTracker liveSigma,
      GovernanceTracker liveGov,
      LedgerStateTracker settledSigma,
      GovernanceTracker settledGov,
      java.util.OptionalInt drepMajor,
      Path dbDir,
      LedgerPoint seedPoint) {
    return armSettledPair(
        liveSigma,
        liveGov,
        settledSigma,
        settledGov,
        drepMajor,
        dbDir,
        seedPoint,
        java.util.function.UnaryOperator.identity());
  }

  /**
   * As above, with the certified-EB fold the settled pair goes through ({@link
   * #settledClosureFold}; identity off the Leios path). WS95: the live pair folds every certified
   * closure; a settled pair that does not writes a checkpoint without them.
   */
  static SettledArm armSettledPair(
      LedgerStateTracker liveSigma,
      GovernanceTracker liveGov,
      LedgerStateTracker settledSigma,
      GovernanceTracker settledGov,
      java.util.OptionalInt drepMajor,
      Path dbDir,
      LedgerPoint seedPoint,
      java.util.function.UnaryOperator<com.zw3rk.bean.consensus.runtime.BlockSink>
          certifiedClosureFold) {
    // HC21 (re-check R1): nothing ever pins the settled tracker, so its journal records no typed
    // priors; without this it paid the full prior cost (a mainnet boundary frame included).
    settledSigma.disableTypedPriors();
    // WS37 H1: the live pair gets this major from StatefulValidationWiring, and σ follows through
    // the listener ValidationStage attaches. Give the settled pair the same two calls, before its
    // first fold. Unseeded it folded vote delegations at major 9 on PV10 chains.
    drepMajor.ifPresent(
        major -> {
          settledGov.seedProtocolMajor(major);
          settledSigma.setDRepDelegationProtocolMajor(
              major, settledGov.delegationState().registeredDReps());
        });
    // WS44: the settled σ folds each block k blocks after the live composite and without a UTxO,
    // so it reads the forfeited collateral from the same per-block record the live UTxO sink
    // wrote (the live composite finishes a block before the settled fold may take it, WS39).
    // Unwired it would quarantine at the first phase-2-invalid transaction and the census gate
    // would stop every later checkpoint write.
    settledSigma.setCollateralFeeSource(liveSigma.collateralFeeSource());
    // WS38 H2: RATIFY/ENACT reach the live pair from outside the fold (deposit returns, the
    // proposal prune, the enacted major, staged reward parameters). The settled pair replays them
    // from the log at the same blocks. The live pair reports into it from the moment the follow
    // composite is wrapped — after the boot seeding above and in ValidationStage, which both pairs
    // get directly.
    RatifyDecisionLog decisions = new RatifyDecisionLog();
    return new SettledArm(
        new SettledLedgerCheckpointer(
            settledSigma, settledGov, dbDir, seedPoint, decisions, certifiedClosureFold),
        composite -> {
          liveSigma.recordDecisionsInto(decisions);
          liveGov.recordDecisionsInto(decisions);
          return decisions.bracket(composite);
        });
  }

  /**
   * WS95: the certified-EB fold for the settled pair — the decorator the live σ and governance
   * folds go through ({@code FoldSinkStage}), over the closures {@code closures} holds. Upstream
   * resolves and applies a CertRB's closure whenever it applies the block, also when it replays a
   * stored one (ouroboros-consensus {@code 27fa649} {@code Storage/LedgerDB/Forker.hs:574-594,
   * 651-662}). As in the from-genesis rebuild ({@code FromGenesisCertStateReplay#rebuildThrough}),
   * the settled chain is bean's own, already accepted on the follow path, so the certificate is
   * accepted and nothing is fetched: a closure the store does not hold folds body-only, and the
   * decision log then refuses the block because the live pair folded a closure there.
   */
  static java.util.function.UnaryOperator<com.zw3rk.bean.consensus.runtime.BlockSink>
      settledClosureFold(
          EbFoldingBlockSink.ClosureResolver closures,
          java.util.function.Function<byte[], Optional<EbFoldingBlockSink.Announced>>
              parentAnnouncement) {
    return pair -> {
      EbFoldingBlockSink fold =
          new EbFoldingBlockSink(
              pair,
              closures,
              parentAnnouncement,
              /* closureWaitMillis= */ 0,
              EbFoldingBlockSink.ClosureFetcher.NONE);
      fold.setCertVerifier(EbFoldingBlockSink.CertVerifier.ACCEPT_ALL);
      return fold;
    };
  }

  /**
   * WS56: rebuild a from-genesis boot's governance, σ and RATIFY monitor together from the local
   * chain, so a warm restart reaches the state the cold fold reached (WS52 H1). The monitor is
   * armed first — with the DRep-major listener and the enacted-updates sink it would otherwise get
   * in {@link ValidationStage} — so every boundary in the local history runs RATIFY exactly as the
   * live composite ran it; the rebuild then folds the chain through {@link
   * FromGenesisCertStateReplay#stateFold}. A cold boot (an empty chain store) folds nothing and the
   * follow applies every block through the same monitor. Package-visible for the regression.
   *
   * @return the armed monitor, or {@code null} when the boot has no RATIFY seed
   */
  static RatifyMonitor rebuildFromGenesis(
      ChainDb chainDb,
      LedgerStateTracker sigma,
      GovernanceWiring govWiring,
      BlockValidator blockValidatorForEnact,
      Mempool mempoolForEnact,
      java.util.function.BiConsumer<Long, List<byte[]>> enactedUpdatesSink,
      EbTxStore ebTxStore,
      NodeConfig.LeiosWire wire,
      NetworkTarget target,
      List<String> peerRoots,
      CollateralFeeStore collateralFees,
      RawUtxoStore genesisUtxo,
      int networkId,
      Path scratchDir) {
    return rebuildFromGenesis(
        chainDb,
        sigma,
        govWiring,
        blockValidatorForEnact,
        mempoolForEnact,
        enactedUpdatesSink,
        ebTxStore,
        wire,
        target,
        peerRoots,
        collateralFees,
        genesisUtxo,
        networkId,
        scratchDir,
        null,
        null);
  }

  /**
   * As above, fetching a missing boot closure on the armed generation with {@code
   * leiosParamsForEpoch} at {@code leiosEpochs}. A null schedule is the W36 fetch the shorter
   * overload has always made.
   */
  static RatifyMonitor rebuildFromGenesis(
      ChainDb chainDb,
      LedgerStateTracker sigma,
      GovernanceWiring govWiring,
      BlockValidator blockValidatorForEnact,
      Mempool mempoolForEnact,
      java.util.function.BiConsumer<Long, List<byte[]>> enactedUpdatesSink,
      EbTxStore ebTxStore,
      NodeConfig.LeiosWire wire,
      NetworkTarget target,
      List<String> peerRoots,
      CollateralFeeStore collateralFees,
      RawUtxoStore genesisUtxo,
      int networkId,
      Path scratchDir,
      java.util.function.LongFunction<com.zw3rk.bean.consensus.leios.LeiosParams>
          leiosParamsForEpoch,
      EpochSchedule leiosEpochs) {
    return rebuildFromGenesis(
        chainDb,
        sigma,
        govWiring,
        blockValidatorForEnact,
        mempoolForEnact,
        enactedUpdatesSink,
        ebTxStore,
        wire,
        target,
        peerRoots,
        collateralFees,
        genesisUtxo,
        networkId,
        scratchDir,
        leiosParamsForEpoch,
        leiosEpochs,
        null);
  }

  /**
   * As above; {@code onArmed} (B1, shadow only) sees the monitor right after it is built and before
   * the local chain is replayed through it, so a tap it installs sees every boundary.
   */
  static RatifyMonitor rebuildFromGenesis(
      ChainDb chainDb,
      LedgerStateTracker sigma,
      GovernanceWiring govWiring,
      BlockValidator blockValidatorForEnact,
      Mempool mempoolForEnact,
      java.util.function.BiConsumer<Long, List<byte[]>> enactedUpdatesSink,
      EbTxStore ebTxStore,
      NodeConfig.LeiosWire wire,
      NetworkTarget target,
      List<String> peerRoots,
      CollateralFeeStore collateralFees,
      RawUtxoStore genesisUtxo,
      int networkId,
      Path scratchDir,
      java.util.function.LongFunction<com.zw3rk.bean.consensus.leios.LeiosParams>
          leiosParamsForEpoch,
      EpochSchedule leiosEpochs,
      java.util.function.Consumer<RatifyMonitor> onArmed) {
    return rebuildFromGenesis(
        chainDb,
        sigma,
        govWiring,
        blockValidatorForEnact,
        mempoolForEnact,
        enactedUpdatesSink,
        ebTxStore,
        wire,
        target,
        peerRoots,
        collateralFees,
        genesisUtxo,
        networkId,
        scratchDir,
        leiosParamsForEpoch,
        leiosEpochs,
        onArmed,
        null);
  }

  /**
   * As above; {@code onFolded} (C4) receives the number of blocks the replay folded, so the caller
   * judges whether the re-fold ran from what the replay did, not by asking the store again.
   */
  static RatifyMonitor rebuildFromGenesis(
      ChainDb chainDb,
      LedgerStateTracker sigma,
      GovernanceWiring govWiring,
      BlockValidator blockValidatorForEnact,
      Mempool mempoolForEnact,
      java.util.function.BiConsumer<Long, List<byte[]>> enactedUpdatesSink,
      EbTxStore ebTxStore,
      NodeConfig.LeiosWire wire,
      NetworkTarget target,
      List<String> peerRoots,
      CollateralFeeStore collateralFees,
      RawUtxoStore genesisUtxo,
      int networkId,
      Path scratchDir,
      java.util.function.LongFunction<com.zw3rk.bean.consensus.leios.LeiosParams>
          leiosParamsForEpoch,
      EpochSchedule leiosEpochs,
      java.util.function.Consumer<RatifyMonitor> onArmed,
      java.util.function.LongConsumer onFolded) {
    GovernanceTracker governance = govWiring.governanceTracker();
    RatifyMonitor monitor = null;
    if (governance != null) {
      GovernanceBoot.followDRepMajor(governance, sigma);
      monitor =
          GovernanceBoot.buildRatifyMonitor(
              govWiring.ratifySeed(),
              governance,
              sigma,
              null, // a from-genesis boot serves no snapshot state
              blockValidatorForEnact,
              mempoolForEnact);
      if (monitor != null) {
        // L-GOVPARAM / DIJKSTRA-PP31-FROMGENESIS: the enacted updates of the local history too.
        ValidationStage.installEnactedUpdatesSink(
            enactedUpdatesSink, monitor::setEnactedParameterUpdatesSink);
      }
      if (monitor != null && onArmed != null) {
        onArmed.accept(monitor);
      }
    }
    long folded =
        rebuildFromGenesisCertState(
            chainDb,
            sigma,
            ebTxStore,
            wire,
            target,
            peerRoots,
            collateralFees,
            genesisUtxo,
            networkId,
            scratchDir,
            governance,
            monitor,
            leiosParamsForEpoch,
            leiosEpochs);
    if (onFolded != null) {
      onFolded.accept(folded);
    }
    return monitor;
  }

  /**
   * Run this stage. Moved verbatim from {@link FullNodeMain#run}; the statements, their order, the
   * threads they start and the lines they log are unchanged.
   */
  static LedgerContext build(
      BootConfigStage.BootConfig bootConfig,
      StorageStage.BootStorage bootStorage,
      LocalServicesStage.LocalServices localServices,
      ServeStage.Serving serving)
      throws Exception {
    final LedgerPoint basePoint = bootStorage.basePoint();
    final BlockValidator blockValidator = bootStorage.blockValidator();
    final NodeConfig cfg = bootConfig.cfg();
    final ChainDb chainDb = bootStorage.chainDb();
    final ChainNodeQueryState chainQueryState = localServices.chainQueryState();
    final List<String> configuredRoots = bootConfig.configuredRoots();
    final Optional<ConwayGenesis> conwayGenesis = bootConfig.conwayGenesis();
    final Path dbDir = bootConfig.dbDir();
    final EbTxStore ebTxStore = bootStorage.ebTxStore();
    final java.util.OptionalLong genesisGovActionLifetime = bootConfig.genesisGovActionLifetime();
    final LedgerCheckpointResume.Mode ledgerCheckpointMode = bootStorage.ledgerCheckpointMode();
    final java.util.concurrent.atomic.AtomicReference<SettledLedgerCheckpointer>
        ledgerCheckpointerRef = localServices.ledgerCheckpointerRef();
    final Optional<LedgerCheckpointResume.Validated> ledgerResume = bootStorage.ledgerResume();
    final Mempool mempool = bootStorage.mempool();
    final java.util.concurrent.atomic.AtomicReference<Runnable> mithrilSignerStop =
        serving.mithrilSignerStop();
    final String network = bootConfig.network();
    final int networkId = bootStorage.networkId();
    final java.util.List<Path> poolKeysDirs = bootConfig.poolKeysDirs();
    final boolean producerMode = bootConfig.producerMode();
    final AtomicBoolean running = localServices.running();
    final int securityParamK = bootConfig.securityParamK();
    final Optional<ShelleyGenesis> shelleyGenesis = bootConfig.shelleyGenesis();
    final Path shelleyGenesisFile = bootConfig.shelleyGenesisFile();
    final java.util.concurrent.atomic.AtomicReference<LedgerStateTracker> sigmaFoldReport =
        localServices.sigmaFoldReport();
    final java.util.concurrent.atomic.AtomicReference<java.util.function.Supplier<String>>
        committeeStatus = localServices.committeeStatus();
    final boolean sigmaResume = bootStorage.sigmaResume();
    final SnapshotNodeQueryState snapshotQueryState = localServices.snapshotQueryState();
    final byte[] snapshotStateBytes = bootStorage.snapshotStateBytes();
    final LiveUtxo snapshotUtxo = bootStorage.snapshotUtxo();
    final NetworkTarget target = bootConfig.target();
    // The shared injection. Resolved only inside the tracker-seed phase (below), and only on a
    // snapshot-less boot: the tracker seed is the only reader from here (the UTxO seed read it
    // earlier), and a snapshot boot seeds from the snapshot, so resolving here would parse a
    // document nothing uses. No local keeps the parsed maps: a local slot would stay a GC root
    // until this method returns (past the from-genesis refold), pinning ~1GB per 1.3M outputs on a
    // warm restart. Released below, once the settled seed (the last consumer) is done.
    final GenesisInjectionHolder injectionHolder = bootConfig.genesisInjection();
    // L-RAT: the governance enactor needs the live treasury pot, but the LedgerStateTracker that
    // owns it is built below. Hand the wiring a supplier over this holder and fill it once the
    // tracker exists; until then it reads 0, which stalls a treasury withdrawal instead of
    // enacting it against an unbounded pot.
    java.util.concurrent.atomic.AtomicReference<LedgerStateTracker> treasurySource =
        new java.util.concurrent.atomic.AtomicReference<>();
    // S4a (fold-l0): filled by FollowSinkStage with the LiveLedger once the composite exists.
    // Until then every reader below serves from the tracker, exactly as today.
    java.util.concurrent.atomic.AtomicReference<LiveLedger> liveLedger =
        new java.util.concurrent.atomic.AtomicReference<>();
    // WS46 (b): a TRUST resume seeds both governance trackers with the committee hot keys at the
    // checkpoint's settled point, not the snapshot's.
    final Optional<java.util.Map<Credential, Optional<Credential>>> resumedCommitteeHotKeys =
        sigmaResume && ledgerResume.isPresent()
            ? Optional.of(
                GovernanceBoot.resumedCommitteeHotKeys(
                    dbDir, ledgerResume.get().checkpoint().settledPoint()))
            : Optional.empty();
    // NDC-B11: a format 4 sidecar has exact hot keys and no resigned markers; both trackers then
    // report their committee as incomplete (and the committee rules read it as unknown).
    final boolean committeeMarkersLost =
        resumedCommitteeHotKeys.isPresent()
            && !GovernanceBoot.resumedCommitteeMarkersKnown(
                dbDir, ledgerResume.get().checkpoint().settledPoint());
    GovernanceWiring govWiring =
        GovernanceBoot.buildGovernance(
            snapshotStateBytes,
            snapshotQueryState,
            network,
            basePoint,
            sigmaResume,
            snapshotUtxo,
            ledgerResume,
            blockValidator,
            mempool,
            () -> {
              LedgerStateTracker tracker = treasurySource.get();
              return tracker == null
                  ? 0L
                  : tracker.ledgerState().pots().map(Pots::treasury).orElse(0L);
            },
            conwayGenesis,
            shelleyGenesis,
            // L-RWPP: the one-shot enactor's pparams also carry rho/tau/a0/nOpt, which the reward
            // calculation must pick up. Late-bound through the same holder as the treasury: the
            // enactor fires on a followed block, long after the tracker is armed below.
            (effectiveEpoch, pp) -> {
              LedgerStateTracker tracker = treasurySource.get();
              if (tracker != null) {
                tracker.stageEnactedRewardParams(effectiveEpoch, pp);
              }
            },
            resumedCommitteeHotKeys,
            // WB-11: the schedule's birth era keeps the seed's version exact on a
            // configuration-triggered boot (no 9.0 assumption).
            ProducerWiring.birthEraFor(bootConfig.nodeConfig(), shelleyGenesis));
    SnapshotLedgerStateFactory.GovernanceSeed govSeed = govWiring.govSeed();
    // PARAM-RESTORE (phase 2): on a snapshot boot the governed-parameter schedules start from the
    // snapshot's array (not the genesis file), and a TRUST resume adds the enacted history stored
    // with the checkpoint. Before the RATIFY monitor's sink is installed and the follow starts.
    final boolean noEpochsForSeed =
        snapshotStateBytes != null
            && govWiring.govEpochs() == null
            && (bootConfig.leiosParamsSchedule() != null
                || bootConfig.refScriptCapSchedule() != null);
    if (noEpochsForSeed) {
      LOG.log(
          System.Logger.Level.ERROR,
          "PARAM-RESTORE: this snapshot boot has no epoch schedule, so the snapshot's epoch is"
              + " unknown and the governed schedules are NOT seeded from its array; they keep the"
              + " genesis values");
    }
    final ParamRestore.Seeded paramSeed =
        noEpochsForSeed
            ? ParamRestore.Seeded.NONE
            : ParamRestore.apply(
                bootConfig.leiosParamsSchedule(),
                bootConfig.refScriptCapSchedule(),
                snapshotStateBytes,
                snapshotStateBytes == null || govWiring.govEpochs() == null
                    ? 0L
                    : govWiring.govEpochs().epochOf(basePoint.slot()),
                dbDir,
                sigmaResume && ledgerResume.isPresent() ? ledgerResume.get().settledPoint() : null);
    GovernanceTracker governanceTracker = govWiring.governanceTracker();
    if (committeeMarkersLost && governanceTracker != null) {
      governanceTracker.markCommitteeMarkersUnknown();
      LOG.log(
          System.Logger.Level.WARNING,
          "↻ NDC-B11 TRUST resume from a pre-marker (format 4) sidecar: the committee hot keys are"
              + " exact but a member that resigned is not marked, so the committee transaction"
              + " rules are skipped until a fresh fold or a snapshot boot");
    }
    ProtocolVersionEnactor pvEnactor = govWiring.pvEnactor();
    GovernanceEnactor govEnactor = govWiring.govEnactor();
    final EpochSchedule govEpochs = govWiring.govEpochs();
    final java.util.function.LongSupplier liveGovActionLifetime = govWiring.liveGovActionLifetime();
    VoteDelegationState seedVoteDelegation = govWiring.seedVoteDelegation();
    // The RatifyMonitor block below still captures these copies in its enact/refresh lambdas;
    // blockValidator is reassigned above, so not effectively final — keep the final copies here
    // (the same values buildGovernance captured for its own enact consumer).
    final BlockValidator blockValidatorForEnact = blockValidator;
    final Mempool mempoolForEnact = mempool;

    // Plan 1b/1c: keep the live cert/stake/pool state, per-epoch pool distribution, and
    // pots/rewards current with the followed chain — seeded from the snapshot. This is the source
    // the Praos leadership validation will consume past the snapshot epoch (removing the header
    // monitor's epoch-boundary pause) and the epoch reward engine. Seeding the incremental stake
    // scans the snapshot UTxO once (O(n)); gated to Preview/Preprod (linear epoch schedule, f =
    // 1/20). Defensive: a SNAPSHOT seeding failure disables the tracker, never the node. A
    // from-genesis seeding failure does NOT (BEAN-ADR-20260817-06): --shelley-genesis was
    // supplied, so it throws — on a warm boot nothing else parses the genesis, and the
    // snapshot-less boot's relaxed mempool means requireProducerValidationStateSource below
    // cannot catch a null tracker either.
    LedgerStateTracker ledgerStateTracker =
        BootTimers.global()
            .phase(
                "boot.tracker-seed",
                () ->
                    buildLedgerStateTracker(
                        snapshotStateBytes,
                        snapshotUtxo,
                        network,
                        target.magic(),
                        shelleyGenesis,
                        // Resolved inside the phase (not into a local): the maps must be
                        // collectible once the factory returns, not live in this frame past the
                        // refold below. Null on a snapshot boot, which never parses.
                        snapshotStateBytes == null
                            ? injectionHolder.get().orElse(null)
                            : null,
                        // #157 WP-C: on a TRUST resume, restore σ from the checkpoint at
                        // settledPoint (+ re-derive incremental stake from the resumed overlay)
                        // instead of snapshot-seeding; the boot replay then folds only
                        // (settledPoint, tip]. Empty ⇒ the unchanged snapshot seed.
                        sigmaResume ? ledgerResume : Optional.empty(),
                        genesisGovActionLifetime, // sigma-8b
                        // K-KPARAM: the undo log covers exactly what the store admits
                        securityParamK));
    if (ledgerStateTracker != null) {
      // WS44: σ reads each phase-2-invalid transaction's forfeited collateral from the record the
      // UTxO sink wrote, before any fold below (the from-genesis rebuild, the boot replay).
      ledgerStateTracker.setCollateralFeeSource(
          com.zw3rk.bean.consensus.runtime.CollateralFeeSource.of(bootStorage.collateralFees()));
    }
    // Peras C-4/H-1/H-2 + R2 NEW C-1/C-2/C-3 (LIVE tracker only; settledSigma below must never
    // overwrite these): wire the session's on-chain source to the LIVE tracker (forge
    // inclusion only — fetch-time BlockValidator deliberately has NO monotonicity source, R2
    // C-1), record the snapshot epoch whose nonces may fall back, provision (curr, prev) epoch
    // contexts, and drive the live round clock + settled-tip GC. The epoch hook receives the
    // tracker's captured lightweight snapshot and runs OUTSIDE the tracker monitor, reading the
    // topology-appropriate EpochNonceView late-bound from the session (FinishStage installs it
    // after this stage). No-op with --peras off.
    var perasBootSession = PerasDiffusionWiring.bootSession();
    if (perasBootSession != null && ledgerStateTracker != null) {
      perasBootSession.setLatestCertOnChainRoundSource(
          ledgerStateTracker::latestPerasCertOnChainRound);
      long perasSnapshotEpoch =
          basePoint != null && govEpochs != null
              ? govEpochs.epochOf(basePoint.slot())
              : ledgerStateTracker.ledgerState() != null
                  ? ledgerStateTracker.ledgerState().currentEpoch()
                  : -1L;
      perasBootSession.setPerasSnapshotEpoch(perasSnapshotEpoch);
      final long snapshotEpochForHook = perasSnapshotEpoch;
      ledgerStateTracker.setPerasEpochTransitionHook(
          (java.util.function.Consumer<LedgerStateTracker.PerasEpochSnapshot>)
              snap ->
                  provisionPerasEpochContextsFromSnapshot(
                      perasBootSession,
                      snap,
                      govEpochs,
                      snapshotStateBytes,
                      snapshotEpochForHook,
                      perasBootSession.epochNonceView()));
      provisionPerasEpochContexts(
          perasBootSession,
          ledgerStateTracker,
          govEpochs,
          snapshotStateBytes,
          perasSnapshotEpoch,
          perasBootSession.epochNonceView(),
          basePoint != null ? basePoint.slot() : 0L);
      // R3 L-2: the wall-clock round advance honors the genesis slot length, not a hardcoded 1s.
      perasBootSession.setSlotLengthMillis(
          shelleyGenesis.map(ShelleyGenesis::slotLengthMillis).orElse(1000L));
      // R2 NEW C-3: live round clock + settled-tip GC driver (independent of
      // ledgerCheckpointMode, which stays default-OFF). R3 H-2: carries the epoch schedule +
      // boot snapshot bytes so the tick can re-provision when the resolver lags the tracker
      // epoch (the --peers LiveEpochNonce publication lag).
      startPerasLiveDriver(
          perasBootSession,
          ledgerStateTracker,
          chainDb,
          basePoint != null ? basePoint.slot() : 0L,
          govEpochs,
          snapshotStateBytes);
    }
    // Mithril boot stall (2026-11-18): a snapshot-seeded tracker IS the ledger state at the
    // snapshot point until it folds a block. Say so, so the branch ledger gate can judge the first
    // branch of a fresh snapshot boot at its exact ancestor (the snapshot point) instead of
    // holding it as unjudgeable for ever. A TRUST resume (sigmaResume) is seeded at its checkpoint
    // and replays from there; it is left as it was.
    if (snapshotStateBytes != null && !sigmaResume && basePoint != null) {
      if (ledgerStateTracker != null) {
        ledgerStateTracker.seedAnchor(basePoint);
      }
      if (governanceTracker != null) {
        governanceTracker.seedAnchor(basePoint);
      }
    }
    // NDC-4 committee: the hot-key fold of the governance tracker over the monitor's enacted
    // committee; unwired (UNKNOWN) when this boot keeps no committee.
    final CommitteeStateSource committeeSource =
        CommitteeStateSource.of(
            governanceTracker,
            govWiring.ratifySeed() == null ? null : govWiring.ratifySeed().committee(),
            // NDC-B18 fix4: a point in an epoch the RATIFY monitor has not entered is pending.
            govWiring.ratifySeed() == null ? null : govWiring.ratifySeed().epochs()::epochOf);
    if (committeeSource.wired()) {
      // NDC fix5 (R5): the committee counters on the 30s status line, with the block path's pending
      // answers (blockValidatorForEnact is the validator the seam is wired into, or null).
      committeeStatus.set(
          () ->
              committeeSource.statusLine(
                  blockValidatorForEnact == null ? 0L : blockValidatorForEnact.committeePending()));
    }
    StatefulValidationWiring.armLedgerStateSources(
        producerMode,
        mempool,
        ledgerStateTracker,
        governanceTracker,
        blockValidator,
        treasurySource,
        sigmaFoldReport,
        committeeSource,

        // NDC-B20: the forge epoch map is the schedule the ledger tracker and the monitor share
        // (GovernanceBoot.govEpochs), on the from-genesis arm too.
        govEpochs::epochOf);

    // #204: the forge's mempool-readiness point is deliberately NOT seeded here. The boot replay
    // below has not run yet, so the chain tip at this instant is exactly the stale-derived-state
    // situation the gate exists to catch. It is seeded after every replay path completes — see
    // seedMempoolReadiness.

    // #157 WP-D: arm the INDEPENDENT settled-frontier σ+gov checkpointer (mirrors #78's
    // SettledNonceCheckpointer for η). It owns its OWN σ+gov trackers — seeded identically to the
    // live ones (restore-on-TRUST / snapshot-seed) but NOT shared (the live pair runs at the
    // volatile tip; these lag at the settled tip, the point the LedgerCheckpoint must key to).
    // The
    // 60s cadence + shutdown hook drive its advance() (set above via ledgerCheckpointerRef).
    // Cost:
    // a second σ+gov seed + fold — opt-in behind the default-OFF flag, owner-gated per network.
    java.util.function.UnaryOperator<com.zw3rk.bean.consensus.runtime.BlockSink> settledBracket =
        live -> live;
    if (ledgerCheckpointMode.enabled()
        && snapshotStateBytes != null
        && snapshotUtxo != null
        && ledgerStateTracker != null
        && governanceTracker != null) {
      try {
        // CKD (owner decision 2026-11-23) + CKD-cred (owner decision 2026-11-24): the
        // settled tracker's incremental stake and credential-keyed accounting maps are a sharing
        // copy of the live tracker's, which was seeded from the same UTxO at the same point and has
        // folded nothing yet; both trackers then hold one set of per-output entries and one set of
        // credential keys/values instead of two
        // (mainnet: 10.5 GB live heap with the checkpoint, 5.0 GB without; rel-mithril heap-b2).
        // Should the live tracker have folded already, the settled one scans the UTxO as before.
        final LedgerStateTracker liveSigmaForShare = ledgerStateTracker;
        final LiveUtxo utxoForSeed = snapshotUtxo;
        LedgerStateTracker settledSigma =
            buildLedgerStateTracker(
                snapshotStateBytes,
                snapshotUtxo,
                network,
                target.magic(),
                shelleyGenesis,
                // Null: the settled seed only runs on snapshot boots (the enclosing if requires
                // snapshotStateBytes != null), which never parse the injection.
                null,
                sigmaResume ? ledgerResume : Optional.empty(),
                genesisGovActionLifetime, // sigma-8b
                securityParamK, // K-KPARAM
                settledState -> {
                  if (!liveSigmaForShare.shareIncrementalStakeWith(settledState)) {
                    LOG.log(
                        System.Logger.Level.WARNING,
                        "↻ #157 settled checkpointer: the live tracker has already folded a"
                            + " block, so the settled tracker scans the UTxO for its own"
                            + " incremental stake (no sharing)");
                    utxoForSeed.forEachLiveOutput(settledState::seedUtxo);
                  }
                });
        GovernanceTracker settledGov =
            settledGovernance(
                sigmaResume ? ledgerResume : Optional.empty(),
                govSeed,
                seedVoteDelegation,
                govEpochs,
                liveGovActionLifetime,
                resumedCommitteeHotKeys,
                snapshotStateBytes); // WS87: seeds the snapshot pulser (format-3 persistence)
        if (committeeMarkersLost) {
          settledGov.markCommitteeMarkersUnknown(); // NDC-B11: the next sidecar says so too
        }
        LedgerPoint settledSeedPoint = sigmaResume ? ledgerResume.get().settledPoint() : basePoint;
        if (settledSigma != null && settledSeedPoint != null) {
          SettledArm settled =
              armSettledPair(
                  ledgerStateTracker,
                  governanceTracker,
                  settledSigma,
                  settledGov,
                  StatefulValidationWiring.drepMajorAtBoot(
                      sigmaResume, settledGov, snapshotQueryState),
                  dbDir,
                  settledSeedPoint,
                  ebTxStore == null
                      ? java.util.function.UnaryOperator.identity()
                      : settledClosureFold(
                          (slot, ebHash) ->
                              ebTxStore.get(slot, ebHash).filter(txs -> !txs.isEmpty()),
                          FoldSinkStage.parentAnnouncement(chainDb)));
          settledBracket = settled.bracket();
          ledgerCheckpointerRef.set(settled.checkpointer());
          // Peras C-4: the settled seed point is the boot settled tip — prune certs/votes
          // strictly below it, tick the vote round, and compact the tracker's cert rounds
          // into its settled baseline (H-2). No-op with --peras off.
          if (perasBootSession != null) {
            perasBootSession.pruneSettledBefore(settledSeedPoint.slot());
            perasBootSession.advanceVoteRoundForSlot(settledSeedPoint.slot());
            ledgerStateTracker.compactPerasCertRoundsBefore(settledSeedPoint.slot());
          }
          startShareStatsLog(ledgerStateTracker, settledSigma);
          startHeapGauges(
              ledgerStateTracker,
              settledSigma,
              governanceTracker,
              settledGov,
              ledgerCheckpointerRef);
          LOG.log(
              System.Logger.Level.INFO,
              String.format(
                  "↻ #157 %s: settled σ+gov checkpointer armed (seeded at slot %d) — writes the"
                      + " LedgerCheckpoint at the settled tip on the 60s cadence + shutdown",
                  ledgerCheckpointMode, settledSeedPoint.slot()));
        }
      } catch (RuntimeException e) {
        LOG.log(
            System.Logger.Level.WARNING,
            "↻ #157 settled checkpointer disabled (writes off this run): " + e);
      }
    }

    // The tracker seed (live and settled) is the last consumer of the shared genesis
    // injection — the UTxO seed read it earlier and nothing downstream does — so release the
    // million-entry maps (and the raw document, if still unparsed on a snapshot boot) here.
    // The follow loop captures bootConfig until shutdown: without this the injection would pin
    // gigabytes for the node's whole life. Idempotent; a no-op when the boot never parsed.
    injectionHolder.release();

    // Before any certificate fold. ValidationStage attaches the ledger listener later, so the seed
    // writes both indexes here. Absent genesis, or a major that is not positive, leaves major 9.
    // Snapshot boot seeds the served major later and must not be overwritten with the Shelley
    // genesis major.
    if (snapshotStateBytes == null) {
      seedFromGenesisDRepMajor(governanceTracker, ledgerStateTracker, shelleyGenesis);
    }

    // #117 from-genesis CertState rebuild. The from-genesis tracker (above) is seeded at GENESIS
    // —
    // epoch 0, bootstrap pool only — but the durable UTxO overlay makes the live follow RESUME
    // FROM THE TIP, not genesis. The tracker is a follow BlockSink, so without this it would
    // never
    // fold the historical pool-registration / stake-delegation certs (registered far behind the
    // tip) and every pool would read registered=false / σ=0 — a from-genesis producer could never
    // be VRF-elected. Replay the local durable chain (ChainDb, genesis→tip) through the tracker
    // now, BEFORE the follow starts, to rebuild the CertState. Fold-only (the blocks are settled/
    // trusted locally — no re-validation), CertState-only (the persisted UTxO overlay is already
    // correct and untouched), and idempotent per point (the follow's resume re-application skips
    // what this folded). A no-op on a true cold from-genesis boot (an empty store). Guarded to
    // the
    // from-genesis path only — a snapshot-bootstrapped tracker is seeded near the tip already.
    //
    // WS56: governance and the RATIFY monitor are rebuilt in the same walk (rebuildFromGenesis), so
    // the warm state equals the cold fold's; ValidationStage reuses the monitor armed here.
    RatifyMonitor fromGenesisRatifyMonitor = null;
    GenesisParamShadow genesisParams = null;
    FromGenesisParamFollower paramFollower = null;
    boolean ratifyMonitorArmed = false;
    final long refoldedBlocks = chainDb.size();
    boolean refoldComplete = false;
    final boolean refoldAttempted =
        snapshotStateBytes == null && shelleyGenesis.isPresent() && ledgerStateTracker != null;
    final java.util.concurrent.atomic.AtomicLong replayFolded =
        new java.util.concurrent.atomic.AtomicLong();
    if (refoldAttempted) {
      // WS93 diagnostic (default off): with the certificate journal on, the replay consults a
      // ledger certificate verifier on this tracker, warmed in-fold at each boundary, so every
      // historical certificate is journaled with a real verdict. Cleared after the replay; the
      // live verifier (FoldSinkStage) replaces the boundary observer it installs.
      if (com.zw3rk.bean.node.leios.LeiosCertJournal.fromProperty() != null) {
        FromGenesisCertStateReplay.setReplayCertObserver(
            LeiosBootWiring.ledgerCertVerifier(
                ledgerStateTracker,
                true,
                shelleyGenesis,
                network,
                bootConfig.leiosParamsForEpoch(),
                // S4c: the LiveLedger FollowSinkStage fills later; reads use it when bound.
                liveLedger::get));
      }
      // B1: the from-genesis parameter state. The mempool runs on it (OWNER 2026-11-02: the
      // network's parameters, every enacted key), handed over before the re-fold so the re-fold
      // brings it to the tip's epoch; the shadow compares it with what each consumer uses.
      FromGenesisParamFollower.Built b1 =
          BootTimers.global().phase("boot.pparams-build", () -> genesisParamState(bootConfig));
      final FromGenesisParamFollower follower =
          BootTimers.global()
              .phase(
                  "boot.pparams-arm",
                  () ->
                      FromGenesisParamFollower.arm(
                          b1, mempool, bootStorage.fromGenesisMempoolBase() != null));
      paramFollower = follower;
      if (follower != null) {
        follower.attachBlockValidator(blockValidator); // B5: before the re-fold, as the mempool
      } else if (blockValidator != null) {
        LOG.log(
            System.Logger.Level.WARNING,
            "from-genesis block validator stays on the genesis scalars (no network parameter"
                + " state, see the PPARAMS-SOURCE line): an enacted change is NOT followed, so"
                + " its divergence counts are unreliable");
        // C5-PP: and the multi-peer gate, which judges with it and enforces by default, must not
        // refuse a branch for a rule those scalars may get wrong: such a branch is held instead.
        blockValidator.markProtocolParamsUncertain(
            0L,
            "this from-genesis boot follows no enacted parameter change (no network parameter"
                + " state)");
      }
      armHeaderEnvelope(follower, chainQueryState, bootStorage.headerMonitor(), blockValidator);
      // Conway bindings follow the schedule-aware BirthEra verdict (b1.birth), never the raw
      // genesis-major bornInConway probe: an earlier-born schedule with Conway siblings is not
      // Conway-born and must not bind Conway parameters or an era floor of 9.
      boolean conwayBorn =
          b1.birth().filter(e -> e == com.zw3rk.bean.network.protocols.era.Era.CONWAY).isPresent();
      if (conwayBorn) {
        bindConwayParameters(
            follower,
            chainQueryState,
            FullNodeMain.followEpochSchedule(true, shelleyGenesis, network));
      }
      // WB-11: serve B1's array over N2C (GetCurrentPParams) on a Conway-born boot — the
      // genesis-derived parameters (ledger version, cost models, limits) the chain enacts, read
      // live per query so a later boundary's enactment is served, not the boot array. The
      // governed (W42) Dijkstra path keeps its previous source untouched.
      if (follower != null && chainQueryState != null && conwayBorn) {
        chainQueryState.bindGenesisPParams(
            () -> follower.state().servedArrayFor(follower.currentEpoch()));
      }
      genesisParams = genesisParamShadow(bootConfig, bootStorage, govWiring, mempool, b1, follower);
      final GenesisParamShadow shadow = genesisParams;
      java.util.function.BiConsumer<Long, List<byte[]>> enactedSink =
          ValidationStage.enactedUpdatesSink(
              bootConfig.leiosParamsSchedule(),
              bootConfig.refScriptCapSchedule(),
              mempool,
              bootStorage.fromGenesisMempoolBase(),
              follower);
      enactedSink = withShadow(enactedSink, shadow);
      fromGenesisRatifyMonitor =
          rebuildFromGenesis(
              chainDb,
              ledgerStateTracker,
              govWiring,
              blockValidatorForEnact,
              mempoolForEnact,
              enactedSink,
              ebTxStore,
              cfg.leiosWire(),
              target,
              configuredRoots,
              // WS44: σ reads the collateral-fee record; a store the chain predates is backfilled
              // once from the genesis UTxO base, in a scratch overlay next to the store.
              bootStorage.collateralFees(),
              bootStorage.rawUtxo(),
              networkId,
              dbDir.resolve("collateral-fee-backfill.tmp"),
              bootConfig.leiosParamsForEpoch(),
              FullNodeMain.followEpochSchedule(true, shelleyGenesis, network),
              versionTap(follower, shadow),
              replayFolded::set);
      FromGenesisCertStateReplay.setReplayCertObserver(null);
      if (shadow != null) {
        shadow.endRefold();
      }
      followNetworkDecidedParameters(blockValidator, follower, fromGenesisRatifyMonitor);
      if (fromGenesisRatifyMonitor != null) {
        // PARAM-RESTORE: a rollback past an enacting boundary drops that boundary's entries.
        final java.util.function.LongConsumer scheduleRollback =
            ValidationStage.rolledBackSink(
                bootConfig.leiosParamsSchedule(), bootConfig.refScriptCapSchedule());
        fromGenesisRatifyMonitor.setRolledBackToEpochSink(
            withShadowRollback(withFollowerRollback(scheduleRollback, follower), shadow));
      }
      ratifyMonitorArmed = true;
      // The same question the replay asked of the store (STO25-1): a front-pruned store was not
      // folded, so the schedules hold genesis values only.
      refoldComplete =
          refoldRan(fromGenesisRatifyMonitor != null, refoldedBlocks, replayFolded.get());
      markIncompleteRefold(blockValidator, refoldComplete);
    } else if (bootStorage.fromGenesisMempoolBase() != null) {
      // A mempool armed from genesis with no ledger tracker to fold enactments: say it is frozen.
      // The birth era still travels with it (Astra final N2), so the decoder floor arms even
      // though no parameter state is built.
      FromGenesisParamFollower.arm(
          new FromGenesisParamFollower.Built(
              null,
              "no ledger state tracker on this boot",
              ProducerWiring.birthEraFor(bootConfig.nodeConfig(), shelleyGenesis)),
          mempool,
          true);
    }

    FromGenesisEpochNonce fromGenesisEpochNonce =
        BootTimers.global()
            .phase(
                "boot.eta",
                () ->
                    buildFromGenesisEpochNonce(
                        producerMode,
                        snapshotStateBytes,
                        shelleyGenesis,
                        shelleyGenesisFile,
                        chainDb));

    startMithrilSigner(
        cfg,
        target,
        shelleyGenesis,
        chainDb,
        ledgerStateTracker,
        poolKeysDirs,
        dbDir,
        mithrilSignerStop,
        // S4c (fold-l0): the LiveLedger once FollowSinkStage builds it.
        liveLedger::get);

    bindLiveLedgerIntoQueries(
        snapshotQueryState,
        chainQueryState,
        ledgerStateTracker,
        governanceTracker,
        networkId,
        snapshotStateBytes,
        shelleyGenesis
            .map(ShelleyGenesis::maxLovelaceSupply)
            .orElse(FullNodeMain.MAX_LOVELACE_SUPPLY),
        // S4c (fold-l0): the LiveLedger FollowSinkStage fills once the composite exists; the
        // N2C staking projections read through it from the first query after that.
        liveLedger::get);

    return new LedgerContext(
        blockValidatorForEnact,
        fromGenesisEpochNonce,
        govEnactor,
        govWiring,
        governanceTracker,
        ledgerStateTracker,
        mempoolForEnact,
        pvEnactor,
        settledBracket,
        fromGenesisRatifyMonitor,
        ratifyMonitorArmed,
        refoldComplete,
        refoldedBlocks,
        refoldAttempted,
        paramSeed,
        genesisParams,
        paramFollower,
        liveLedger);
  }

  /**
   * C5-PP B1: on a from-genesis boot a block in an epoch the tip has not entered is judged under
   * the network's parameters with the boundary's decided updates ({@link
   * FromGenesisParamFollower#decidedArrayFor}; upstream ticks across the boundary first), not under
   * the RATIFY monitor's holder array, whose base is the built-in mainnet Conway baseline plus the
   * conway-genesis keys, not the network's. A no-op when any of the three is missing.
   */
  static void followNetworkDecidedParameters(
      BlockValidator validator, FromGenesisParamFollower follower, RatifyMonitor monitor) {
    if (validator == null || follower == null || monitor == null) {
      return;
    }
    validator.followDecidedParameters(
        monitor::observedTipEpoch, epoch -> follower.decidedArrayFor(epoch, monitor));
  }

  /**
   * C5-PP review-3 F1: a from-genesis re-fold that did not fold the stored chain from block 0 (a
   * front-pruned store under --history-retention, STO25-1, folds nothing; or no monitor armed)
   * follows no enacted parameter change since genesis, so the validator's parameters are unknown
   * from epoch 0. A no-op for a complete re-fold or without a validator. Package-visible for the
   * regression test.
   */
  static void markIncompleteRefold(BlockValidator validator, boolean refoldComplete) {
    if (validator == null || refoldComplete) {
      return;
    }
    validator.markProtocolParamsUncertain(
        0L,
        "the from-genesis re-fold did not fold the stored chain from block 0 (a front-pruned"
            + " store?), so the parameter changes enacted since genesis are not known");
  }

  /**
   * C4: whether the from-genesis re-fold really rebuilt the governed schedules, from what the
   * replay did. An empty store folds nothing and is complete (a cold boot). A non-empty store folds
   * at least its genesis block; a replay that folded none of {@code storedBlocks} refused it
   * (front-pruned, STO25-1), so the schedules hold genesis values only.
   */
  static boolean refoldRan(boolean monitorArmed, long storedBlocks, long replayFolded) {
    return monitorArmed && (storedBlocks == 0 || replayFolded > 0);
  }

  /**
   * ZD58: arm the header-envelope checks (K-OBSOLETE's enacted protocol major, HDR27-1's max header
   * size) on a snapshot-less boot, where no served pparams exist for them. The from-genesis
   * parameter follower is the source: its enacted array gives the major, its current parameters the
   * header bound. Both checks equal upstream's unconditional envelope checks (consensus {@code
   * EnvelopeChecks}); on magic-164 the enacted major is the genesis 12, which the {@code --leios}
   * build supports. Without a follower the checks stay unarmed, and the boot says so.
   */
  static void armHeaderEnvelope(
      FromGenesisParamFollower follower,
      ChainNodeQueryState chainQueryState,
      HeaderMonitor headerMonitor) {
    armHeaderEnvelope(follower, chainQueryState, headerMonitor, null);
  }

  /**
   * As above. With {@code blockValidator} (the from-genesis validator the follower feeds per epoch)
   * the single-peer header monitor reads the header bound in force at each header's slot, as a
   * snapshot boot's monitor does, not the flat bound of the live tip (ZD58 lag, HDR27-1 armed on
   * this boot path); without it the monitor takes the follower's current bound.
   */
  static void armHeaderEnvelope(
      FromGenesisParamFollower follower,
      ChainNodeQueryState chainQueryState,
      HeaderMonitor headerMonitor,
      BlockValidator blockValidator) {
    if (follower == null) {
      System.getLogger(LedgerStage.class.getName())
          .log(
              System.Logger.Level.WARNING,
              "⚠️  ZD58 header envelope: K-OBSOLETE (enacted protocol major) and HDR27-1 (max"
                  + " header size) are NOT armed on this snapshot-less boot: there is no"
                  + " from-genesis parameter follower to read them from");
      return;
    }
    java.util.function.LongSupplier major = follower.enactedProtocolMajor();
    java.util.function.LongSupplier maxHeader = follower.maxBlockHeaderSize();
    if (chainQueryState != null) {
      chainQueryState.bindHeaderEnvelope(major, maxHeader);
    }
    if (headerMonitor != null) {
      headerMonitor.setEnactedProtocolMajor(major);
      // HDR27-1: armed on this boot path too (it was left unwired here).
      if (blockValidator != null) {
        headerMonitor.setMaxBlockHeaderSizeAt(blockValidator::maxBlockHeaderSizeAt);
      } else {
        headerMonitor.setMaxBlockHeaderSize(maxHeader);
      }
    }
    System.getLogger(LedgerStage.class.getName())
        .log(
            System.Logger.Level.INFO,
            "🛡️  ZD58 header envelope armed from the from-genesis parameter follower: K-OBSOLETE"
                + " enacted major source=enacted-array (currently "
                + HeaderMonitor.enactedMajorOrUnknown(major)
                + "), HDR27-1 max header size source="
                + (blockValidator != null ? "per-slot-block-validator" : "current-pparams")
                + " (currently "
                + maxHeader.getAsLong()
                + ")");
  }

  /**
   * B1 (shadow only): {@code first} followed by the shadow, so both governed schedules are already
   * updated for the epoch when the shadow compares with them. {@code first} may be null. The shadow
   * runs even when {@code first} throws (a schedule or the mempool follower failed), so the
   * disagreement that failure leaves is compared and counted; the failure still propagates.
   */
  static java.util.function.BiConsumer<Long, List<byte[]>> withShadow(
      java.util.function.BiConsumer<Long, List<byte[]>> first, GenesisParamShadow shadow) {
    if (shadow == null || !shadow.built()) {
      return first;
    }
    return ValidationStage.keepingRegistration(
        (epoch, updates) -> {
          try {
            if (first != null) {
              first.accept(epoch, updates);
            }
          } finally {
            shadow.onEnacted(epoch, updates); // never throws: it counts its own failures
          }
        },
        first);
  }

  /** B1 (shadow only): the rollback hook of the schedules, then the shadow. May return null. */
  static java.util.function.LongConsumer withShadowRollback(
      java.util.function.LongConsumer schedules, GenesisParamShadow shadow) {
    if (shadow == null || !shadow.built()) {
      return schedules;
    }
    return epoch -> {
      if (schedules != null) {
        schedules.accept(epoch);
      }
      shadow.onRollback(epoch);
    };
  }

  /**
   * B1 (shadow only): installs the protocol-version tap on the monitor as soon as it is armed,
   * before the local chain is replayed through it.
   */
  static java.util.function.Consumer<RatifyMonitor> shadowTap(GenesisParamShadow shadow) {
    return versionTap(null, shadow);
  }

  /**
   * The protocol-version tap of the from-genesis parameter state: the follower (which folds the
   * state) first, then the shadow. Installed as soon as the monitor is armed, before the local
   * chain is replayed through it. Either may be null.
   */
  static java.util.function.Consumer<RatifyMonitor> versionTap(
      FromGenesisParamFollower follower, GenesisParamShadow shadow) {
    boolean withShadow = shadow != null && shadow.built();
    return monitor -> {
      if (follower != null && withShadow) {
        monitor.setEnactedVersionSink(
            (epoch, version) -> {
              follower.onVersion(epoch, version);
              shadow.onVersion(epoch, version);
            });
      } else if (follower != null) {
        monitor.setEnactedVersionSink(follower::onVersion);
      } else if (withShadow) {
        monitor.setEnactedVersionSink(shadow::onVersion);
      }
    };
  }

  /** The rollback hook of the schedules, then the follower (it re-hands the mempool). */
  static java.util.function.LongConsumer withFollowerRollback(
      java.util.function.LongConsumer schedules, FromGenesisParamFollower follower) {
    if (follower == null) {
      return schedules;
    }
    return epoch -> {
      if (schedules != null) {
        schedules.accept(epoch);
      }
      follower.onRollback(epoch);
    };
  }

  /** Use the same enacted Conway parameters for local queries, validation and block packing. */
  static void bindConwayParameters(
      FromGenesisParamFollower follower, ChainNodeQueryState chainQueryState, EpochSchedule epochs) {
    if (follower != null && chainQueryState != null) {
      chainQueryState.bindProtocolParameters(follower.state()::enactedArrayFor, epochs::epochOf);
    }
  }

  /**
   * B1's state for a from-genesis boot, or why there is none. The {@link
   * com.zw3rk.bean.node.genesis.BirthEra} verdict inside {@link FromGenesisParamFollower#build}
   * decides: a Dijkstra birth (or a legacy Dijkstra-major genesis) builds the 54-entry Dijkstra
   * state, a Conway birth (scheduled, or a legacy Conway-major genesis) the 31-entry Conway state,
   * and anything unbootable — or unreadable — stays unbuilt. The boot's located node config travels
   * in (not a re-located sibling) so B1 judges the schedule the forge judges. Never throws.
   */
  static FromGenesisParamFollower.Built genesisParamState(
      BootConfigStage.BootConfig bootConfig) {
    if (bootConfig.shelleyGenesisFile() == null || bootConfig.shelleyGenesis().isEmpty()) {
      return FromGenesisParamFollower.Built.notBuilt("no shelley genesis file");
    }
    // The schedule-aware BirthEra verdict inside FromGenesisParamFollower.build decides (see the
    // javadoc above): no raw bornInConway / leiosParamsSchedule bypasses — an earlier-born
    // schedule must degrade exactly as before this matrix, and a Conway birth builds the
    // Conway state through the same schedule the forge judges.
    return FromGenesisParamFollower.build(
        bootConfig.shelleyGenesisFile(),
        bootConfig.shelleyGenesis().get(),
        bootConfig.nodeConfig());
  }

  /**
   * B1: the shadow for a from-genesis boot, or {@code null} when it is switched off or the boot has
   * no dijkstra-genesis schedule to compare. It reads the state {@code b1} that {@code follower}
   * folds (when armed). Never throws.
   */
  private static GenesisParamShadow genesisParamShadow(
      BootConfigStage.BootConfig bootConfig,
      StorageStage.BootStorage bootStorage,
      GovernanceWiring govWiring,
      Mempool mempool,
      FromGenesisParamFollower.Built b1,
      FromGenesisParamFollower follower) {
    try {
      if (!GenesisParamShadow.enabled()
          || bootConfig.shelleyGenesisFile() == null
          || bootConfig.shelleyGenesis().isEmpty()
          || bootConfig.leiosParamsSchedule() == null) {
        return null;
      }
      ShelleyGenesis genesis = bootConfig.shelleyGenesis().get();
      var seed = govWiring == null ? null : govWiring.ratifySeed();
      return GenesisParamShadow.borrowing(
          b1,
          follower != null,
          new GenesisParamShadow.Sources(
              seed == null ? null : seed.currentPParams(),
              bootStorage.fromGenesisMempoolBase(),
              bootConfig.refScriptCapSchedule(),
              bootConfig.leiosParamsSchedule(),
              mempool == null ? null : mempool::protocolMajor,
              GenesisParamShadow.servedByN2cToday(),
              com.zw3rk.bean.ledger.conway.LeiosPrototype.active(),
              genesis.slotLengthMillis(),
              genesis.pparamScalars().getOrDefault("maxBlockBodySize", 0L),
              follower == null ? null : mempool::publishedProtocolParams));
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "GENESIS-PARAMS shadow not started: " + e);
      return null;
    }
  }
}
