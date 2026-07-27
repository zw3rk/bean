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
package com.zw3rk.bean.index;

import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.index.analytics.JsonEachRowSinks;
import com.zw3rk.bean.index.dex.DexCntEnricher;
import com.zw3rk.bean.index.dex.DexTrade;
import com.zw3rk.bean.index.dex.PoolState;
import com.zw3rk.bean.index.dex.SundaeSwapV3;
import com.zw3rk.bean.index.dex.SundaeSwapV3TradeDecoder;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.ScriptContextBuilder;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * Targeted SundaeSwap V3 settled export.
 *
 * <p>The regular DEX export replays every block from genesis. For Sundae mainnet backfill that path
 * is operationally too slow. This exporter uses the off-heap policy index to stream only Sundae
 * pool outputs, emits current pool rows directly, then decodes only the blocks that spent decoded
 * Sundae swap-order outputs and runs the existing transaction-context trade decoder against those
 * candidate scoop transactions.
 *
 * <p>This is a documented optimized projection exception: it writes the same public DEX row shapes
 * as the general block-fold export, but its input is a narrowed off-heap candidate scan rather than
 * the full ordered block stream. Keep replay/staging rules aligned with the append-only {@code
 * dex_swap} table contract.
 */
final class SundaeV3FastBackfill {

  private static final HexFormat HEX = HexFormat.of();
  private static final long POOL_SCAN_PROGRESS_EVERY = 5_000L;

  private SundaeV3FastBackfill() {}

  @FunctionalInterface
  interface BlockLookup {
    Optional<IngestBlock> block(long blockNo);

    default OptionalLong blockNo(IndexPoint point) {
      return OptionalLong.empty();
    }
  }

  @FunctionalInterface
  interface MatchSource {
    void forEach(Consumer<Match> consumer);
  }

  record Result(
      long poolCandidates,
      long poolRows,
      long poolSpendingTxs,
      long orderCandidates,
      long swapOrderRows,
      long spentOrderRows,
      long candidateTxs,
      long candidateBlocks,
      long decodedBlocks,
      long swapRows) {}

  static Result export(
      String network, QueryIndex index, BlockLookup blocks, JsonEachRowSinks.RowSink sink) {
    Objects.requireNonNull(index, "index");
    MatchSource source = poolCandidateSource(index);
    return export(network, index, source, blocks, sink);
  }

  static Result export(
      String network,
      QueryIndex index,
      MatchSource poolCandidates,
      MatchSource orderCandidates,
      BlockLookup blocks,
      JsonEachRowSinks.RowSink sink) {
    return export(network, index, poolCandidates, blocks, sink);
  }

  private static Result export(
      String network,
      QueryIndex index,
      MatchSource poolCandidates,
      BlockLookup blocks,
      JsonEachRowSinks.RowSink sink) {
    Objects.requireNonNull(network, "network");
    Objects.requireNonNull(index, "index");
    Objects.requireNonNull(poolCandidates, "poolCandidates");
    Objects.requireNonNull(blocks, "blocks");
    Objects.requireNonNull(sink, "sink");

    SundaeSwapV3 def = new SundaeSwapV3();
    Counters counters = new Counters();
    Map<Long, Set<String>> candidateTxsByBlock = new LinkedHashMap<>();
    Set<String> candidateTxIds = new LinkedHashSet<>();
    Map<String, List<SundaeSwapV3TradeDecoder.ConsumedOrder>> consumedOrdersByTx =
        new LinkedHashMap<>();
    Map<String, List<PoolState>> previousPoolsByTx = new LinkedHashMap<>();
    Map<String, Set<OutputRef>> previousPoolRefsByTx = new LinkedHashMap<>();
    Set<String> poolSpendingTxIds = new LinkedHashSet<>();
    Map<Long, Set<String>> poolSpendingTxsByBlock = new TreeMap<>();
    Map<OutputRef, String> orderInputTxByRef = new LinkedHashMap<>();

    poolCandidates.forEach(
        match -> {
          counters.poolCandidates++;
          if (counters.poolCandidates % POOL_SCAN_PROGRESS_EVERY == 0) {
            log(
                "pool_scan_progress"
                    + " pool_candidates="
                    + counters.poolCandidates
                    + " pool_rows="
                    + counters.poolRows
                    + " pool_spending_txs="
                    + poolSpendingTxIds.size()
                    + " previous_pool_txs="
                    + previousPoolsByTx.size()
                    + " pool_spend_blocks="
                    + poolSpendingTxsByBlock.size());
          }
          if (def.poolIdOf(match.assets()).isEmpty()) {
            return;
          }
          Optional<byte[]> datum = datum(match, index);
          if (datum.isEmpty()) {
            return;
          }
          if (!match.isUnspent()) {
            Optional<Match.Spend> spend = match.spent();
            if (spend.isEmpty()) {
              return;
            }
            Match.Spend poolSpend = spend.orElseThrow();
            String txIdHex = HEX.formatHex(poolSpend.spendingTxId());
            def.decodePool(
                    match.assets(),
                    match.coin(),
                    datum.get(),
                    match.address(),
                    match.createdAt().slot(),
                    0,
                    match.ref().txIdHex())
                .ifPresent(
                    pool -> {
                      poolSpendingTxIds.add(txIdHex);
                      addPoolSpendingTx(
                          index,
                          blocks,
                          poolSpendingTxsByBlock,
                          poolSpend,
                          txIdHex,
                          "Sundae pool spend from " + match.ref());
                      previousPoolsByTx
                          .computeIfAbsent(txIdHex, ignored -> new ArrayList<>())
                          .add(pool);
                      previousPoolRefsByTx
                          .computeIfAbsent(txIdHex, ignored -> new LinkedHashSet<>())
                          .add(match.ref());
                    });
            return;
          }
          long createdBlockNo = createdBlockNo(index, blocks, match);
          Optional<PoolState> pool =
              def.decodePool(
                  match.assets(),
                  match.coin(),
                  datum.get(),
                  match.address(),
                  match.createdAt().slot(),
                  createdBlockNo,
                  match.ref().txIdHex());
          if (pool.isEmpty()) {
            return;
          }
          sink.accept("dex_pool_state", DexCntEnricher.poolStateRow(network, pool.get()));
          counters.poolRows++;
        });

    counters.poolSpendingTxs = poolSpendingTxIds.size();
    log(
        "pool_scan_done"
            + " pool_candidates="
            + counters.poolCandidates
            + " pool_rows="
            + counters.poolRows
            + " pool_spending_txs="
            + counters.poolSpendingTxs
            + " previous_pool_txs="
            + previousPoolsByTx.size()
            + " pool_spend_blocks="
            + poolSpendingTxsByBlock.size());

    long processedPoolSpendingTxs = 0;
    long progressEvery = progressEvery(counters.poolSpendingTxs);
    for (Map.Entry<Long, Set<String>> poolSpendBlock : poolSpendingTxsByBlock.entrySet()) {
      IngestBlock block =
          blocks
              .block(poolSpendBlock.getKey())
              .orElseThrow(
                  () ->
                      new IllegalStateException(
                          "missing block " + poolSpendBlock.getKey() + " for Sundae pool spends"));
      for (BlockTransaction btx : block.transactions()) {
        if (!btx.valid()) {
          continue;
        }
        String txIdHex = HEX.formatHex(btx.tx().txId());
        if (!poolSpendBlock.getValue().contains(txIdHex)) {
          continue;
        }
        processedPoolSpendingTxs++;
        Set<OutputRef> poolRefs = previousPoolRefsByTx.getOrDefault(txIdHex, Set.of());
        for (Transaction.Input input : spendingRedeemerInputs(btx)) {
          OutputRef ref = OutputRef.of(input);
          if (poolRefs.contains(ref)) {
            continue;
          }
          orderInputTxByRef.putIfAbsent(ref, txIdHex);
        }
        if (shouldLogProgress(processedPoolSpendingTxs, counters.poolSpendingTxs, progressEvery)) {
          log(
              "pool_spend_scan_progress"
                  + " processed="
                  + processedPoolSpendingTxs
                  + "/"
                  + counters.poolSpendingTxs
                  + " order_input_refs="
                  + orderInputTxByRef.size()
                  + " order_candidates="
                  + counters.orderCandidates
                  + " swap_order_rows="
                  + counters.swapOrderRows
                  + " candidate_txs="
                  + candidateTxIds.size()
                  + " candidate_blocks="
                  + candidateTxsByBlock.size());
        }
      }
    }
    log(
        "pool_spend_scan_done"
            + " processed="
            + processedPoolSpendingTxs
            + " order_input_refs="
            + orderInputTxByRef.size()
            + " order_candidates="
            + counters.orderCandidates
            + " swap_order_rows="
            + counters.swapOrderRows
            + " candidate_txs="
            + candidateTxIds.size()
            + " candidate_blocks="
            + candidateTxsByBlock.size());

    log("order_ref_resolution_start refs=" + orderInputTxByRef.size());
    long orderRefProgressEvery = progressEvery(orderInputTxByRef.size());
    long[] resolvedOrderRefs = {0L};
    forEachMatchByRefs(
        index,
        orderInputTxByRef.keySet(),
        match -> {
          resolvedOrderRefs[0]++;
          if (!def.isOrderAddress(match.address())) {
            return;
          }
          counters.orderCandidates++;
          Optional<Match.Spend> spend = match.spent();
          if (spend.isEmpty()) {
            return;
          }
          Match.Spend actualSpend = spend.orElseThrow();
          String txIdHex = orderInputTxByRef.get(match.ref());
          if (txIdHex == null || !txIdHex.equals(HEX.formatHex(actualSpend.spendingTxId()))) {
            return;
          }
          Optional<byte[]> datum = datum(match, index);
          if (datum.isEmpty() || def.decodeSwapOrder(datum.get()).isEmpty()) {
            return;
          }
          counters.swapOrderRows++;
          counters.spentOrderRows++;
          addCandidateTx(
              index,
              blocks,
              candidateTxsByBlock,
              candidateTxIds,
              actualSpend,
              "Sundae order spend from " + match.ref());
          consumedOrdersByTx
              .computeIfAbsent(txIdHex, ignored -> new ArrayList<>())
              .add(new SundaeSwapV3TradeDecoder.ConsumedOrder(orderRef(match.ref()), datum.get()));
          if (shouldLogProgress(
              resolvedOrderRefs[0], orderInputTxByRef.size(), orderRefProgressEvery)) {
            log(
                "order_ref_resolution_progress"
                    + " resolved="
                    + resolvedOrderRefs[0]
                    + "/"
                    + orderInputTxByRef.size()
                    + " order_candidates="
                    + counters.orderCandidates
                    + " swap_order_rows="
                    + counters.swapOrderRows
                    + " candidate_txs="
                    + candidateTxIds.size()
                    + " candidate_blocks="
                    + candidateTxsByBlock.size());
          }
        });
    log(
        "order_ref_resolution_done"
            + " refs="
            + orderInputTxByRef.size()
            + " resolved="
            + resolvedOrderRefs[0]
            + " order_candidates="
            + counters.orderCandidates
            + " swap_order_rows="
            + counters.swapOrderRows
            + " candidate_txs="
            + candidateTxIds.size()
            + " candidate_blocks="
            + candidateTxsByBlock.size());

    SundaeSwapV3TradeDecoder decoder = new SundaeSwapV3TradeDecoder();
    Set<String> emittedSwaps = new HashSet<>();
    for (Map.Entry<Long, Set<String>> candidate : candidateTxsByBlock.entrySet()) {
      IngestBlock block =
          blocks
              .block(candidate.getKey())
              .orElseThrow(
                  () ->
                      new IllegalStateException(
                          "missing block " + candidate.getKey() + " for Sundae candidate txs"));
      counters.decodedBlocks++;
      for (BlockTransaction btx : block.transactions()) {
        if (!btx.valid()) {
          continue;
        }
        String txId = HEX.formatHex(btx.tx().txId());
        if (!candidate.getValue().contains(txId)) {
          continue;
        }
        List<SundaeSwapV3TradeDecoder.ConsumedOrder> orders =
            consumedOrdersByTx.getOrDefault(txId, List.of());
        if (orders.isEmpty()) {
          continue;
        }
        LedgerTransactionProjection.TransactionView projected =
            LedgerIndexingProjection.fromBlockTransaction(btx).transaction();
        for (PoolState previousPool : previousPoolsByTx.getOrDefault(txId, List.of())) {
          Optional<DexTrade> trade =
              decoder.decodeConsumedOrders(
                  block.slot(), block.blockNo(), btx.tx(), projected, previousPool, orders);
          if (trade.isPresent()
              && trade.get().dex() == Dex.SUNDAESWAP_V3
              && emittedSwaps.add(tradeKey(trade.get()))) {
            sink.accept("dex_swap", DexCntEnricher.swapRow(network, trade.get()));
            counters.swapRows++;
          }
        }
      }
    }

    return new Result(
        counters.poolCandidates,
        counters.poolRows,
        counters.poolSpendingTxs,
        counters.orderCandidates,
        counters.swapOrderRows,
        counters.spentOrderRows,
        candidateTxIds.size(),
        candidateTxsByBlock.size(),
        counters.decodedBlocks,
        counters.swapRows);
  }

  /**
   * The narrowed pool-candidate stream for {@code index}. Both off-heap backends stream only the
   * SundaeSwap V3 pool outputs (never a full-genesis replay), byte-identically:
   *
   * <ul>
   *   <li>{@link OffHeapIndex} — a by-pool-NFT-prefix scan over {@code byAsset}.
   *   <li>{@link RocksDbReadView} — a by-policy scan over {@code BY_POLICY} (secondary mode). The
   *       pool policy mints only pool NFTs, so this yields the same candidate set + rows; any
   *       non-pool asset under the policy is dropped by {@code poolIdOf} downstream.
   *   <li>any other {@link QueryIndex} — the generic materialized {@code matchesByPolicy} fallback.
   * </ul>
   */
  private static MatchSource poolCandidateSource(QueryIndex index) {
    if (index instanceof OffHeapIndex off) {
      return consumer -> off.forEachMatchByAssetPrefix(SundaeSwapV3.poolNftAssetPrefix(), consumer);
    }
    if (index instanceof RocksDbReadView rocks) {
      return consumer -> rocks.forEachMatchByPolicy(SundaeSwapV3.poolPolicy(), consumer);
    }
    return consumer -> index.matchesByPolicy(SundaeSwapV3.poolPolicy()).forEach(consumer);
  }

  private static Optional<byte[]> datum(Match match, QueryIndex index) {
    byte[] inline = match.datum().inline();
    if (inline != null) {
      return Optional.of(inline);
    }
    byte[] hash = match.datum().hash();
    return hash == null ? Optional.empty() : index.datum(hash);
  }

  private static void forEachMatchByRefs(
      QueryIndex index, Set<OutputRef> refs, Consumer<Match> consumer) {
    if (refs.isEmpty()) {
      return;
    }
    if (index instanceof OffHeapIndex off) {
      off.forEachMatchByRefs(refs, consumer);
      return;
    }
    if (index instanceof RocksDbReadView rocks) {
      rocks.forEachMatchByRefs(refs, consumer);
      return;
    }
    refs.forEach(ref -> index.getMatch(ref).ifPresent(consumer));
  }

  private static TxRecord requireTx(QueryIndex index, byte[] txId, String context) {
    return index
        .tx(txId)
        .orElseThrow(
            () ->
                new IllegalStateException(
                    "missing tx record for " + context + " (" + HEX.formatHex(txId) + ")"));
  }

  private static long createdBlockNo(QueryIndex index, BlockLookup blocks, Match match) {
    OptionalLong blockNo = blocks.blockNo(match.createdAt());
    return blockNo.isPresent()
        ? blockNo.getAsLong()
        : requireTx(index, match.ref().txId(), "Sundae pool output " + match.ref()).blockNo();
  }

  private static String addCandidateTx(
      QueryIndex index,
      BlockLookup blocks,
      Map<Long, Set<String>> candidateTxsByBlock,
      Set<String> candidateTxIds,
      Match.Spend spend,
      String context) {
    byte[] txId = spend.spendingTxId();
    String txIdHex = HEX.formatHex(txId);
    if (!candidateTxIds.add(txIdHex)) {
      return txIdHex;
    }
    OptionalLong blockNo = blocks.blockNo(spend.point());
    long n =
        blockNo.isPresent()
            ? blockNo.getAsLong()
            : requireTx(index, txId, context + " " + txIdHex).blockNo();
    candidateTxsByBlock.computeIfAbsent(n, ignored -> new LinkedHashSet<>()).add(txIdHex);
    return txIdHex;
  }

  private static void addPoolSpendingTx(
      QueryIndex index,
      BlockLookup blocks,
      Map<Long, Set<String>> poolSpendingTxsByBlock,
      Match.Spend spend,
      String txIdHex,
      String context) {
    OptionalLong blockNo = blocks.blockNo(spend.point());
    long n =
        blockNo.isPresent()
            ? blockNo.getAsLong()
            : requireTx(index, spend.spendingTxId(), context + " " + txIdHex).blockNo();
    poolSpendingTxsByBlock.computeIfAbsent(n, ignored -> new LinkedHashSet<>()).add(txIdHex);
  }

  private static String tradeKey(DexTrade t) {
    return t.dex()
        + "|"
        + t.poolId()
        + "|"
        + t.txId()
        + "|"
        + side(t.assetIn())
        + "|"
        + t.amountIn()
        + "|"
        + side(t.assetOut())
        + "|"
        + t.amountOut()
        + "|"
        + t.orderDetail().map(DexTrade.OrderDetail::orderRef).orElse("");
  }

  private static String side(Optional<AssetId> asset) {
    return asset.map(SundaeV3FastBackfill::assetText).orElse("ada");
  }

  private static String assetText(AssetId asset) {
    return HEX.formatHex(asset.policyId()) + "." + HEX.formatHex(asset.assetName());
  }

  private static String orderRef(OutputRef ref) {
    return ref.txIdHex() + "#" + ref.index();
  }

  private static long progressEvery(long total) {
    if (total <= 0) {
      return 1;
    }
    return Math.max(1, Math.min(5_000, total / 100));
  }

  private static boolean shouldLogProgress(long processed, long total, long every) {
    return processed == total || processed % every == 0;
  }

  private static List<Transaction.Input> spendingRedeemerInputs(BlockTransaction btx) {
    List<Transaction.Input> sortedInputs = ScriptContextBuilder.sortedInputs(btx.tx().inputs());
    List<Transaction.Input> out = new ArrayList<>();
    for (WitnessSet.Redeemer redeemer : btx.witnessSet().redeemers()) {
      if (redeemer.tag() == WitnessSet.Redeemer.Tag.SPEND
          && redeemer.index() < sortedInputs.size()) {
        out.add(sortedInputs.get(redeemer.index()));
      }
    }
    return out.isEmpty() ? btx.tx().inputs() : out;
  }

  private static void log(String message) {
    System.err.println("[sundae-v3-fast-backfill] " + message);
  }

  private static final class Counters {
    long poolCandidates;
    long poolRows;
    long poolSpendingTxs;
    long orderCandidates;
    long swapOrderRows;
    long spentOrderRows;
    long decodedBlocks;
    long swapRows;
  }
}
