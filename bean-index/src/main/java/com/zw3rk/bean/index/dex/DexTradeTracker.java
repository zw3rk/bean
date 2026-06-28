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
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Derives {@link DexTrade}s from the pool stream and aggregates them per trading pair — a
 * rollback-aware fold over the {@link ChainEventBus} (ADR-0028). Each block it re-reads every
 * pool's latest state ({@link Pools}) and, against the pool's previous state, reconstructs the net
 * swap ({@link Swaps}); the swap's ADA-side amount accrues to that pair's volume, and the trade
 * joins a bounded recent-trades ring (the source for OHLC, P2.T2.3). A rollback unwinds the volume
 * + trades via the undo log (depth = the volatile window), so aggregates always match the canonical
 * chain.
 */
public final class DexTradeTracker {

  /** Recent trades retained per pair (OHLC source) — well above the rollback window. */
  static final int MAX_RECENT_PER_PAIR = 8192;

  /** Settled export state. Rollback undo entries are intentionally not part of the snapshot. */
  public record Snapshot(
      IndexPoint tip,
      Map<String, PoolState> prevPool,
      Map<String, PairVolume> byPair,
      Map<String, List<DexTrade>> recent) {
    public Snapshot {
      Objects.requireNonNull(prevPool, "prevPool");
      Objects.requireNonNull(byPair, "byPair");
      Objects.requireNonNull(recent, "recent");
      Map<String, PoolState> prevPoolCopy = new LinkedHashMap<>();
      prevPool.entrySet().stream()
          .sorted(Map.Entry.comparingByKey())
          .forEach(e -> prevPoolCopy.put(e.getKey(), copyPoolState(e.getValue())));
      prevPool = Collections.unmodifiableMap(prevPoolCopy);

      Map<String, PairVolume> byPairCopy = new LinkedHashMap<>();
      byPair.entrySet().stream()
          .sorted(Map.Entry.comparingByKey())
          .forEach(e -> byPairCopy.put(e.getKey(), e.getValue()));
      byPair = Collections.unmodifiableMap(byPairCopy);

      Map<String, List<DexTrade>> recentCopy = new LinkedHashMap<>();
      recent.entrySet().stream()
          .sorted(Map.Entry.comparingByKey())
          .forEach(
              e ->
                  recentCopy.put(
                      e.getKey(), e.getValue().stream().map(DexTradeTracker::copyTrade).toList()));
      recent = Collections.unmodifiableMap(recentCopy);
    }
  }

  private final DexRegistry registry;
  private final QueryIndex contextIndex;
  private final List<DexTransactionContextTradeDecoder> contextTradeDecoders;
  private final Set<Dex> contextOnlyDexes;
  private final int maxRollbackDepth;
  private final Map<String, PoolState> prevPool = new HashMap<>(); // DEX:poolId -> last seen state
  private final Map<String, Stats> byPair = new HashMap<>(); // pairKey -> volume + count
  private final Map<String, Deque<DexTrade>> recent = new HashMap<>(); // pairKey -> recent trades
  private final Deque<Undo> undoLog = new ArrayDeque<>();
  private IndexPoint tip;

  public DexTradeTracker() {
    this(DexRegistry.mainnet(), InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
  }

  public DexTradeTracker(DexRegistry registry, int maxRollbackDepth) {
    this(registry, maxRollbackDepth, null, DexTransactionContextTradeDecoders.none());
  }

  public DexTradeTracker(
      DexRegistry registry,
      int maxRollbackDepth,
      QueryIndex contextIndex,
      List<DexTransactionContextTradeDecoder> contextTradeDecoders) {
    this.registry = Objects.requireNonNull(registry, "registry");
    if (maxRollbackDepth < 1) {
      throw new IllegalArgumentException("maxRollbackDepth must be >= 1");
    }
    this.contextTradeDecoders = List.copyOf(contextTradeDecoders);
    this.contextOnlyDexes =
        registry.defs().stream()
            .filter(DexDef::requiresContextTradeDecoder)
            .map(DexDef::dex)
            .collect(Collectors.toUnmodifiableSet());
    if (!this.contextTradeDecoders.isEmpty() && contextIndex == null) {
      throw new IllegalArgumentException("contextIndex is required with context trade decoders");
    }
    this.contextIndex = contextIndex;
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

  /** Fold one block: per pool, reconstruct the net swap vs its previous state + accrue volume. */
  public void apply(IngestBlock block) {
    Objects.requireNonNull(block, "block");
    if (tip != null && block.point().compareTo(tip) <= 0) {
      throw new IllegalArgumentException(
          "non-monotonic apply: " + block.point() + " <= tip " + tip);
    }
    Map<String, PoolState> blockPools = Pools.latestPerPool(block, registry, contextIndex);

    Undo undo = new Undo(tip);
    Set<String> recordedTrades = new HashSet<>();
    recordContextTrades(block, undo, recordedTrades);
    blockPools.forEach(
        (poolId, current) -> {
          PoolState previous = prevPool.put(poolId, current);
          undo.add(
              () -> {
                if (previous == null) {
                  prevPool.remove(poolId);
                } else {
                  prevPool.put(poolId, previous);
                }
              });
          if (previous != null) {
            recordReserveDeltaTrade(previous, current, undo, recordedTrades);
          }
        });

    undoLog.addLast(undo);
    while (undoLog.size() > maxRollbackDepth) {
      undoLog.removeFirst();
    }
    tip = block.point();
  }

  private void recordContextTrades(IngestBlock block, Undo undo, Set<String> recordedTrades) {
    if (contextIndex == null || contextTradeDecoders.isEmpty()) {
      return;
    }
    for (BlockTransaction btx : block.transactions()) {
      if (!btx.valid()) {
        continue;
      }
      for (DexTransactionContextTradeDecoder decoder : contextTradeDecoders) {
        try {
          for (DexTrade trade :
              decoder.decode(block.slot(), block.blockNo(), btx.tx(), contextIndex)) {
            if (recordedTrades.add(tradeKey(trade))) {
              recordTrade(trade, undo);
            }
          }
        } catch (RuntimeException ignored) {
          // Optional context decoders are additive; malformed protocol context must fail closed.
        }
      }
    }
  }

  private void recordReserveDeltaTrade(
      PoolState previous, PoolState current, Undo undo, Set<String> recordedTrades) {
    if (contextOnlyDexes.contains(current.dex())) {
      return;
    }
    Swaps.fromDelta(previous, current)
        .filter(trade -> recordedTrades.add(tradeKey(trade)))
        .ifPresent(trade -> recordTrade(trade, undo));
  }

  private void recordTrade(DexTrade trade, Undo undo) {
    String key = pairKey(trade);
    BigInteger vol = trade.adaVolume().orElse(BigInteger.ZERO);
    Stats st = byPair.computeIfAbsent(key, k -> new Stats());
    st.add(vol);
    Deque<DexTrade> q = recent.computeIfAbsent(key, k -> new ArrayDeque<>());
    q.addLast(trade);
    DexTrade evicted = q.size() > MAX_RECENT_PER_PAIR ? q.removeFirst() : null;
    undo.add(
        () -> {
          st.subtract(vol);
          if (st.tradeCount == 0) {
            byPair.remove(key); // fully unwound — drop the entry so the pair disappears
          }
          q.removeLast();
          if (evicted != null) {
            q.addFirst(evicted); // restore the trade we evicted on insert
          }
          if (q.isEmpty()) {
            recent.remove(key);
          }
        });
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
    Map<String, PairVolume> volumes = new HashMap<>();
    byPair.forEach(
        (pair, stats) -> volumes.put(pair, new PairVolume(stats.adaVolume, stats.tradeCount)));
    Map<String, List<DexTrade>> trades = new HashMap<>();
    recent.forEach((pair, q) -> trades.put(pair, new ArrayList<>(q)));
    return new Snapshot(tip, prevPool, volumes, trades);
  }

  /** Restore a settled baseline snapshot and clear the live rollback journal. */
  public void restore(Snapshot snapshot) {
    Objects.requireNonNull(snapshot, "snapshot");
    prevPool.clear();
    snapshot.prevPool().forEach((poolId, state) -> prevPool.put(poolId, copyPoolState(state)));

    byPair.clear();
    snapshot
        .byPair()
        .forEach(
            (pair, volume) -> {
              Stats stats = new Stats();
              stats.adaVolume = volume.adaVolume();
              stats.tradeCount = volume.tradeCount();
              byPair.put(pair, stats);
            });

    recent.clear();
    snapshot
        .recent()
        .forEach(
            (pair, trades) -> {
              ArrayDeque<DexTrade> q = new ArrayDeque<>();
              trades.forEach(trade -> q.addLast(copyTrade(trade)));
              recent.put(pair, q);
            });

    undoLog.clear();
    tip = snapshot.tip();
  }

  /** The cumulative ADA volume + trade count for a pair (by {@link #pairKey}), if any. */
  public Optional<PairVolume> volume(String pairKey) {
    Stats st = byPair.get(pairKey);
    return st == null ? Optional.empty() : Optional.of(new PairVolume(st.adaVolume, st.tradeCount));
  }

  /** The recent trades for a pair (oldest first), the OHLC source. */
  public List<DexTrade> recentTrades(String pairKey) {
    Deque<DexTrade> q = recent.get(pairKey);
    return q == null ? List.of() : new ArrayList<>(q);
  }

  /** Every pair seen so far (the {@link #pairKey}s). */
  public Set<String> pairs() {
    return new HashSet<>(byPair.keySet());
  }

  /** The canonical pair key for a trade: the two assets sorted ({@code "ada"} for the ADA side). */
  public static String pairKey(DexTrade trade) {
    String a = side(trade.assetIn());
    String b = side(trade.assetOut());
    return a.compareTo(b) <= 0 ? a + "|" + b : b + "|" + a;
  }

  private static String side(Optional<AssetId> s) {
    return s.map(AssetId::toString).orElse("ada");
  }

  static String tradeKey(DexTrade t) {
    return t.dex()
        + "|"
        + t.poolId()
        + "|"
        + t.txId()
        + "|"
        + t.assetIn()
        + "|"
        + t.amountIn()
        + "|"
        + t.assetOut()
        + "|"
        + t.amountOut()
        + "|"
        + t.orderDetail().map(DexTrade.OrderDetail::orderRef).orElse("");
  }

  /** A pair's cumulative ADA-denominated volume + trade count. */
  public record PairVolume(BigInteger adaVolume, long tradeCount) {}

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

  private static DexTrade copyTrade(DexTrade trade) {
    Objects.requireNonNull(trade, "trade");
    return new DexTrade(
        trade.dex(),
        trade.poolId(),
        copyAsset(trade.assetIn()),
        trade.amountIn(),
        copyAsset(trade.assetOut()),
        trade.amountOut(),
        trade.slot(),
        trade.blockNo(),
        trade.txId(),
        trade.orderDetail());
  }

  private static Optional<AssetId> copyAsset(Optional<AssetId> asset) {
    return asset.map(a -> new AssetId(a.policyId(), a.assetName()));
  }

  private static final class Stats {
    private BigInteger adaVolume = BigInteger.ZERO;
    private long tradeCount;

    void add(BigInteger v) {
      adaVolume = adaVolume.add(v);
      tradeCount++;
    }

    void subtract(BigInteger v) {
      adaVolume = adaVolume.subtract(v);
      tradeCount--;
    }
  }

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
