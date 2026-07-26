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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.OffHeapIndex;
import com.zw3rk.bean.index.OutputRef;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.cnt.PlutusData;
import com.zw3rk.bean.index.http.Json;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/** Local full-index audit for finding SundaeSwap V3 non-swap pool-spend variants. */
public final class SundaeSwapV3PoolSpendAudit {

  private static final HexFormat HEX = HexFormat.of();
  private static final int MAX_EXAMPLES = 5;
  private static final SundaeSwapV3 DEF = new SundaeSwapV3();

  private SundaeSwapV3PoolSpendAudit() {}

  /** Scan indexed Sundae pool outputs and connect spent pools to order inputs in the same tx. */
  public static Summary scan(QueryIndex index) {
    Objects.requireNonNull(index, "index");
    Accumulator acc = new Accumulator(index);
    if (index instanceof OffHeapIndex offHeap) {
      offHeap.forEachMatchByAssetPrefix(SundaeSwapV3.poolNftAssetPrefix(), acc::acceptPool);
    } else {
      index.matchesByPolicy(SundaeSwapV3.POOL_POLICY).forEach(acc::acceptPool);
    }
    return acc.summary();
  }

  static Summary scan(Iterable<Match> poolMatches, QueryIndex contextIndex) {
    Accumulator acc = new Accumulator(contextIndex);
    for (Match match : poolMatches) {
      acc.acceptPool(match);
    }
    return acc.summary();
  }

  private static final class Accumulator {
    private final QueryIndex contextIndex;
    private final EnumMap<SundaeSwapV3.OrderKind, Long> orderKinds =
        new EnumMap<>(SundaeSwapV3.OrderKind.class);
    private final TreeMap<String, Long> poolRedeemerClasses = new TreeMap<>();
    private long poolNftMatches;
    private long poolCandidates;
    private long unspentPoolCandidates;
    private long spentPoolCandidates;
    private long datumNone;
    private long datumInline;
    private long datumHash;
    private long datumHashResolved;
    private long datumHashUnresolved;
    private long decodedSpentPools;
    private long malformedSpentPools;
    private long poolSpendsWithRedeemer;
    private long poolSpendsWithoutRedeemer;
    private long afterPoolContexts;
    private long missingAfterPoolContexts;
    private long sameSignPositiveDeltas;
    private long sameSignNegativeDeltas;
    private long mixedSignDeltas;
    private long zeroOrPartialDeltas;
    private long orderInputs;
    private long orderInputsWithDatum;
    private long orderInputsHashResolved;
    private long orderInputsHashUnresolved;
    private long malformedOrderDatums;
    private long nonSwapOrderInputs;
    private final List<PoolSpendExample> poolSpendExamples = new ArrayList<>();
    private final List<OrderInputExample> orderInputExamples = new ArrayList<>();
    private final List<OrderInputExample> nonSwapOrderInputExamples = new ArrayList<>();
    private final List<OrderInputExample> recordOrderInputExamples = new ArrayList<>();
    private final List<OrderInputExample> malformedOrderInputExamples = new ArrayList<>();
    private final List<OrderInputExample> hashUnresolvedOrderInputExamples = new ArrayList<>();

    private Accumulator(QueryIndex contextIndex) {
      this.contextIndex = Objects.requireNonNull(contextIndex, "contextIndex");
    }

    private void acceptPool(Match match) {
      poolNftMatches++;
      Optional<String> poolId = DEF.poolIdOf(match.assets());
      if (poolId.isEmpty()) {
        return;
      }
      poolCandidates++;
      if (match.isUnspent()) {
        unspentPoolCandidates++;
        return;
      }
      spentPoolCandidates++;
      Optional<Match.Spend> spend = match.spent();
      if (spend.isEmpty()) {
        return;
      }
      Optional<byte[]> oldDatum = datum(match);
      if (oldDatum.isEmpty()) {
        return;
      }
      Optional<PoolState> oldPool =
          DEF.decodePool(
              match.assets(),
              match.coin(),
              oldDatum.get(),
              match.address(),
              match.createdAt().slot(),
              0,
              match.ref().txIdHex());
      if (oldPool.isEmpty()) {
        malformedSpentPools++;
        return;
      }
      decodedSpentPools++;
      Match.Spend poolSpend = spend.orElseThrow();
      byte[] redeemer = poolSpend.redeemer();
      if (redeemer == null) {
        poolSpendsWithoutRedeemer++;
      } else {
        poolSpendsWithRedeemer++;
        poolRedeemerClasses.merge(redeemerClass(redeemer), 1L, Long::sum);
      }

      List<PoolState> afterPools = afterPools(poolSpend.spendingTxId(), oldPool.get().poolId());
      if (afterPools.isEmpty()) {
        missingAfterPoolContexts++;
      } else {
        for (PoolState after : afterPools) {
          afterPoolContexts++;
          countDelta(oldPool.get(), after);
        }
      }
      List<OrderInputExample> orderExamples = orderInputs(match.ref(), poolSpend, oldPool.get());
      capture(
          poolSpendExamples,
          PoolSpendExample.of(
              match,
              oldPool.get(),
              poolSpend,
              redeemer,
              afterPools.size(),
              orderExamples.stream().map(OrderInputExample::orderKind).distinct().toList()));
    }

    private List<PoolState> afterPools(byte[] spendingTxId, String poolId) {
      List<PoolState> out = new ArrayList<>();
      for (Match created : contextIndex.createdBy(spendingTxId)) {
        Optional<String> createdPoolId = DEF.poolIdOf(created.assets());
        if (createdPoolId.isEmpty() || !createdPoolId.orElseThrow().equals(poolId)) {
          continue;
        }
        datum(created)
            .flatMap(
                d ->
                    DEF.decodePool(
                        created.assets(),
                        created.coin(),
                        d,
                        created.address(),
                        created.createdAt().slot(),
                        0,
                        created.ref().txIdHex()))
            .ifPresent(out::add);
      }
      return out;
    }

    private List<OrderInputExample> orderInputs(
        OutputRef oldPoolRef, Match.Spend poolSpend, PoolState oldPool) {
      List<OrderInputExample> out = new ArrayList<>();
      for (Match input : contextIndex.spentBy(poolSpend.spendingTxId())) {
        if (input.ref().equals(oldPoolRef) || !DEF.isOrderAddress(input.address())) {
          continue;
        }
        orderInputs++;
        Optional<ResolvedDatum> resolved = resolvedDatum(input);
        if (resolved.isEmpty()) {
          if (input.datum().kind() == Match.DatumRef.Kind.HASH) {
            orderInputsHashUnresolved++;
          }
          OrderInputExample example =
              OrderInputExample.of(
                  input, oldPool.poolId(), "hash_unresolved", null, poolSpend.spendingTxId());
          capture(hashUnresolvedOrderInputExamples, example);
          capture(orderInputExamples, example);
          out.add(example);
          continue;
        }
        ResolvedDatum datum = resolved.orElseThrow();
        orderInputsWithDatum++;
        if (datum.resolvedHash()) {
          orderInputsHashResolved++;
        }
        Optional<SundaeSwapV3.OrderKind> kind = DEF.classifyOrder(datum.bytes());
        OrderInputExample example =
            OrderInputExample.of(
                input,
                oldPool.poolId(),
                datum.kind(),
                kind.map(SundaeSwapV3PoolSpendAudit::kindName).orElse("malformed"),
                poolSpend.spendingTxId());
        capture(orderInputExamples, example);
        out.add(example);
        if (kind.isEmpty()) {
          malformedOrderDatums++;
          capture(malformedOrderInputExamples, example);
          continue;
        }
        SundaeSwapV3.OrderKind orderKind = kind.orElseThrow();
        orderKinds.merge(orderKind, 1L, Long::sum);
        if (orderKind != SundaeSwapV3.OrderKind.SWAP) {
          nonSwapOrderInputs++;
          capture(nonSwapOrderInputExamples, example);
          if (orderKind == SundaeSwapV3.OrderKind.RECORD) {
            capture(recordOrderInputExamples, example);
          }
        }
      }
      return out;
    }

    private Optional<byte[]> datum(Match match) {
      return resolvedDatum(match).map(ResolvedDatum::bytes);
    }

    private Optional<ResolvedDatum> resolvedDatum(Match match) {
      switch (match.datum().kind()) {
        case NONE -> {
          datumNone++;
          return Optional.empty();
        }
        case INLINE -> {
          datumInline++;
          return Optional.of(new ResolvedDatum("inline", false, match.datum().inline()));
        }
        case HASH -> {
          datumHash++;
          byte[] hash = match.datum().hash();
          Optional<byte[]> resolved = contextIndex.datum(hash);
          if (resolved.isPresent() && Arrays.equals(Blake2b.hash256(resolved.get()), hash)) {
            datumHashResolved++;
            return Optional.of(new ResolvedDatum("hash", true, resolved.get()));
          }
          datumHashUnresolved++;
          return Optional.empty();
        }
      }
      throw new IllegalStateException("unhandled datum kind " + match.datum().kind());
    }

    private void countDelta(PoolState before, PoolState after) {
      BigInteger deltaA = after.reserveA().subtract(before.reserveA());
      BigInteger deltaB = after.reserveB().subtract(before.reserveB());
      int signA = deltaA.signum();
      int signB = deltaB.signum();
      if (signA > 0 && signB > 0) {
        sameSignPositiveDeltas++;
      } else if (signA < 0 && signB < 0) {
        sameSignNegativeDeltas++;
      } else if ((signA < 0 && signB > 0) || (signA > 0 && signB < 0)) {
        mixedSignDeltas++;
      } else {
        zeroOrPartialDeltas++;
      }
    }

    private Summary summary() {
      return new Summary(
          poolNftMatches,
          poolCandidates,
          unspentPoolCandidates,
          spentPoolCandidates,
          decodedSpentPools,
          malformedSpentPools,
          poolSpendsWithRedeemer,
          poolSpendsWithoutRedeemer,
          Map.copyOf(poolRedeemerClasses),
          afterPoolContexts,
          missingAfterPoolContexts,
          sameSignPositiveDeltas,
          sameSignNegativeDeltas,
          mixedSignDeltas,
          zeroOrPartialDeltas,
          orderInputs,
          orderInputsWithDatum,
          orderInputsHashResolved,
          orderInputsHashUnresolved,
          malformedOrderDatums,
          nonSwapOrderInputs,
          count(SundaeSwapV3.OrderKind.STRATEGY),
          count(SundaeSwapV3.OrderKind.SWAP),
          count(SundaeSwapV3.OrderKind.DEPOSIT),
          count(SundaeSwapV3.OrderKind.WITHDRAWAL),
          count(SundaeSwapV3.OrderKind.DONATION),
          count(SundaeSwapV3.OrderKind.RECORD),
          count(SundaeSwapV3.OrderKind.UNKNOWN),
          datumNone,
          datumInline,
          datumHash,
          datumHashResolved,
          datumHashUnresolved,
          poolSpendExamples,
          orderInputExamples,
          nonSwapOrderInputExamples,
          recordOrderInputExamples,
          malformedOrderInputExamples,
          hashUnresolvedOrderInputExamples);
    }

    private long count(SundaeSwapV3.OrderKind kind) {
      return orderKinds.getOrDefault(kind, 0L);
    }
  }

  private record ResolvedDatum(String kind, boolean resolvedHash, byte[] bytes) {
    private ResolvedDatum {
      bytes = bytes.clone();
    }

    @Override
    public byte[] bytes() {
      return bytes.clone();
    }
  }

  private record PoolSpendExample(
      String oldPoolRef,
      String poolId,
      long createdSlot,
      String spendingTxId,
      long spendSlot,
      long spendInputIndex,
      String redeemer,
      String redeemerHash,
      String redeemerClass,
      int afterPoolContexts,
      List<String> orderKinds) {

    private PoolSpendExample {
      orderKinds = List.copyOf(orderKinds);
    }

    private static PoolSpendExample of(
        Match oldPool,
        PoolState pool,
        Match.Spend spend,
        byte[] redeemer,
        int afterPoolContexts,
        List<String> orderKinds) {
      return new PoolSpendExample(
          oldPool.ref().toString(),
          pool.poolId(),
          oldPool.createdAt().slot(),
          HEX.formatHex(spend.spendingTxId()),
          spend.point().slot(),
          spend.inputIndex(),
          redeemer == null ? "none" : "present",
          redeemer == null ? null : HEX.formatHex(Blake2b.hash256(redeemer)),
          SundaeSwapV3PoolSpendAudit.redeemerClass(redeemer),
          afterPoolContexts,
          orderKinds);
    }

    private String toJson() {
      Json.Obj obj =
          Json.obj()
              .str("old_pool_ref", oldPoolRef)
              .str("pool_id", poolId)
              .num("created_slot", createdSlot)
              .str("spending_tx_id", spendingTxId)
              .num("spend_slot", spendSlot)
              .num("spend_input_index", spendInputIndex)
              .str("redeemer", redeemer)
              .num("after_pool_contexts", afterPoolContexts)
              .raw("order_kinds", stringArray(orderKinds));
      if (redeemerHash != null) {
        obj.str("redeemer_hash", redeemerHash).str("redeemer_class", redeemerClass);
      }
      return obj.build();
    }
  }

  private record OrderInputExample(
      String ref,
      String poolId,
      String spendingTxId,
      long spendSlot,
      long spendInputIndex,
      String datum,
      String orderKind) {

    private static OrderInputExample of(
        Match match, String poolId, String datum, String orderKind, byte[] spendingTxId) {
      Match.Spend spend = match.spentAt();
      return new OrderInputExample(
          match.ref().toString(),
          poolId,
          HEX.formatHex(spendingTxId),
          spend == null ? -1L : spend.point().slot(),
          spend == null ? -1L : spend.inputIndex(),
          datum,
          orderKind);
    }

    private String toJson() {
      Json.Obj obj =
          Json.obj()
              .str("ref", ref)
              .str("pool_id", poolId)
              .str("spending_tx_id", spendingTxId)
              .num("spend_slot", spendSlot)
              .num("spend_input_index", spendInputIndex)
              .str("datum", datum);
      if (orderKind != null) {
        obj.str("order_kind", orderKind);
      }
      return obj.build();
    }
  }

  private static <T> void capture(List<T> examples, T example) {
    if (examples.size() < MAX_EXAMPLES) {
      examples.add(example);
    }
  }

  private static String examplesJson(List<?> examples) {
    Json.Arr arr = Json.arr();
    for (Object example : examples) {
      if (example instanceof PoolSpendExample p) {
        arr.raw(p.toJson());
      } else if (example instanceof OrderInputExample o) {
        arr.raw(o.toJson());
      } else {
        throw new IllegalArgumentException("unsupported example " + example);
      }
    }
    return arr.build();
  }

  private static String stringArray(List<String> values) {
    Json.Arr arr = Json.arr();
    for (String value : values) {
      arr.raw(Json.string(value));
    }
    return arr.build();
  }

  private static String objectJson(Map<String, Long> counts) {
    Json.Obj obj = Json.obj();
    counts.forEach(obj::num);
    return obj.build();
  }

  private static String redeemerClass(byte[] raw) {
    if (raw == null) {
      return null;
    }
    try {
      PlutusData data = PlutusData.decode(raw);
      if (data instanceof PlutusData.Constr c) {
        return "constr_" + c.alternative();
      }
      return "non_constr";
    } catch (RuntimeException e) {
      return "malformed";
    }
  }

  private static String kindName(SundaeSwapV3.OrderKind kind) {
    return kind.name().toLowerCase(java.util.Locale.ROOT);
  }

  public record Summary(
      long poolNftMatches,
      long poolCandidates,
      long unspentPoolCandidates,
      long spentPoolCandidates,
      long decodedSpentPools,
      long malformedSpentPools,
      long poolSpendsWithRedeemer,
      long poolSpendsWithoutRedeemer,
      Map<String, Long> poolRedeemerClasses,
      long afterPoolContexts,
      long missingAfterPoolContexts,
      long sameSignPositiveDeltas,
      long sameSignNegativeDeltas,
      long mixedSignDeltas,
      long zeroOrPartialDeltas,
      long orderInputs,
      long orderInputsWithDatum,
      long orderInputsHashResolved,
      long orderInputsHashUnresolved,
      long malformedOrderDatums,
      long nonSwapOrderInputs,
      long strategyOrders,
      long swapOrders,
      long depositOrders,
      long withdrawalOrders,
      long donationOrders,
      long recordOrders,
      long unknownOrders,
      long datumNone,
      long datumInline,
      long datumHash,
      long datumHashResolved,
      long datumHashUnresolved,
      List<PoolSpendExample> poolSpendExamples,
      List<OrderInputExample> orderInputExamples,
      List<OrderInputExample> nonSwapOrderInputExamples,
      List<OrderInputExample> recordOrderInputExamples,
      List<OrderInputExample> malformedOrderInputExamples,
      List<OrderInputExample> hashUnresolvedOrderInputExamples) {

    public Summary {
      poolRedeemerClasses = Collections.unmodifiableMap(new TreeMap<>(poolRedeemerClasses));
      poolSpendExamples = List.copyOf(poolSpendExamples);
      orderInputExamples = List.copyOf(orderInputExamples);
      nonSwapOrderInputExamples = List.copyOf(nonSwapOrderInputExamples);
      recordOrderInputExamples = List.copyOf(recordOrderInputExamples);
      malformedOrderInputExamples = List.copyOf(malformedOrderInputExamples);
      hashUnresolvedOrderInputExamples = List.copyOf(hashUnresolvedOrderInputExamples);
    }

    public long count(SundaeSwapV3.OrderKind kind) {
      return switch (kind) {
        case STRATEGY -> strategyOrders;
        case SWAP -> swapOrders;
        case DEPOSIT -> depositOrders;
        case WITHDRAWAL -> withdrawalOrders;
        case DONATION -> donationOrders;
        case RECORD -> recordOrders;
        case UNKNOWN -> unknownOrders;
      };
    }

    public String toJson() {
      return Json.obj()
          .str("dex", Dex.SUNDAESWAP_V3.name())
          .str("pool_policy", SundaeSwapV3.POOL_CRED_HEX)
          .num("pool_nft_matches", poolNftMatches)
          .num("pool_candidates", poolCandidates)
          .num("unspent_pool_candidates", unspentPoolCandidates)
          .num("spent_pool_candidates", spentPoolCandidates)
          .num("decoded_spent_pools", decodedSpentPools)
          .num("malformed_spent_pools", malformedSpentPools)
          .raw(
              "pool_spends",
              Json.obj()
                  .num("with_redeemer", poolSpendsWithRedeemer)
                  .num("without_redeemer", poolSpendsWithoutRedeemer)
                  .raw("redeemer_classes", objectJson(poolRedeemerClasses))
                  .build())
          .raw(
              "context",
              Json.obj()
                  .num("after_pool_contexts", afterPoolContexts)
                  .num("missing_after_pool_contexts", missingAfterPoolContexts)
                  .build())
          .raw(
              "delta_classes",
              Json.obj()
                  .num("same_sign_positive", sameSignPositiveDeltas)
                  .num("same_sign_negative", sameSignNegativeDeltas)
                  .num("mixed_sign", mixedSignDeltas)
                  .num("zero_or_partial", zeroOrPartialDeltas)
                  .build())
          .raw(
              "order_inputs",
              Json.obj()
                  .num("total", orderInputs)
                  .num("with_datum", orderInputsWithDatum)
                  .num("hash_resolved", orderInputsHashResolved)
                  .num("hash_unresolved", orderInputsHashUnresolved)
                  .num("malformed", malformedOrderDatums)
                  .num("non_swap", nonSwapOrderInputs)
                  .build())
          .raw(
              "order_kinds",
              Json.obj()
                  .num("strategy", strategyOrders)
                  .num("swap", swapOrders)
                  .num("deposit", depositOrders)
                  .num("withdrawal", withdrawalOrders)
                  .num("donation", donationOrders)
                  .num("record", recordOrders)
                  .num("unknown", unknownOrders)
                  .build())
          .raw(
              "datum",
              Json.obj()
                  .num("none", datumNone)
                  .num("inline", datumInline)
                  .num("hash", datumHash)
                  .num("hash_resolved", datumHashResolved)
                  .num("hash_unresolved", datumHashUnresolved)
                  .build())
          .raw(
              "examples",
              Json.obj()
                  .raw("pool_spends", examplesJson(poolSpendExamples))
                  .raw("order_inputs", examplesJson(orderInputExamples))
                  .raw("non_swap_order_inputs", examplesJson(nonSwapOrderInputExamples))
                  .raw("record_order_inputs", examplesJson(recordOrderInputExamples))
                  .raw("malformed_order_inputs", examplesJson(malformedOrderInputExamples))
                  .raw("hash_unresolved_order_inputs", examplesJson(hashUnresolvedOrderInputExamples))
                  .build())
          .build();
    }
  }

  public static boolean hasNonSwapOrder(Summary summary) {
    return summary.nonSwapOrderInputs() > 0;
  }

  public static boolean hasOrderKind(Summary summary, SundaeSwapV3.OrderKind kind) {
    return summary.count(kind) > 0;
  }

  public static boolean hasAfterPoolContext(Summary summary) {
    return summary.afterPoolContexts() > 0;
  }
}
