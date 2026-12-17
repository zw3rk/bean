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

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.utxo.CollateralFeeRecorder;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotBundleLoader;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotLedgerStateFactory;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.node.MithrilSnapshotVerification.VerificationPolicy;
import com.zw3rk.bean.node.forge.PoolKeys;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import com.zw3rk.bean.node.perf.LiveMetrics;
import com.zw3rk.bean.node.perf.MetricsServer;
import com.zw3rk.bean.node.pq.PqPoolKeys;
import com.zw3rk.bean.node.sync.SyncTimers;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;

/**
 * Bootstrap + setup helpers for {@link FullNodeMain}: load the snapshot bundle, decode the
 * governance seed, compose the follow sink, list our own pool ids, and run the summary loop.
 * Extracted to keep the composition root small (tech-debt #64).
 */
final class NodeBootstrap {
  private static final System.Logger LOG = System.getLogger(NodeBootstrap.class.getName());

  private NodeBootstrap() {}

  /**
   * Back-compatible snapshot load helper: {@code insecureSnapshot} maps to a dev/test override,
   * otherwise missing trust artifacts warn. Public producer startup uses the policy overload below.
   */
  static SnapshotBundleLoader.Bundle loadSnapshotBundle(
      Path snapshotState, Path ancillaryVkey, boolean insecureSnapshot) throws Exception {
    return loadSnapshotBundle(
        snapshotState,
        ancillaryVkey,
        insecureSnapshot ? VerificationPolicy.INSECURE_DEV_OVERRIDE : VerificationPolicy.WARN_ONLY);
  }

  static SnapshotBundleLoader.Bundle loadSnapshotBundle(
      Path snapshotState, Path ancillaryVkey, VerificationPolicy verificationPolicy)
      throws Exception {
    return loadSnapshotBundle(snapshotState, ancillaryVkey, verificationPolicy, null);
  }

  static SnapshotBundleLoader.Bundle loadSnapshotBundle(
      Path snapshotState,
      Path ancillaryVkey,
      VerificationPolicy verificationPolicy,
      String pinnedNetwork)
      throws Exception {
    return SnapshotBundleLoader.load(
        snapshotState,
        state ->
            MithrilSnapshotVerification.verify(
                state, ancillaryVkey, verificationPolicy, pinnedNetwork));
  }

  static VerificationPolicy snapshotVerificationPolicy(
      boolean producerMode,
      long networkMagic,
      boolean insecureSnapshot,
      boolean allowInsecurePublicProducerSnapshot) {
    return snapshotVerificationPolicy(
        producerMode, networkMagic, insecureSnapshot, allowInsecurePublicProducerSnapshot, false);
  }

  static VerificationPolicy snapshotVerificationPolicy(
      boolean producerMode,
      long networkMagic,
      boolean insecureSnapshot,
      boolean allowInsecurePublicSnapshot,
      boolean enforcePublicFollowerRoots) {
    boolean protectedPublicSnapshot =
        NetworkTarget.isPublicCardanoMagic(networkMagic)
            && (producerMode || enforcePublicFollowerRoots);
    if (insecureSnapshot) {
      if (protectedPublicSnapshot && !allowInsecurePublicSnapshot) {
        throw new IllegalStateException(
            "--insecure-snapshot is not allowed for protected public-network snapshots without"
                + " BEAN_ALLOW_INSECURE_PUBLIC_PRODUCER_SNAPSHOT=1. This is a dev/test override"
                + " only; production must boot from verified Mithril snapshot artifacts.");
      }
      if (protectedPublicSnapshot) {
        LOG.log(
            System.Logger.Level.WARNING,
            "⚠ DEV/TEST OVERRIDE: protected public-network node will trust its snapshot"
                + " unverified"
                + " because --insecure-snapshot and"
                + " BEAN_ALLOW_INSECURE_PUBLIC_PRODUCER_SNAPSHOT=1 are both set.");
      }
      return VerificationPolicy.INSECURE_DEV_OVERRIDE;
    }
    return protectedPublicSnapshot ? VerificationPolicy.STRICT : VerificationPolicy.WARN_ONLY;
  }

  static String pinnedSnapshotNetwork(long networkMagic, boolean enforcePinnedRoots) {
    if (!enforcePinnedRoots) {
      return null;
    }
    if (networkMagic == 2L) {
      return "preview";
    }
    if (networkMagic == 1L) {
      return "preprod";
    }
    return networkMagic == 764824073L ? "mainnet" : null;
  }

  /** Decode the governance seed, returning {@code null} (and logging) if anything is off. */
  static SnapshotLedgerStateFactory.GovernanceSeed decodeGovernanceSeed(
      byte[] snapshotStateBytes,
      SnapshotNodeQueryState snapshotQueryState,
      String network,
      LedgerPoint basePoint) {
    return SnapshotLedgerStateFactory.decodeGovernanceSeed(
        snapshotStateBytes, snapshotQueryState.protocolParametersCbor(), network, basePoint);
  }

  /**
   * Print the live-metrics one-line summary every 10s on a virtual thread until shutdown (the
   * throttled live-performance view that augments the per-block follow log). Only started when
   * {@code --metrics-port} is set.
   */
  static void startSummaryLoop(LiveMetrics metrics, java.util.function.BooleanSupplier running) {
    Thread.ofVirtual()
        .name("perf-summary")
        // WS78: node-wide: an unhandled failure halts.
        .uncaughtExceptionHandler(NodeFatal.HANDLER)
        .start(
            () -> {
              while (running.getAsBoolean()) {
                try {
                  Thread.sleep(10_000);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return;
                }
                LiveMetrics.Snapshot s = metrics.snapshot();
                if (s.adoptedCount() > 0) {
                  LOG.log(System.Logger.Level.INFO, MetricsServer.summaryLine(s));
                }
              }
            });
  }

  /**
   * Our own pools' ids (hex Blake2b-224 of each cold verification key), to exclude from the
   * ledger-peer sample so we never dial our own registered relay (a tunnel self-loop). Mirrors the
   * producer's key-dir resolution: the {@code --pool-keys} dirs, or {@code wallet/<network>}
   * default. A key dir that fails to load is skipped (no exclusion for it) rather than aborting the
   * follow.
   */
  static java.util.Set<String> ownPoolIds(java.util.List<Path> poolKeysDirs, String network) {
    java.util.List<Path> keyDirs =
        poolKeysDirs.isEmpty() ? List.of(Path.of("wallet", network)) : poolKeysDirs;
    java.util.Set<String> ids = new java.util.HashSet<>();
    for (Path d : keyDirs) {
      try {
        ids.add(
            HexFormat.of().formatHex(Blake2b.hash224(PoolKeys.loadFrom(d).coldVerificationKey())));
      } catch (Exception classical) {
        // A PQ pool dir (pqnet/bursa keys) is not loadable by the classical loader — its
        // kes.skey is a CBOR array, so the byte-string read fails with "expected major type 2
        // but found major type 4" — but its pool id is still needed for self-exclusion. Read
        // just the cold key the PQ way (cold.vkey, else the opcert's trailing element).
        try {
          ids.add(HexFormat.of().formatHex(PqPoolKeys.poolIdFromDir(d)));
        } catch (Exception pq) {
          LOG.log(
              System.Logger.Level.WARNING,
              "⚠ could not load pool id from "
                  + d
                  + " for self-exclusion: "
                  + classical.getMessage()
                  + " (PQ fallback: "
                  + pq.getMessage()
                  + ")");
        }
      }
    }
    return ids;
  }

  // #167: `ledgerState` is a BlockSink (not a bare LedgerStateTracker) so FullNodeMain can pass the
  // EB-fold-wrapped tracker (EbFoldingBlockSink over the tracker) on a Leios net — the tracker's
  // EB-carried certs must count for σ, exactly like the UTxO sink's `utxoSink` slot. Off the Leios
  // path this is just the plain tracker.
  //
  // L-GOV: `governance` is a BlockSink for exactly the same reason, and it is the same slot in the
  // fan-out order as before — a certified EB's proposals, votes and DRep certificates are as
  // load-bearing for the served governance view as its stake certificates are for σ, and the
  // governance tracker had no route to them at all. Off the Leios path this too is just the plain
  // tracker.
  static BlockSink composeFollowSink(
      LiveUtxo utxo,
      BlockSink utxoSink,
      BlockSink governance,
      ProtocolVersionEnactor pvEnactor,
      GovernanceEnactor govEnactor,
      BlockSink ledgerState,
      Mempool mempool,
      RatifyMonitor ratifyMonitor,
      EbFoldingBlockSink.ClosureResolver ebClosure,
      java.util.function.Function<byte[], java.util.Optional<EbFoldingBlockSink.Announced>>
          parentAnnouncement) {
    return composeFollowSink(
        utxo,
        utxoSink,
        governance,
        pvEnactor,
        govEnactor,
        ledgerState,
        mempool,
        ratifyMonitor,
        ebClosure,
        parentAnnouncement,
        null);
  }

  /**
   * As above, recording each block's forfeited collateral into {@code collateralFees} (WS44). The
   * UTxO slot records every phase-2-invalid transaction's collateral balance against {@code utxo}
   * (the query view the UTxO sink publishes, i.e. the block's parent) before the block applies, and
   * records it after ({@link #recordingUtxoSlot}). The σ tracker further down the fan-out reads
   * that record for the same block. {@code null} records nothing; a σ tracker that then meets a
   * forfeited collateral quarantines instead of guessing.
   *
   * <p>This composite is also the boot replay's sink (serial and parallel, the TRUST replay) and
   * the deep re-anchor's re-derive sink, so they all record through the same wrapper.
   */
  static BlockSink composeFollowSink(
      LiveUtxo utxo,
      BlockSink utxoSink,
      BlockSink governance,
      ProtocolVersionEnactor pvEnactor,
      GovernanceEnactor govEnactor,
      BlockSink ledgerState,
      Mempool mempool,
      RatifyMonitor ratifyMonitor,
      EbFoldingBlockSink.ClosureResolver ebClosure,
      java.util.function.Function<byte[], java.util.Optional<EbFoldingBlockSink.Announced>>
          parentAnnouncement,
      com.zw3rk.bean.storage.CollateralFeeStore collateralFees) {
    return composeFollowSink(
        utxo,
        utxoSink,
        governance,
        pvEnactor,
        govEnactor,
        ledgerState,
        mempool,
        ratifyMonitor,
        ebClosure,
        parentAnnouncement,
        collateralFees,
        SyncTimers.OFF);
  }

  /**
   * As above, with each sink of the fan-out timed under {@code timers} (fast-sync plan W0, {@code
   * -Dcardano.bean.sync.timers}). The fan-out, its order and every sink in it are the same. Timers
   * that are on put a forwarding wrapper around each child and give the governance tracker a
   * receiver for the parts of its fold; {@link SyncTimers#OFF} adds neither, so the composite is
   * the one the overload above always built.
   */
  static BlockSink composeFollowSink(
      LiveUtxo utxo,
      BlockSink utxoSink,
      BlockSink governance,
      ProtocolVersionEnactor pvEnactor,
      GovernanceEnactor govEnactor,
      BlockSink ledgerState,
      Mempool mempool,
      RatifyMonitor ratifyMonitor,
      EbFoldingBlockSink.ClosureResolver ebClosure,
      java.util.function.Function<byte[], java.util.Optional<EbFoldingBlockSink.Announced>>
          parentAnnouncement,
      com.zw3rk.bean.storage.CollateralFeeStore collateralFees,
      SyncTimers timers) {
    return composeFollowSink(
        utxo,
        utxoSink,
        governance,
        pvEnactor,
        govEnactor,
        ledgerState,
        mempool,
        ratifyMonitor,
        ebClosure,
        parentAnnouncement,
        collateralFees,
        timers,
        null);
  }

  /**
   * As above, with the fold-l0 S3 {@link TipPublisher} as the last composite member. The publisher
   * is a passive observer (empty {@code appliedPoint}, no scopes, no batch work), so a null
   * publisher builds byte-for-byte the composite above; a live one publishes the volatile tip after
   * every apply and rollback. It stays last: every state sink must have committed before the record
   * is republished.
   */
  static BlockSink composeFollowSink(
      LiveUtxo utxo,
      BlockSink utxoSink,
      BlockSink governance,
      ProtocolVersionEnactor pvEnactor,
      GovernanceEnactor govEnactor,
      BlockSink ledgerState,
      Mempool mempool,
      RatifyMonitor ratifyMonitor,
      EbFoldingBlockSink.ClosureResolver ebClosure,
      java.util.function.Function<byte[], java.util.Optional<EbFoldingBlockSink.Announced>>
          parentAnnouncement,
      com.zw3rk.bean.storage.CollateralFeeStore collateralFees,
      SyncTimers timers,
      TipPublisher tipPublisher) {
    if (utxo == null) {
      return null; // persist-only: no stateful sink
    }
    java.util.List<BlockSink> sinks = new java.util.ArrayList<>();
    // ADR-0023 L2.3 A1: the UTxO sink slot now holds the MultiForkUtxoSink (which publishes the
    // selected fork to `utxo` via adoptHandle), not `utxo` itself — so the volatile UTxO window is
    // driven through the multi-fork ledger. Falls back to `utxo` for the non-SnapshotUtxoLsm paths.
    BlockSink utxoSlot = utxoSink != null ? utxoSink : utxo;
    if (collateralFees != null) {
      utxoSlot = recordingUtxoSlot(utxoSlot, utxo, collateralFees);
    }
    sinks.add(timers.timed(SyncTimers.Phase.UTXO, utxoSlot));
    if (governance != null) {
      // Freeze the pulser at this block's epoch tick, while this sink folds the block. The monitor
      // itself stays last. The tracker folds an Endorser Block closure in its parent's epoch,
      // before the tick, with or without a monitor (WS94, WS95).
      // The wrapper goes around PreFoldGovernanceSink, which must see the tracker's own class.
      sinks.add(
          timers.timed(
              SyncTimers.Phase.GOVERNANCE, new PreFoldGovernanceSink(ratifyMonitor, governance)));
      GovernanceTracker foldTracker = PreFoldGovernanceSink.trackerOf(governance);
      if (timers.enabled() && foldTracker != null) {
        foldTracker.setFoldTimer(timers.governanceFold());
      }
    }
    if (govEnactor != null) {
      sinks.add(timers.timed(SyncTimers.Phase.GOV_ENACT, govEnactor));
    }
    if (pvEnactor != null) {
      sinks.add(timers.timed(SyncTimers.Phase.PV_ENACT, pvEnactor));
    }
    if (ledgerState != null) {
      sinks.add(timers.timed(SyncTimers.Phase.SIGMA, ledgerState));
    }
    // Keep the shared mempool consistent with adopted blocks (drop confirmed/now-invalid txs).
    // Ordered AFTER both the UTxO sink and the ledger-state tracker, because revalidation reads
    // both: this block's spends decide which held inputs still resolve, and the block's reward and
    // registration changes decide which held withdrawals still drain their accounts (#204). Pruning
    // between them revalidates against a half-applied block — post-UTxO but pre-account — so a
    // withdrawal invalidated by this very block is judged against the previous block's balances and
    // retained. The same argument holds in reverse for a rollback, where the tracker must have
    // restored the balances before the mempool decides what to re-admit.
    //
    // NOTE on #204's actual cause, so this ordering is not mistaken for the fix: the mainnet
    // incident was a transaction admitted ~17s before the epoch 648 boundary, correctly draining
    // its reward account AT THAT MOMENT. The epoch-boundary reward credit then changed the balance,
    // and the transaction stayed held for ~14h15m and was eventually forged into block 13782439,
    // which every stock node rejected. What was missing was the drain rule and its unconditional
    // re-check on revalidation — not sink ordering. This ordering, and the forge readiness gate,
    // are secondary hardening against the same class reaching the forge by a different route.
    if (mempool != null) {
      // P1: reconcile the mempool off the block-adoption critical path (single FIFO worker inside
      // the sink; the forge's exact-tip readiness gate still only builds on a reconciled tip).
      MempoolPruneBlockSink prune =
          new MempoolPruneBlockSink(mempool, ebClosure, parentAnnouncement);
      if (MempoolPruneBlockSink.asyncEnabledByDefault()) {
        prune.setAsync(true);
      }
      sinks.add(timers.timed(SyncTimers.Phase.MEMPOOL, prune));
    }
    // HE-B1: the recurring-RATIFY monitor LAST — its applyBlock reads the folded governance state.
    // The pulser freeze is NOT taken here. PreFoldGovernanceSink snapshots governance before the
    // fold, and the stake comes from the ledger mark (the UTxO sink has already applied the block).
    // Monitor-only (logs candidate enacted pparams; never applies), so its position cannot affect
    // adoption.
    //
    // CN18: the enacted major no longer arrives one block late. RatifyMonitor's pre-block capture
    // hands the boundary's decided parameters to governance at the epoch tick (Epoch.hs:367-374
    // runs
    // HARDFORK before the block's body), and σ takes the same major inside the crossing block's
    // frame (GovernanceTracker#tickMajorFor). GovernanceBoot's ratify sink calls setProtocolMajor
    // again with the same value. A boundary with no frozen pulser still adopts after the block;
    // there
    // a DRep certificate in that first PV10 block (vote re-delegation, reg_drep, unreg_drep,
    // update_drep, or a stake-and-vote delegation) folds at the pre-boundary major. Dormant on
    // preview, preprod, and mainnet. Koios block_tx_info on 2026-09-29: the first block of the
    // first epoch whose epoch_params.protocol_major is 10, with the previous epoch at 9, has an
    // empty certificates array, so there is no Koios cert type string.
    // preview epoch 743 hash 3c4ffb12c723eea6fe3535816e28fb38a21ef402b03ddc5f7396d4bb0a111ee4
    //   height 2645981 abs_slot 64195215 tx_count 2
    // preprod epoch 181 hash 6474bfe0f8b66e5d12e9cc6d37c2ebfc8718146eb51b250448a652ce2e03fee7
    //   height 2912264 abs_slot 76550443 tx_count 7
    // mainnet epoch 537 hash d107fce1d682c3ac3cc9ad5b5acdbcfb4130098c1a7edb0cba95ec259bc622b9
    //   height 11416646 abs_slot 146620809 tx_count 56
    if (ratifyMonitor != null) {
      sinks.add(timers.timed(SyncTimers.Phase.RATIFY, ratifyMonitor));
    }
    // S3 (fold-l0 R3): the volatile-tip publisher LAST — after every state sink committed, and
    // after the RATIFY monitor. Timed like every other member (a header history lookup plus a
    // journal walk per publish); null-safe, so every existing caller that passes no publisher
    // gets the exact composite above.
    if (tipPublisher != null) {
      sinks.add(timers.timed(SyncTimers.Phase.TIP_PUBLISH, tipPublisher));
    }
    return sinks.size() == 1 ? sinks.get(0) : new CompositeBlockSink(sinks);
  }

  /**
   * The UTxO slot that records forfeited collateral for the σ fold.
   *
   * <p>A certified closure is applied by {@link EbFoldingBlockSink} to its delegate, at the
   * certifying ranking block. A CertRB body is empty, so a recorder wrapped around the folder
   * prices nothing and σ quarantines. The recorder therefore sits inside the folder. A raw sink,
   * the non-Leios and WS44 shape, is still wrapped on the outside. A second call on the same folder
   * is a no-op, so the live follow and the settled-replay wrap share one recorder and a plain
   * invalid ranking block is not recorded twice. {@code SnapshotBoot}'s from-genesis backfill
   * already puts the folder outside a recorder and does not use this helper.
   */
  static BlockSink recordingUtxoSlot(
      BlockSink utxoSink, LiveUtxo utxo, com.zw3rk.bean.storage.CollateralFeeStore store) {
    if (utxoSink == null || store == null) {
      return utxoSink;
    }
    if (utxoSink instanceof CollateralFeeRecorder) {
      return utxoSink;
    }
    if (utxoSink instanceof EbFoldingBlockSink folder) {
      if (folder.delegate() instanceof CollateralFeeRecorder) {
        return folder;
      }
      folder.interposeDelegate(
          new CollateralFeeRecorder(folder.delegate(), CollateralFeeRecorder.of(utxo), store));
      return folder;
    }
    return new CollateralFeeRecorder(utxoSink, CollateralFeeRecorder.of(utxo), store);
  }

  /**
   * Build + seed the live ledger-state tracker (plan 1b/1c) from the bootstrap snapshot, or {@code
   * null} when there is no snapshot or the network is outside the Preview/Preprod gate (a linear
   * epoch schedule with f = 1/20). Seeds the mark/set/go snapshots + per-pool VRF keys (the
   * per-epoch distribution), the pots, reward params, pool parameters, previous-epoch block counts
   * and reward balances, and the incremental stake from the snapshot UTxO (a one-time O(n) scan).
   * Defensive: a seeding failure logs and returns {@code null} rather than stalling startup.
   */
  // Package-private (not private) so the σ-drift replay harness (BeanSigmaDriftReplayIT) seeds a
  // tracker byte-for-byte as production does, then replays real blocks through it.
}
