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

import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Folds captured blocks into the rows the public ClickHouse cache wants (ADR-0028 P3.T3.2): per
 * block, every touched pool's decoded {@link PoolState} (→ {@code sentry.dex_pool_state}) and each
 * net swap (→ {@code sentry.dex_swap}), reusing the same decoders ({@link Pools}/{@link Swaps}) as
 * the authoritative bean-index trackers. Swaps need the pool's previous state, so this is stateful
 * (forward-only — the central pipeline dedups via the ReplacingMergeTree/append tables, and the
 * forktracker owns fork resolution; no rollback here).
 *
 * <p>The row renderers emit ClickHouse <b>JSONEachRow</b> lines. The live service (Box A) calls
 * {@link #enrich} per captured block and inserts the rendered rows — that wiring + the INSERT are
 * the operator-deployed step; the fold + rendering here are pure + tested.
 */
public final class DexCntEnricher {

  private final DexRegistry registry;
  private final QueryIndex contextIndex;
  private final List<DexTransactionContextTradeDecoder> contextTradeDecoders;
  private final List<DexTransactionContextOrderBookFillDecoder> contextOrderBookFillDecoders;
  private final Set<Dex> contextOnlyDexes;
  private final Map<String, PoolState> prevPool =
      new HashMap<>(); // DEX:poolId -> last state (for swaps)

  public DexCntEnricher() {
    this(DexRegistry.mainnet());
  }

  public DexCntEnricher(DexRegistry registry) {
    this(
        registry,
        null,
        DexTransactionContextTradeDecoders.none(),
        DexTransactionContextOrderBookFillDecoders.none());
  }

  public DexCntEnricher(
      DexRegistry registry,
      QueryIndex contextIndex,
      List<DexTransactionContextTradeDecoder> contextTradeDecoders) {
    this(
        registry,
        contextIndex,
        contextTradeDecoders,
        DexTransactionContextOrderBookFillDecoders.none());
  }

  public DexCntEnricher(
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

  /** A block's DEX rows: every touched pool's state + each net swap. */
  public record BlockDexRows(
      List<PoolState> pools, List<DexTrade> swaps, List<DexOrderBookFill> orderBookFills) {}

  /** Fold one block into its pool-state + swap rows. */
  public BlockDexRows enrich(IngestBlock block) {
    Map<String, PoolState> pools = Pools.latestPerPool(block, registry, contextIndex);
    List<PoolState> poolRows = new ArrayList<>(pools.values());
    List<DexTrade> swaps = new ArrayList<>();
    HashSet<String> swapKeys = new HashSet<>();
    contextTrades(block).stream()
        .filter(t -> swapKeys.add(DexTradeTracker.tradeKey(t)))
        .forEach(swaps::add);
    List<DexOrderBookFill> orderBookFills = contextOrderBookFills(block);
    pools.forEach(
        (poolId, current) -> {
          PoolState previous = prevPool.put(poolId, current);
          if (previous != null) {
            reserveDeltaTrade(previous, current)
                .filter(t -> swapKeys.add(DexTradeTracker.tradeKey(t)))
                .ifPresent(swaps::add);
          }
        });
    return new BlockDexRows(poolRows, swaps, orderBookFills);
  }

  private Optional<DexTrade> reserveDeltaTrade(PoolState previous, PoolState current) {
    if (contextOnlyDexes.contains(current.dex())) {
      return Optional.empty();
    }
    return Swaps.fromDelta(previous, current);
  }

  private List<DexTrade> contextTrades(IngestBlock block) {
    if (contextIndex == null || contextTradeDecoders.isEmpty()) {
      return List.of();
    }
    List<DexTrade> out = new ArrayList<>();
    for (BlockTransaction btx : block.transactions()) {
      if (!btx.valid()) {
        continue;
      }
      for (DexTransactionContextTradeDecoder decoder : contextTradeDecoders) {
        try {
          out.addAll(decoder.decode(block.slot(), block.blockNo(), btx.tx(), contextIndex));
        } catch (RuntimeException ignored) {
          // Optional context decoders are additive; malformed protocol context must fail closed.
        }
      }
    }
    return out;
  }

  private List<DexOrderBookFill> contextOrderBookFills(IngestBlock block) {
    if (contextIndex == null || contextOrderBookFillDecoders.isEmpty()) {
      return List.of();
    }
    List<DexOrderBookFill> out = new ArrayList<>();
    for (BlockTransaction btx : block.transactions()) {
      if (!btx.valid()) {
        continue;
      }
      for (DexTransactionContextOrderBookFillDecoder decoder : contextOrderBookFillDecoders) {
        try {
          out.addAll(decoder.decode(block.slot(), block.blockNo(), btx.tx(), contextIndex));
        } catch (RuntimeException ignored) {
          // Optional context decoders are additive; malformed protocol context must fail closed.
        }
      }
    }
    return out;
  }

  /** A {@code sentry.dex_pool_state} JSONEachRow line. */
  public static String poolStateRow(String network, PoolState p) {
    StringBuilder b = new StringBuilder("{");
    field(b, "network", network).append(',');
    field(b, "dex", p.dex().name()).append(',');
    field(b, "pool_id", p.poolId()).append(',');
    field(b, "asset_a", side(p.assetA())).append(',');
    num(b, "reserve_a", p.reserveA()).append(',');
    field(b, "asset_b", side(p.assetB())).append(',');
    num(b, "reserve_b", p.reserveB()).append(',');
    num(b, "fee_numerator", p.feeNumerator()).append(',');
    num(b, "fee_denominator", p.feeDenominator()).append(',');
    num(b, "bid_fee_numerator", p.bidFeeNumerator()).append(',');
    num(b, "bid_fee_denominator", p.bidFeeDenominator()).append(',');
    num(b, "ask_fee_numerator", p.askFeeNumerator()).append(',');
    num(b, "ask_fee_denominator", p.askFeeDenominator()).append(',');
    num(b, "slot_no", p.slot()).append(',');
    num(b, "block_no", p.blockNo()).append(',');
    field(b, "tx_id", p.txId());
    return b.append('}').toString();
  }

  /** A {@code sentry.dex_swap} JSONEachRow line. */
  public static String swapRow(String network, DexTrade t) {
    StringBuilder b = new StringBuilder("{");
    field(b, "network", network).append(',');
    field(b, "dex", t.dex().name()).append(',');
    field(b, "pool_id", t.poolId()).append(',');
    field(b, "pair", DexTradeTracker.pairKey(t)).append(',');
    field(b, "asset_in", side(t.assetIn())).append(',');
    num(b, "amount_in", t.amountIn()).append(',');
    field(b, "asset_out", side(t.assetOut())).append(',');
    num(b, "amount_out", t.amountOut()).append(',');
    num(b, "ada_volume", t.adaVolume().orElse(BigInteger.ZERO)).append(',');
    num(b, "slot_no", t.slot()).append(',');
    num(b, "block_no", t.blockNo()).append(',');
    field(b, "tx_id", t.txId()).append(',');
    field(b, "order_ref", orderText(t, DexTrade.OrderDetail::orderRef)).append(',');
    num(b, "order_gross_input", orderAmount(t, DexTrade.OrderDetail::grossInputAmount)).append(',');
    num(b, "order_gross_output", orderAmount(t, DexTrade.OrderDetail::grossOutputAmount))
        .append(',');
    num(b, "order_min_output", orderAmount(t, DexTrade.OrderDetail::minimumOutputAmount))
        .append(',');
    num(b, "order_payout", orderAmount(t, DexTrade.OrderDetail::payoutAmount)).append(',');
    field(b, "order_fee_side", orderText(t, DexTrade.OrderDetail::feeSide));
    return b.append('}').toString();
  }

  /** A {@code sentry.dex_orderbook_fill} JSONEachRow line. */
  public static String orderBookFillRow(String network, DexOrderBookFill fill) {
    StringBuilder b = new StringBuilder("{");
    field(b, "network", network).append(',');
    field(b, "dex", fill.dex().name()).append(',');
    field(b, "tx_id", fill.txId()).append(',');
    field(b, "order_ref", fill.orderRef()).append(',');
    num(b, "fill_index", fill.fillIndex()).append(',');
    field(b, "order_version", fill.orderVersion()).append(',');
    field(b, "redeemer_action", fill.redeemerAction()).append(',');
    field(b, "config_ref", fill.configRef()).append(',');
    field(b, "pair", pairKey(fill.assetIn(), fill.assetOut())).append(',');
    field(b, "asset_in", side(fill.assetIn())).append(',');
    num(b, "amount_in", fill.amountIn()).append(',');
    field(b, "asset_out", side(fill.assetOut())).append(',');
    num(b, "amount_out", fill.amountOut()).append(',');
    num(b, "ada_volume", fill.adaVolume().orElse(BigInteger.ZERO)).append(',');
    num(b, "maker_fee", fill.makerFee()).append(',');
    num(b, "taker_fee", fill.takerFee()).append(',');
    num(b, "contained_fee", fill.containedFee()).append(',');
    field(b, "payout_address", fill.payoutAddress()).append(',');
    field(b, "payout_ref", fill.payoutRef()).append(',');
    field(b, "oracle_ref", fill.oracleRef()).append(',');
    field(b, "oracle_metadata", fill.oracleMetadata()).append(',');
    num(b, "slot_no", fill.slot()).append(',');
    num(b, "block_no", fill.blockNo());
    return b.append('}').toString();
  }

  private static StringBuilder field(StringBuilder b, String key, String value) {
    return b.append('"').append(key).append("\":\"").append(escapeJson(value)).append('"');
  }

  private static StringBuilder num(StringBuilder b, String key, Object value) {
    return b.append('"').append(key).append("\":").append(value);
  }

  private static String side(Optional<AssetId> s) {
    return s.map(
            a ->
                HexFormat.of().formatHex(a.policyId())
                    + "."
                    + HexFormat.of().formatHex(a.assetName()))
        .orElse("lovelace");
  }

  private static String pairKey(Optional<AssetId> a, Optional<AssetId> b) {
    String left = pairSide(a);
    String right = pairSide(b);
    return left.compareTo(right) <= 0 ? left + "|" + right : right + "|" + left;
  }

  private static String pairSide(Optional<AssetId> s) {
    return s.map(AssetId::toString).orElse("ada");
  }

  private static String escapeJson(String value) {
    Objects.requireNonNull(value, "value");
    StringBuilder escaped = null;
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      String replacement =
          switch (c) {
            case '"' -> "\\\"";
            case '\\' -> "\\\\";
            case '\b' -> "\\b";
            case '\f' -> "\\f";
            case '\n' -> "\\n";
            case '\r' -> "\\r";
            case '\t' -> "\\t";
            default -> c < 0x20 ? String.format("\\u%04x", (int) c) : null;
          };
      if (replacement != null) {
        if (escaped == null) {
          escaped = new StringBuilder(value.length() + 8);
          escaped.append(value, 0, i);
        }
        escaped.append(replacement);
      } else if (escaped != null) {
        escaped.append(c);
      }
    }
    return escaped == null ? value : escaped.toString();
  }

  private static String orderText(
      DexTrade trade, java.util.function.Function<DexTrade.OrderDetail, String> field) {
    return trade.orderDetail().map(field).orElse("");
  }

  private static BigInteger orderAmount(
      DexTrade trade, java.util.function.Function<DexTrade.OrderDetail, BigInteger> field) {
    return trade.orderDetail().map(field).orElse(BigInteger.ZERO);
  }
}
