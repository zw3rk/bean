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
package com.zw3rk.bean.index.dex;

import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.ingest.ChainEvent;
import com.zw3rk.bean.index.ingest.ChainEventBus;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Tracks the latest {@link PoolState} of every DEX pool the chain touches — a rollback-aware fold
 * over the {@link ChainEventBus} (ADR-0028, mirroring the index's other folders, e.g. {@code
 * HandleIndex}). Per block it finds pool UTxOs (via {@link DexRegistry}), decodes reserves + fee,
 * and keeps the newest state per pool; a rollback restores the prior state through a bounded undo
 * log (depth = the volatile window). Spot price / TVL are derived from {@link PoolState} at the
 * serving layer (decimal-adjustment is not baked in here).
 *
 * <p>Single-writer: {@link #apply}/{@link #rollbackTo} run on the ingest thread (the bus delivers
 * after the index has applied). Queries return snapshots.
 */
public final class DexPoolTracker {

  /** Settled export state. Rollback undo entries are intentionally not part of the snapshot. */
  public record Snapshot(IndexPoint tip, Map<String, PoolState> latest) {
    public Snapshot {
      Objects.requireNonNull(latest, "latest");
      Map<String, PoolState> copy = new LinkedHashMap<>();
      latest.entrySet().stream()
          .sorted(Map.Entry.comparingByKey())
          .forEach(e -> copy.put(e.getKey(), copyPoolState(e.getValue())));
      latest = Collections.unmodifiableMap(copy);
    }
  }

  private final DexRegistry registry;
  private final QueryIndex datumIndex;
  private final int maxRollbackDepth;
  private final Map<String, PoolState> latest = new HashMap<>(); // DEX:poolId -> newest state
  private final Deque<Undo> undoLog = new ArrayDeque<>();
  private IndexPoint tip;

  public DexPoolTracker() {
    this(DexRegistry.mainnet(), InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
  }

  public DexPoolTracker(DexRegistry registry, int maxRollbackDepth) {
    this(registry, maxRollbackDepth, null);
  }

  public DexPoolTracker(DexRegistry registry, int maxRollbackDepth, QueryIndex datumIndex) {
    this.registry = Objects.requireNonNull(registry, "registry");
    if (maxRollbackDepth < 1) {
      throw new IllegalArgumentException("maxRollbackDepth must be >= 1");
    }
    this.datumIndex = datumIndex;
    this.maxRollbackDepth = maxRollbackDepth;
  }

  /** Subscribe to a chain-event bus (rollback-aware); returns the unsubscribe handle. */
  public AutoCloseable subscribe(ChainEventBus bus) {
    return bus.subscribe(
        event -> {
          switch (event) {
            case ChainEvent.RollForward f -> apply(f.block());
            case ChainEvent.RollBackward b -> rollbackTo(b.target());
            case ChainEvent.RollBackwardToOrigin ignored -> rollbackToOrigin();
          }
        });
  }

  /** Fold one block: record the newest pool UTxO per pool (valid transactions only). */
  public void apply(IngestBlock block) {
    Objects.requireNonNull(block, "block");
    if (tip != null && block.point().compareTo(tip) <= 0) {
      throw new IllegalArgumentException(
          "non-monotonic apply: " + block.point() + " <= tip " + tip);
    }
    // The block-end state per pool (shared extraction; last pool output per pool wins).
    Map<String, PoolState> blockPools = Pools.latestPerPool(block, registry, datumIndex);

    Undo undo = new Undo(tip);
    blockPools.forEach(
        (poolKey, ps) -> {
          PoolState previous = latest.put(poolKey, ps);
          undo.add(
              () -> {
                if (previous == null) {
                  latest.remove(poolKey);
                } else {
                  latest.put(poolKey, previous);
                }
              });
        });

    undoLog.addLast(undo);
    while (undoLog.size() > maxRollbackDepth) {
      undoLog.removeFirst();
    }
    tip = block.point();
  }

  public void rollbackTo(IndexPoint target) {
    Objects.requireNonNull(target, "target");
    while (tip != null && tip.compareTo(target) > 0 && !undoLog.isEmpty()) {
      Undo undo = undoLog.removeLast();
      undo.undoAll();
      tip = undo.previousTip;
    }
    if (!target.equals(tip)) {
      throw new IllegalArgumentException(
          "cannot roll back to " + target + " (tip now " + tip + ")");
    }
  }

  public void rollbackToOrigin() {
    while (!undoLog.isEmpty()) {
      undoLog.removeLast().undoAll();
    }
    tip = null;
  }

  public Optional<IndexPoint> tip() {
    return Optional.ofNullable(tip);
  }

  /**
   * Export a settled baseline snapshot. The undo log is deliberately excluded; live rollback
   * history starts fresh after {@link #restore(Snapshot)}.
   */
  public Snapshot snapshot() {
    return new Snapshot(tip, latest);
  }

  /** Restore a settled baseline snapshot and clear the live rollback journal. */
  public void restore(Snapshot snapshot) {
    Objects.requireNonNull(snapshot, "snapshot");
    latest.clear();
    snapshot.latest().forEach((poolId, state) -> latest.put(poolId, copyPoolState(state)));
    undoLog.clear();
    tip = snapshot.tip();
  }

  /** The latest known state of {@code poolId}, if any. */
  public Optional<PoolState> latest(String poolId) {
    PoolState exact = latest.get(poolId);
    if (exact != null) {
      return Optional.of(exact);
    }
    return latest.values().stream().filter(p -> p.poolId().equals(poolId)).findFirst();
  }

  /** A snapshot of the latest state of every tracked pool. */
  public Collection<PoolState> allLatest() {
    return new ArrayList<>(latest.values());
  }

  public int poolCount() {
    return latest.size();
  }

  private static PoolState copyPoolState(PoolState state) {
    Objects.requireNonNull(state, "state");
    return new PoolState(
        state.dex(),
        state.poolId(),
        copyAsset(state.assetA()),
        state.reserveA(),
        copyAsset(state.assetB()),
        state.reserveB(),
        state.feeNumerator(),
        state.feeDenominator(),
        state.bidFeeNumerator(),
        state.bidFeeDenominator(),
        state.askFeeNumerator(),
        state.askFeeDenominator(),
        state.slot(),
        state.blockNo(),
        state.txId());
  }

  private static Optional<AssetId> copyAsset(Optional<AssetId> asset) {
    return asset.map(a -> new AssetId(a.policyId(), a.assetName()));
  }

  /** A block's worth of reversible pool-state changes (mirrors the index's undo log). */
  private static final class Undo {
    private final IndexPoint previousTip;
    private final List<Runnable> actions = new ArrayList<>();

    Undo(IndexPoint previousTip) {
      this.previousTip = previousTip;
    }

    void add(Runnable r) {
      actions.add(r);
    }

    void undoAll() {
      for (int i = actions.size() - 1; i >= 0; i--) {
        actions.get(i).run();
      }
    }
  }
}
