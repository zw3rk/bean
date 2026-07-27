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

import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** Shared per-block DEX derivation step for forward-only export and rollback-aware live trackers. */
public final class DexBlockStep {

  private final DexRegistry registry;
  private final QueryIndex contextIndex;
  private final List<DexTransactionContextTradeDecoder> contextTradeDecoders;
  private final List<DexTransactionContextOrderBookFillDecoder> contextOrderBookFillDecoders;
  private final Set<Dex> contextOnlyDexes;

  public DexBlockStep(DexRegistry registry) {
    this(
        registry,
        null,
        DexTransactionContextTradeDecoders.none(),
        DexTransactionContextOrderBookFillDecoders.none());
  }

  public DexBlockStep(
      DexRegistry registry,
      QueryIndex contextIndex,
      List<DexTransactionContextTradeDecoder> contextTradeDecoders,
      List<DexTransactionContextOrderBookFillDecoder> contextOrderBookFillDecoders) {
    this.registry = Objects.requireNonNull(registry, "registry");
    this.contextTradeDecoders = List.copyOf(contextTradeDecoders);
    this.contextOrderBookFillDecoders = List.copyOf(contextOrderBookFillDecoders);
    this.contextOnlyDexes =
        registry.defs().stream()
            .filter(DexDef::requiresContextTradeDecoder)
            .map(DexDef::dex)
            .collect(Collectors.toUnmodifiableSet());
    if ((!this.contextTradeDecoders.isEmpty() || !this.contextOrderBookFillDecoders.isEmpty())
        && contextIndex == null) {
      throw new IllegalArgumentException("contextIndex is required with context decoders");
    }
    this.contextIndex = contextIndex;
  }

  public Result apply(IngestBlock block, Map<String, PoolState> previousPools) {
    Objects.requireNonNull(block, "block");
    Objects.requireNonNull(previousPools, "previousPools");
    Map<String, PoolState> pools = Pools.latestPerPool(block, registry, contextIndex);
    List<PoolState> poolRows = new ArrayList<>(pools.values());
    List<DexTrade> contextTrades = new ArrayList<>();
    List<DexTrade> reserveDeltaTrades = new ArrayList<>();
    List<PoolTransition> poolTransitions = new ArrayList<>();
    HashSet<String> swapKeys = new HashSet<>();

    ContextRows context = contextRows(block);
    for (DexTrade trade : context.trades()) {
      if (swapKeys.add(DexTradeTracker.tradeKey(trade))) {
        contextTrades.add(trade);
      }
    }
    List<DexOrderBookFill> orderBookFills = context.orderBookFills();

    pools.forEach(
        (poolId, current) -> {
          PoolState previous = previousPools.put(poolId, current);
          poolTransitions.add(new PoolTransition(poolId, previous, current));
          if (previous != null) {
            reserveDeltaTrade(previous, current)
                .filter(t -> swapKeys.add(DexTradeTracker.tradeKey(t)))
                .ifPresent(reserveDeltaTrades::add);
          }
        });
    return new Result(poolRows, contextTrades, reserveDeltaTrades, orderBookFills, poolTransitions);
  }

  private Optional<DexTrade> reserveDeltaTrade(PoolState previous, PoolState current) {
    if (contextOnlyDexes.contains(current.dex())) {
      return Optional.empty();
    }
    return Swaps.fromDelta(previous, current);
  }

  private ContextRows contextRows(IngestBlock block) {
    if (contextIndex == null
        || (contextTradeDecoders.isEmpty() && contextOrderBookFillDecoders.isEmpty())) {
      return ContextRows.EMPTY;
    }
    List<DexTrade> trades = new ArrayList<>();
    List<DexOrderBookFill> fills = new ArrayList<>();
    for (BlockTransaction btx : block.transactions()) {
      if (!btx.valid()) {
        continue;
      }
      LedgerTransactionProjection.TransactionView projected =
          LedgerIndexingProjection.fromBlockTransaction(btx).transaction();
      for (DexTransactionContextTradeDecoder decoder : contextTradeDecoders) {
        try {
          trades.addAll(
              decoder.decode(
                  block.slot(), block.blockNo(), btx.tx(), projected, contextIndex));
        } catch (RuntimeException ignored) {
          // Optional context decoders are additive; malformed protocol context must fail closed.
        }
      }
      for (DexTransactionContextOrderBookFillDecoder decoder : contextOrderBookFillDecoders) {
        try {
          fills.addAll(
              decoder.decode(
                  block.slot(), block.blockNo(), btx.tx(), projected, contextIndex));
        } catch (RuntimeException ignored) {
          // Optional context decoders are additive; malformed protocol context must fail closed.
        }
      }
    }
    return new ContextRows(trades, fills);
  }

  private record ContextRows(List<DexTrade> trades, List<DexOrderBookFill> orderBookFills) {

    private static final ContextRows EMPTY = new ContextRows(List.of(), List.of());

    private ContextRows {
      trades = List.copyOf(trades);
      orderBookFills = List.copyOf(orderBookFills);
    }
  }

  public record PoolTransition(String poolId, PoolState previous, PoolState current) {
    public PoolTransition {
      Objects.requireNonNull(poolId, "poolId");
      Objects.requireNonNull(current, "current");
    }
  }

  public record Result(
      List<PoolState> pools,
      List<DexTrade> contextTrades,
      List<DexTrade> reserveDeltaTrades,
      List<DexOrderBookFill> orderBookFills,
      List<PoolTransition> poolTransitions) {
    public Result {
      pools = List.copyOf(pools);
      contextTrades = List.copyOf(contextTrades);
      reserveDeltaTrades = List.copyOf(reserveDeltaTrades);
      orderBookFills = List.copyOf(orderBookFills);
      poolTransitions = List.copyOf(poolTransitions);
    }

    public List<DexTrade> swaps() {
      if (contextTrades.isEmpty()) {
        return reserveDeltaTrades;
      }
      if (reserveDeltaTrades.isEmpty()) {
        return contextTrades;
      }
      List<DexTrade> out = new ArrayList<>(contextTrades.size() + reserveDeltaTrades.size());
      out.addAll(contextTrades);
      out.addAll(reserveDeltaTrades);
      return List.copyOf(out);
    }
  }
}
