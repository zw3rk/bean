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
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.MithrilSnapshotVerification.VerificationPolicy;
import com.zw3rk.bean.node.forge.PoolKeys;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import com.zw3rk.bean.node.perf.LiveMetrics;
import com.zw3rk.bean.node.perf.MetricsServer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Bootstrap + setup helpers for {@link FullNodeMain}: load the snapshot bundle, decode the
 * governance seed, compose the follow sink, list our own pool ids, and run the summary loop.
 * Extracted to keep the composition root small (tech-debt #64).
 */
final class NodeBootstrap {
  private NodeBootstrap() {}

  record SnapshotBundle(byte[] stateBytes, Point point, Path tablesFile, LedgerPoint basePoint) {}

  /**
   * Back-compatible snapshot load helper: {@code insecureSnapshot} maps to a dev/test override,
   * otherwise missing trust artifacts warn. Public producer startup uses the policy overload below.
   */
  static SnapshotBundle loadSnapshotBundle(
      Path snapshotState, Path ancillaryVkey, boolean insecureSnapshot) throws Exception {
    return loadSnapshotBundle(
        snapshotState,
        ancillaryVkey,
        insecureSnapshot ? VerificationPolicy.INSECURE_DEV_OVERRIDE : VerificationPolicy.WARN_ONLY);
  }

  static SnapshotBundle loadSnapshotBundle(
      Path snapshotState, Path ancillaryVkey, VerificationPolicy verificationPolicy)
      throws Exception {
    // Verify according to the already-resolved trust policy and load the Conway snapshot named by
    // snapshotState: ledger-state bytes, chain point, and sibling UTxO-HD tables path. Returns an
    // all-null bundle when no snapshot was given.
    // A snapshot may be given as its directory (containing state + tables) or the state file. Load
    // the ledger state (for real pparams over N2C) and its chain point — the place to start
    // following so we catch up from the snapshot, not from genesis.
    byte[] snapshotStateBytes = null;
    Point snapshotPoint = null;
    Path tablesFile = null;
    LedgerPoint basePoint = null;
    if (snapshotState != null) {
      // ADR-0013 track 1: verify the Mithril ancillary signature over the ledger-state files we are
      // about to load — fail closed — unless explicitly told the snapshot is untrusted.
      MithrilSnapshotVerification.verify(snapshotState, ancillaryVkey, verificationPolicy);
      boolean dir = Files.isDirectory(snapshotState);
      Path stateFile = dir ? snapshotState.resolve("state") : snapshotState;
      snapshotStateBytes = Files.readAllBytes(stateFile);
      // The UTxO table sits beside the state file (UTxO-HD `tables`) — serve query utxo from it.
      Path siblingTables =
          (dir ? snapshotState : snapshotState.getParent()) == null
              ? null
              : (dir ? snapshotState : snapshotState.getParent()).resolve("tables");
      if (siblingTables != null
          && (Files.isRegularFile(siblingTables) || Files.isDirectory(siblingTables))) {
        tablesFile = siblingTables;
      }
      basePoint = SnapshotLoader.loadChainPoint(snapshotStateBytes);
      if (basePoint != null) {
        snapshotPoint = Point.at(basePoint.slot(), basePoint.hash());
      }
    }
    return new SnapshotBundle(snapshotStateBytes, snapshotPoint, tablesFile, basePoint);
  }

  static VerificationPolicy snapshotVerificationPolicy(
      boolean producerMode,
      long networkMagic,
      boolean insecureSnapshot,
      boolean allowInsecurePublicProducerSnapshot) {
    boolean publicProducer = producerMode && NetworkTarget.isPublicCardanoMagic(networkMagic);
    if (insecureSnapshot) {
      if (publicProducer && !allowInsecurePublicProducerSnapshot) {
        throw new IllegalStateException(
            "--insecure-snapshot is not allowed for public-network producers without"
                + " BEAN_ALLOW_INSECURE_PUBLIC_PRODUCER_SNAPSHOT=1. This is a dev/test override"
                + " only; production must boot from verified Mithril snapshot artifacts.");
      }
      if (publicProducer) {
        System.err.println(
            "⚠ DEV/TEST OVERRIDE: public-network producer will trust its snapshot unverified"
                + " because --insecure-snapshot and"
                + " BEAN_ALLOW_INSECURE_PUBLIC_PRODUCER_SNAPSHOT=1 are both set.");
      }
      return VerificationPolicy.INSECURE_DEV_OVERRIDE;
    }
    return publicProducer ? VerificationPolicy.STRICT : VerificationPolicy.WARN_ONLY;
  }

  record GovernanceSeed(
      SnapshotGovState seed,
      Map<Credential, Optional<Credential>> committeeHotAuthorizations,
      EpochSchedule epochs,
      long bootstrapEpoch,
      long committeeMinSize) {}

  /** Decode the governance seed, returning {@code null} (and logging) if anything is off. */
  static GovernanceSeed decodeGovernanceSeed(
      byte[] snapshotStateBytes,
      SnapshotNodeQueryState snapshotQueryState,
      String network,
      LedgerPoint basePoint) {
    try {
      SnapshotGovState seed =
          SnapshotGovStateLoader.decode(SnapshotLoader.rawConwayGovState(snapshotStateBytes));
      Map<Credential, Optional<Credential>> committeeHotAuthorizations =
          SnapshotGovStateLoader.decodeCommitteeAuthorizations(
              SnapshotLoader.rawVState(snapshotStateBytes));
      long bootstrapEpoch = SnapshotLoader.loadEpoch(snapshotStateBytes);
      long committeeMinSize =
          SnapshotLoader.loadCommitteeMinSize(snapshotQueryState.protocolParametersCbor());
      EpochSchedule epochs = EpochSchedule.forNetwork(network);
      // Self-check the slot→epoch arithmetic against the snapshot; only engage if it matches.
      if (basePoint == null || !epochs.agreesWith(basePoint.slot(), bootstrapEpoch)) {
        System.err.printf(
            "governance enactment disabled: epoch schedule for %s does not match the snapshot"
                + " (slot %s -> epoch %d, expected %d)%n",
            network,
            basePoint == null ? "?" : basePoint.slot(),
            basePoint == null ? -1 : epochs.epochOf(basePoint.slot()),
            bootstrapEpoch);
        return null;
      }
      return new GovernanceSeed(
          seed, committeeHotAuthorizations, epochs, bootstrapEpoch, committeeMinSize);
    } catch (RuntimeException e) {
      System.err.println("governance enactment disabled: failed to decode the snapshot seed: " + e);
      return null;
    }
  }

  /**
   * Print the live-metrics one-line summary every 10s on a virtual thread until shutdown (the
   * throttled live-performance view that augments the per-block follow log). Only started when
   * {@code --metrics-port} is set.
   */
  static void startSummaryLoop(LiveMetrics metrics, java.util.function.BooleanSupplier running) {
    Thread.ofVirtual()
        .name("perf-summary")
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
                  System.out.println(MetricsServer.summaryLine(s));
                }
              }
            });
  }

  /**
   * Compose the {@link BlockSink} the follow loop feeds: the live UTxO ({@code LiveUtxo}), the
   * mmap-backed LedgerDb (when present), the governance tracker (increment 6a), the
   * protocol-version enactor (step 3), and the epoch-boundary governance enactor (the trigger).
   * Returns {@code null} in the M1 persist-only mode (no snapshot UTxO), preserving the prior
   * behaviour.
   *
   * <p>Sink order matters: the governance tracker folds a block's votes <em>before</em> the enactor
   * runs at a boundary, and the enactor's full enactment precedes the protocol-version enactor's
   * redundant version bump (both idempotent on the protocol-version field).
   */
  /**
   * Start the G7 block producer(s) (--producer): one per {@code poolKeysDirs} entry (default a
   * single {@code wallet/<network>}). Each loads its own pool keys, wires its own live σ from the
   * ledger-state tracker (by its pool id), and forges on the <b>shared</b> ChainDb with the
   * <b>shared</b> live η maintained across epochs. Multi-pool is safe on one ChainDb: {@link
   * ChainDb#addBlock} is synchronized and links on the tip, so if two pools lead the same slot only
   * one append wins and the other's forge returns empty ("tip moved under us"). Each block's body
   * is drawn from the shared mempool (a tx submitted over N2C/N2N is forged into the next bean
   * block, then drained so it is not re-forged). Defensive: any one pool's setup failure disables
   * only that pool, never the others nor the node.
   *
   * <p><b>G3 enforce-prep (validate-before-forge).</b> Before each slot, the producer consults the
   * header monitor: if bean's Praos header validation rejected the current ChainDb tip, the
   * producer either logs an advisory and forges anyway (monitor — the default, so a still-imperfect
   * validator cannot stall production) or, when {@code enforce} is set, refuses to build on that
   * tip. The hard skip is gated on {@code enforce} (== --enforce-validation) precisely because a
   * false divergence would otherwise waste a legitimate leader slot — flip it only after a
   * divergence-clean soak.
   */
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
      } catch (Exception e) {
        System.err.println(
            "⚠ could not load pool id from " + d + " for self-exclusion: " + e.getMessage());
      }
    }
    return ids;
  }

  // #167: `ledgerState` is a BlockSink (not a bare LedgerStateTracker) so FullNodeMain can pass the
  // EB-fold-wrapped tracker (EbFoldingBlockSink over the tracker) on a Leios net — the tracker's
  // EB-carried certs must count for σ, exactly like the UTxO sink's `utxoSink` slot. Off the Leios
  // path this is just the plain tracker.
  static BlockSink composeFollowSink(
      LiveUtxo utxo,
      BlockSink utxoSink,
      GovernanceTracker governance,
      ProtocolVersionEnactor pvEnactor,
      GovernanceEnactor govEnactor,
      BlockSink ledgerState,
      Mempool mempool,
      RatifyMonitor ratifyMonitor,
      java.util.function.LongFunction<java.util.Optional<java.util.List<byte[]>>> ebTxsForSlot,
      java.util.function.Function<byte[], java.util.Optional<Long>> parentAnnounceSlot) {
    if (utxo == null) {
      return null; // persist-only: no stateful sink
    }
    java.util.List<BlockSink> sinks = new java.util.ArrayList<>();
    // ADR-0023 L2.3 A1: the UTxO sink slot now holds the MultiForkUtxoSink (which publishes the
    // selected fork to `utxo` via adoptHandle), not `utxo` itself — so the volatile UTxO window is
    // driven through the multi-fork ledger. Falls back to `utxo` for the non-SnapshotUtxoLsm paths.
    sinks.add(utxoSink != null ? utxoSink : utxo);
    // Keep the shared mempool consistent with adopted blocks (drop confirmed/now-invalid txs).
    // Ordered right after the UTxO sink so its revalidate sees this block's spends — without it the
    // mempool accumulates already-on-chain txs and the forge produces invalid (orphaned) blocks.
    if (mempool != null) {
      sinks.add(new MempoolPruneBlockSink(mempool, ebTxsForSlot, parentAnnounceSlot));
    }
    if (governance != null) {
      sinks.add(governance);
    }
    if (govEnactor != null) {
      sinks.add(govEnactor);
    }
    if (pvEnactor != null) {
      sinks.add(pvEnactor);
    }
    if (ledgerState != null) {
      sinks.add(ledgerState);
    }
    // HE-B1: the recurring-RATIFY monitor LAST — it reads the live governance/ledger state the
    // sinks above advance, so ordering it after them gives it this block's folded state. Monitor-
    // only (logs candidate enacted pparams; never applies), so its position cannot affect adoption.
    if (ratifyMonitor != null) {
      sinks.add(ratifyMonitor);
    }
    return sinks.size() == 1 ? sinks.get(0) : new CompositeBlockSink(sinks);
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
