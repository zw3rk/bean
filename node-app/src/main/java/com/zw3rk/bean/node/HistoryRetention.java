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

import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.EbTxStore;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import com.zw3rk.bean.storage.Pruner;
import com.zw3rk.bean.storage.RetentionPolicy;
import com.zw3rk.bean.storage.SealPolicy;
import java.time.Duration;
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
    return spec == null
        ? RetentionPolicy.none()
        : RetentionPolicy.parse(spec, target.epochLengthSlots(), target.slotLength());
  }

  /**
   * Resolve the {@code --immutable-chunk} spec for {@code target} (epoch length from the network).
   * A {@code null} spec is the default — a 512 MB byte budget that also breaks at the epoch
   * boundary, so segments are size-bounded and epoch-aligned regardless of whether pruning is
   * enabled. Throws {@link IllegalArgumentException} for a malformed spec (fail fast at startup).
   */
  public static SealPolicy sealPolicy(String spec, NetworkTarget target) {
    return spec == null
        ? SealPolicy.defaultPolicy(target.epochLengthSlots())
        : SealPolicy.parse(spec, target.epochLengthSlots());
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
   * <p>{@code ebTxStore} is {@code null} off a Leios network. When present it is append-only and its
   * in-memory {@code (slot, ebHash) -> offset} index grows one entry per record for the process
   * lifetime, so without this it is the one store that never sheds history while {@link ChainDb} does
   * — disk and heap climb monotonically on a long-running Leios node. Driving both from one horizon
   * keeps the sidecar aligned with the settled chain it annotates.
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
            () -> chainDb.tip().map(StoredBlock::slotNo).orElse(0L),
            horizon ->
                chainDb.pruneBelow(horizon)
                    + (ebTxStore == null ? 0L : ebTxStore.pruneBelow(horizon)),
            safeCheckpointSlot,
            PRUNE_INTERVAL);
    return pruner.start(running);
  }
}
