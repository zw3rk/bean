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
import com.zw3rk.bean.index.ingest.ChainEvent;
import com.zw3rk.bean.index.ingest.ChainEventBus;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HexFormat;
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

  private final DexRegistry registry;
  private final int maxRollbackDepth;
  private final Map<String, PoolState> latest = new HashMap<>(); // poolId -> newest state
  private final Deque<Undo> undoLog = new ArrayDeque<>();
  private IndexPoint tip;

  public DexPoolTracker() {
    this(DexRegistry.mainnet(), InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
  }

  public DexPoolTracker(DexRegistry registry, int maxRollbackDepth) {
    this.registry = Objects.requireNonNull(registry, "registry");
    if (maxRollbackDepth < 1) {
      throw new IllegalArgumentException("maxRollbackDepth must be >= 1");
    }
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
    long slot = block.slot();
    long blockNo = block.blockNo();

    // The block-end state per pool: the last pool output in block order wins.
    Map<String, PoolState> blockPools = new LinkedHashMap<>();
    for (BlockTransaction btx : block.transactions()) {
      if (!btx.valid()) {
        continue; // phase-2-failed txs produce only collateral
      }
      String txId = HexFormat.of().formatHex(btx.tx().txId());
      for (Transaction.Output out : btx.tx().outputs()) {
        MultiAsset value = out.value().multiAsset();
        Optional<DexDef> def = registry.poolDexOf(value);
        if (def.isEmpty()) {
          continue;
        }
        byte[] inline = out.datum() == null ? null : out.datum().inline();
        def.get()
            .decodePool(value, out.value().coin(), inline, slot, blockNo, txId)
            .ifPresent(ps -> blockPools.put(ps.poolId(), ps));
      }
    }

    Undo undo = new Undo(tip);
    blockPools.forEach(
        (poolId, ps) -> {
          PoolState previous = latest.put(poolId, ps);
          undo.add(
              () -> {
                if (previous == null) {
                  latest.remove(poolId);
                } else {
                  latest.put(poolId, previous);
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

  /** The latest known state of {@code poolId}, if any. */
  public Optional<PoolState> latest(String poolId) {
    return Optional.ofNullable(latest.get(poolId));
  }

  /** A snapshot of the latest state of every tracked pool. */
  public Collection<PoolState> allLatest() {
    return new ArrayList<>(latest.values());
  }

  public int poolCount() {
    return latest.size();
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
