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

import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.EbTxStore;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import com.zw3rk.bean.storage.Pruner;
import com.zw3rk.bean.storage.RetentionPolicy;
import com.zw3rk.bean.storage.SealPolicy;
import java.time.Duration;
import java.util.OptionalLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Wires the {@code --history-retention} CLI flag to the storage {@link Pruner} (ADR-0020). Shared
 * by the durable-DB entry points ({@link Main}, {@link FullNodeMain}) so the flag and its defaults
 * are defined once. The ephemeral {@code ForgeServeMain} runs over a temp DB it deletes on
 * shutdown, so it does not prune.
 */
public final class HistoryRetention {

  private static final System.Logger LOG =
      System.getLogger(HistoryRetention.class.getName());

  private HistoryRetention() {}

  /**
   * Cadence between prune ticks. Pruning is idempotent and off the settle hot path, and unlinking a
   * segment is O(1), so a slow timer keeps the store bounded without any hot-path coupling.
   */
  private static final Duration PRUNE_INTERVAL = Duration.ofMinutes(5);

  /**
   * Resolve the {@code --history-retention} spec for {@code target} (epoch/slot lengths come from
   * the network). A {@code null} spec (flag omitted) is archival — the default — so existing nodes
   * are unchanged. Throws {@link IllegalArgumentException} for a malformed spec (fail fast at
   * startup).
   */
  public static RetentionPolicy policy(String spec, NetworkTarget target) {
    return policy(spec, target, OptionalLong.empty());
  }

  /**
   * As {@link #policy(String, NetworkTarget)}, with the loaded Shelley genesis' {@code
   * epochLength} when there is one. Upstream reads the epoch length from the genesis everywhere; the
   * per-magic table in {@link NetworkTarget#epochLengthSlots} is only the no-genesis fallback (ZD104
   * follow-up).
   */
  public static RetentionPolicy policy(
      String spec, NetworkTarget target, OptionalLong genesisEpochLength) {
    return spec == null
        ? RetentionPolicy.none()
        : RetentionPolicy.parse(
            spec, epochLengthSlots(target, genesisEpochLength), target.slotLength());
  }

  /** The genesis' positive {@code epochLength}, else the target's table entry. */
  static long epochLengthSlots(NetworkTarget target, OptionalLong genesisEpochLength) {
    return genesisEpochLength.isPresent() && genesisEpochLength.getAsLong() > 0
        ? genesisEpochLength.getAsLong()
        : target.epochLengthSlots();
  }

  /**
   * Resolve the {@code --immutable-chunk} spec for {@code target} (epoch length from the network).
   * A {@code null} spec is the default — a 512 MB byte budget that also breaks at the epoch
   * boundary, so segments are size-bounded and epoch-aligned regardless of whether pruning is
   * enabled. Throws {@link IllegalArgumentException} for a malformed spec (fail fast at startup).
   */
  public static SealPolicy sealPolicy(String spec, NetworkTarget target) {
    return sealPolicy(spec, target, OptionalLong.empty());
  }

  /** As {@link #sealPolicy(String, NetworkTarget)}, preferring the genesis {@code epochLength}. */
  public static SealPolicy sealPolicy(
      String spec, NetworkTarget target, OptionalLong genesisEpochLength) {
    long epochLength = epochLengthSlots(target, genesisEpochLength);
    return spec == null
        ? SealPolicy.defaultPolicy(epochLength)
        : SealPolicy.parse(spec, epochLength);
  }

  /**
   * Start the background pruner over {@code chainDb} when {@code policy} is non-archival, returning
   * the pruner thread (or {@code null} when archival, so nothing runs). The frontier is our settled
   * tip slot; the prune action is {@link ChainDb#pruneBelow}, which unlinks whole segments below
   * the horizon. No checkpoint floor (follow-only). {@code running} is flipped false by the
   * caller's shutdown hook to stop the loop.
   */
  public static Thread startPruner(
      RetentionPolicy policy, ChainDb chainDb, BooleanSupplier running) {
    return startPruner(policy, chainDb, () -> Long.MAX_VALUE, running);
  }

  /**
   * As {@link #startPruner(RetentionPolicy, ChainDb, BooleanSupplier)} but with a checkpoint floor:
   * {@code safeCheckpointSlot} is the slot of the latest durable ledger checkpoint, below which
   * (not at/above) pruning is allowed — so a restart's resume point is always retained. The
   * follow-only path passes {@code () -> Long.MAX_VALUE}; the full node passes its UTxO-overlay
   * checkpoint slot.
   */
  public static Thread startPruner(
      RetentionPolicy policy,
      ChainDb chainDb,
      LongSupplier safeCheckpointSlot,
      BooleanSupplier running) {
    return startPruner(policy, chainDb, null, safeCheckpointSlot, running);
  }

  /**
   * As {@link #startPruner(RetentionPolicy, ChainDb, LongSupplier, BooleanSupplier)} but also pruning
   * the Leios EB transaction sidecar on the same horizon.
   *
   * <p>{@code ebTxStore} is {@code null} off a Leios network. Under a non-archival policy this drops
   * EB history — certified and uncertified — below the same horizon as the blocks, keeping the
   * sidecar aligned with the settled chain it annotates. Under the archival default this starts
   * nothing; the sidecar is then bounded by {@link #startEbTxCollector}, which runs under every
   * policy.
   */
  public static Thread startPruner(
      RetentionPolicy policy,
      ChainDb chainDb,
      EbTxStore ebTxStore,
      LongSupplier safeCheckpointSlot,
      BooleanSupplier running) {
    if (policy.archival()) {
      LOG.log(
          System.Logger.Level.INFO,
          "📦 history retention: archival (keeping the full settled chain)");
      return null;
    }
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "📦 history retention: keep ~%d slots; pruning settled blocks%s below the horizon",
            policy.windowSlots().getAsLong(), ebTxStore == null ? "" : " and EB transactions"));
    Pruner pruner =
        new Pruner(
            policy,
            prunerFrontier(chainDb),
            horizon ->
                chainDb.pruneBelow(horizon)
                    + (ebTxStore == null ? 0L : ebTxStore.pruneBelow(horizon)),
            safeCheckpointSlot,
            PRUNE_INTERVAL);
    return pruner.start(running, NodeFatal.HANDLER); // WS78: node-wide
  }

  /**
   * The warning for a retention window that cannot take effect, or empty when it can. A node with
   * no snapshot replays its CertState and GovernanceState from block 0 at every boot (STO25-1), so
   * its prune floor is pinned at slot 0 and the pruner never removes a block. Without this warning
   * the node logged "pruning settled blocks below the horizon" and the store grew without bound.
   * Package-visible for tests.
   */
  static java.util.Optional<String> inertRetentionWarning(
      RetentionPolicy policy, boolean replaysFromGenesis) {
    if (policy.archival() || !replaysFromGenesis) {
      return java.util.Optional.empty();
    }
    return java.util.Optional.of(
        "⚠ history retention: --history-retention has no effect on a node started without"
            + " --snapshot. Every boot replays the chain from block 0, so no settled block is"
            + " pruned and the block store keeps the whole chain. Start from a Mithril snapshot to"
            + " bound the store.");
  }

  /** The ledger-checkpoint switch ({@code LedgerCheckpointResume.mode}). */
  static final String LEDGER_CHECKPOINT = "cardano.bean.ledger.checkpoint";

  /** Its TRUST promotion. */
  static final String LEDGER_CHECKPOINT_TRUST = "cardano.bean.ledger.checkpoint.trust";

  /**
   * Owner decision 2026-11-22: a pruning node needs TRUST ledger checkpoints (without them every
   * restart folds from the snapshot and nothing above it can be pruned, RT3), so a non-archival
   * {@code --history-retention} turns both properties on, unless the operator set either one.
   * Returns the boot log line, or empty when nothing was changed (archival, or set explicitly).
   * Call before the storage stage reads {@code LedgerCheckpointResume.mode()}.
   */
  static java.util.Optional<String> implyLedgerCheckpoints(String retentionSpec) {
    if (archivalSpec(retentionSpec)) {
      return java.util.Optional.empty();
    }
    String on = System.getProperty(LEDGER_CHECKPOINT);
    String trust = System.getProperty(LEDGER_CHECKPOINT_TRUST);
    if (on == null && Boolean.parseBoolean(trust)) {
      // The operator asked for TRUST without the switch it needs: turn the switch on.
      System.setProperty(LEDGER_CHECKPOINT, "true");
      return java.util.Optional.of(
          String.format(
              "📦 history retention: -D%s=true needs -D%s=true; turning it on",
              LEDGER_CHECKPOINT_TRUST, LEDGER_CHECKPOINT));
    }
    if (on != null || trust != null) {
      return java.util.Optional.of(
          String.format(
              "📦 history retention: keeping the operator's ledger-checkpoint settings (-D%s=%s"
                  + " -D%s=%s)",
              LEDGER_CHECKPOINT, on, LEDGER_CHECKPOINT_TRUST, trust));
    }
    System.setProperty(LEDGER_CHECKPOINT, "true");
    System.setProperty(LEDGER_CHECKPOINT_TRUST, "true");
    return java.util.Optional.of(
        String.format(
            "📦 history retention: turning on TRUST ledger checkpoints (-D%s=true -D%s=true), so a"
                + " restart resumes at the settled ledger checkpoint and the store can be pruned",
            LEDGER_CHECKPOINT, LEDGER_CHECKPOINT_TRUST));
  }

  /** Whether {@code spec} keeps the whole chain: omitted, {@code none}, {@code off} or {@code 0}. */
  static boolean archivalSpec(String spec) {
    if (spec == null) {
      return true;
    }
    String s = spec.trim().toLowerCase(java.util.Locale.ROOT);
    return s.equals("none") || s.equals("off") || s.equals("0");
  }

  /** {@link #implyLedgerCheckpoints}, logged at INFO. */
  static void implyAndLogLedgerCheckpoints(String retentionSpec) {
    implyLedgerCheckpoints(retentionSpec).ifPresent(l -> LOG.log(System.Logger.Level.INFO, l));
  }

  /**
   * RT3: the warning for a snapshot node whose every restart folds the ledger from the snapshot
   * (TRUST ledger checkpoints off), so no block above the snapshot can be pruned; empty otherwise.
   * Package-visible for tests.
   */
  static java.util.Optional<String> snapshotBoundWarning(
      RetentionPolicy policy, boolean snapshotTracker, boolean trustCheckpoints) {
    if (policy.archival() || !snapshotTracker || trustCheckpoints) {
      return java.util.Optional.empty();
    }
    return java.util.Optional.of(
        "⚠ history retention: every restart folds the ledger from the snapshot, so no block above"
            + " the snapshot is pruned and the block store grows with uptime. Run with"
            + " -Dcardano.bean.ledger.checkpoint=true -Dcardano.bean.ledger.checkpoint.trust=true"
            + " so a restart resumes at the settled ledger checkpoint and the window applies.");
  }

  /** Logs {@link #snapshotBoundWarning} at WARNING when it applies. */
  static void warnIfSnapshotBound(
      RetentionPolicy policy, boolean snapshotTracker, boolean trustCheckpoints) {
    snapshotBoundWarning(policy, snapshotTracker, trustCheckpoints)
        .ifPresent(w -> LOG.log(System.Logger.Level.WARNING, w));
  }

  /** Logs {@link #inertRetentionWarning} at WARNING when it applies. */
  static void warnIfInert(RetentionPolicy policy, boolean replaysFromGenesis) {
    inertRetentionWarning(policy, replaysFromGenesis)
        .ifPresent(w -> LOG.log(System.Logger.Level.WARNING, w));
  }

  /**
   * The pruner's frontier: our settled tip slot (ZD57), as documented on {@link #startPruner}. The
   * volatile tip runs up to {@code k} slots ahead of it, so keying the horizon on it retained
   * less settled history than the configured window.
   */
  static LongSupplier prunerFrontier(ChainDb chainDb) {
    return () -> chainDb.settledTip().map(StoredBlock::slotNo).orElse(0L);
  }

  /**
   * Start the uncertified-EB collector for the Leios EB transaction sidecar (S-EBTX-GROW), under
   * every retention policy including the archival default. Returns the collector thread.
   *
   * <p><b>The bound, and why it matches upstream.</b> The sidecar persists the closure of every EB
   * the node observes, and most never get certified. The Haskell node splits its LeiosDb the same
   * way this does: a volatile partition that its ChainDB GC evicts by slot once an EB is older than
   * the immutable tip and no cert-RB pinned it, and an immutable partition that keeps the closure
   * of every EB an immutable cert-RB certifies, for ledger replay, and grows with the chain
   * (ouroboros-consensus#2261, {@code leiosDbGarbageCollect} / {@code leiosDbPromoteToImmutable}).
   * So an archival node keeps certified closures as long as it keeps the blocks, and nothing else.
   *
   * <p><b>Frontier.</b> A record is collected when its announce slot is below {@code min(settled
   * tip slot, fold frontier)} and the fold never asked for it as a certified closure. Below that
   * frontier, an announcing block on our chain has its successor — the only block that can
   * certify it — at or below a block the fold has already applied, so its certification (if any)
   * was already seen. {@code foldFrontierSlot} is the UTxO overlay's current point: on a restart
   * the follow resumes from the EARLIER of the chain tip and that point, and everything above it
   * is still to be re-folded, so nothing above it is collected.
   */
  public static Thread startEbTxCollector(
      EbTxStore ebTxStore, ChainDb chainDb, LongSupplier foldFrontierSlot, BooleanSupplier running) {
    LongSupplier settledSlot = () -> chainDb.settledTip().map(StoredBlock::slotNo).orElse(0L);
    java.util.concurrent.atomic.AtomicBoolean announcedWaiting =
        new java.util.concurrent.atomic.AtomicBoolean();
    Thread t =
        Thread.ofVirtual()
            .name("eb-tx-collector")
            // WS78: node-wide: a RuntimeException in a tick is logged and the loop continues;
            // anything else halts.
            .uncaughtExceptionHandler(NodeFatal.HANDLER)
            .unstarted(
                () -> {
                  while (running.getAsBoolean()) {
                    try {
                      collectUncertifiedEbTxs(
                          ebTxStore, settledSlot, foldFrontierSlot, announcedWaiting);
                    } catch (RuntimeException e) {
                      LOG.log(
                          System.Logger.Level.WARNING,
                          "eb-tx-collector tick failed (continuing): " + e);
                    }
                    try {
                      Thread.sleep(PRUNE_INTERVAL);
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                      return;
                    }
                  }
                });
    t.start();
    return t;
  }

  /**
   * One collector tick: drop the sidecar's uncertified EBs below {@code min(settledSlot,
   * foldFrontierSlot)}, returning how many were removed. A no-op, logged once, until the store's
   * certified set is complete (the boot re-fold rebuilds it; a node that never runs one keeps every
   * observed EB, as before). Package-visible for tests.
   */
  static long collectUncertifiedEbTxs(
      EbTxStore ebTxStore,
      LongSupplier settledSlot,
      LongSupplier foldFrontierSlot,
      java.util.concurrent.atomic.AtomicBoolean announcedWaiting) {
    if (!ebTxStore.certifiedSetComplete()) {
      if (announcedWaiting.compareAndSet(false, true)) {
        LOG.log(
            System.Logger.Level.INFO,
            "📦 eb-txs: uncertified-EB collection waits for the from-genesis re-fold to rebuild the"
                + " certified set; until then every observed EB is kept");
      }
      return 0;
    }
    long frontier = Math.min(settledSlot.getAsLong(), foldFrontierSlot.getAsLong());
    long removed = ebTxStore.pruneUncertifiedBelow(frontier);
    if (removed > 0) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🧹 eb-txs: collected %d uncertified EB record(s) below slot %d", removed, frontier));
    }
    return removed;
  }
}
