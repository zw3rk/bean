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
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.OffHeapIndex;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.cnt.PlutusData;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.ledger.conway.Credential;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Consumer;

/** Local audit for finding real MuesliSwap order-book fill/cancel candidates. */
public final class MuesliSwapOrderBookAudit {

  private static final HexFormat HEX = HexFormat.of();
  private static final int MAX_EXAMPLES = 5;
  private static final MuesliSwapOrderBook DEF = new MuesliSwapOrderBook();
  private static final Credential ORDER_V1_CREDENTIAL =
      Credential.scriptHash(HEX.parseHex(MuesliSwapOrderBook.ORDER_V1_CRED_HEX));
  private static final Credential ORDER_V1_1_CREDENTIAL =
      Credential.scriptHash(HEX.parseHex(MuesliSwapOrderBook.ORDER_V1_1_CRED_HEX));

  private MuesliSwapOrderBookAudit() {}

  /** Scan the index for source-pinned MuesliSwap V1/V1.1 order script outputs. */
  public static Summary scan(QueryIndex index) {
    return scan(index, ignored -> {}, 0);
  }

  /** Scan the index and periodically publish partial summaries for durable audit artifacts. */
  public static Summary scan(QueryIndex index, Consumer<Summary> progress, long progressEvery) {
    Accumulator acc = new Accumulator();
    long[] accepted = new long[] {0};
    Consumer<Match> accept =
        match -> {
          acc.accept(match);
          accepted[0]++;
          if (progressEvery > 0 && accepted[0] % progressEvery == 0) {
            progress.accept(acc.summary());
          }
        };
    if (index instanceof OffHeapIndex offHeap) {
      offHeap.forEachMatchByPaymentCredential(ORDER_V1_CREDENTIAL, accept);
      offHeap.forEachMatchByPaymentCredential(ORDER_V1_1_CREDENTIAL, accept);
      Summary summary = acc.summary();
      progress.accept(summary);
      return summary;
    }
    index.matchesByPaymentCredential(ORDER_V1_CREDENTIAL).forEach(accept);
    index.matchesByPaymentCredential(ORDER_V1_1_CREDENTIAL).forEach(accept);
    Summary summary = acc.summary();
    progress.accept(summary);
    return summary;
  }

  static Summary scan(Iterable<Match> matches) {
    Accumulator acc = new Accumulator();
    for (Match match : matches) {
      acc.accept(match);
    }
    return acc.summary();
  }

  private static final class Accumulator {
    private long credentialMatches;
    private long wrongAddress;
    private long orderCandidates;
    private long v1Orders;
    private long v11Orders;
    private long unspentOrders;
    private long spentOrders;
    private long datumNone;
    private long datumHash;
    private long datumInline;
    private long nativeAssetOrders;
    private long spentWithRedeemer;
    private long spentWithoutRedeemer;
    private long cancelRedeemers;
    private long fullMatchRedeemers;
    private long unknownRedeemers;
    private long malformedRedeemers;
    private final List<CandidateExample> orderExamples = new ArrayList<>();
    private final List<CandidateExample> spentOrderExamples = new ArrayList<>();
    private final List<CandidateExample> spentWithoutRedeemerExamples = new ArrayList<>();
    private final List<CandidateExample> cancelRedeemerExamples = new ArrayList<>();
    private final List<CandidateExample> fullMatchRedeemerExamples = new ArrayList<>();
    private final List<CandidateExample> unknownRedeemerExamples = new ArrayList<>();
    private final List<CandidateExample> malformedRedeemerExamples = new ArrayList<>();
    private final List<CandidateExample> wrongAddressExamples = new ArrayList<>();

    private void accept(Match match) {
      credentialMatches++;
      DEF.orderVersionOf(match.address())
          .ifPresentOrElse(
              version -> {
                orderCandidates++;
                capture(orderExamples, CandidateExample.of(match, version, null));
                if ("v1".equals(version)) {
                  v1Orders++;
                } else if ("v1.1".equals(version)) {
                  v11Orders++;
                }
                if (match.isUnspent()) {
                  unspentOrders++;
                } else {
                  spentOrders++;
                  capture(spentOrderExamples, CandidateExample.of(match, version, null));
                  byte[] redeemer = match.spentAt().redeemer();
                  if (redeemer != null) {
                    spentWithRedeemer++;
                    RedeemerAction action = redeemerAction(redeemer);
                    switch (action) {
                      case CANCEL -> {
                        cancelRedeemers++;
                        capture(
                            cancelRedeemerExamples, CandidateExample.of(match, version, action));
                      }
                      case FULL_MATCH -> {
                        fullMatchRedeemers++;
                        capture(
                            fullMatchRedeemerExamples, CandidateExample.of(match, version, action));
                      }
                      case UNKNOWN -> {
                        unknownRedeemers++;
                        capture(
                            unknownRedeemerExamples, CandidateExample.of(match, version, action));
                      }
                      case MALFORMED -> {
                        malformedRedeemers++;
                        capture(
                            malformedRedeemerExamples, CandidateExample.of(match, version, action));
                      }
                    }
                  } else {
                    spentWithoutRedeemer++;
                    capture(
                        spentWithoutRedeemerExamples, CandidateExample.of(match, version, null));
                  }
                }
                switch (match.datum().kind()) {
                  case NONE -> datumNone++;
                  case HASH -> datumHash++;
                  case INLINE -> datumInline++;
                }
                if (!match.assets().isEmpty()) {
                  nativeAssetOrders++;
                }
              },
              () -> {
                wrongAddress++;
                capture(wrongAddressExamples, CandidateExample.of(match, "unknown", null));
              });
    }

    private Summary summary() {
      return new Summary(
          credentialMatches,
          wrongAddress,
          orderCandidates,
          v1Orders,
          v11Orders,
          unspentOrders,
          spentOrders,
          datumNone,
          datumHash,
          datumInline,
          nativeAssetOrders,
          spentWithRedeemer,
          spentWithoutRedeemer,
          cancelRedeemers,
          fullMatchRedeemers,
          unknownRedeemers,
          malformedRedeemers,
          orderExamples,
          spentOrderExamples,
          spentWithoutRedeemerExamples,
          cancelRedeemerExamples,
          fullMatchRedeemerExamples,
          unknownRedeemerExamples,
          malformedRedeemerExamples,
          wrongAddressExamples);
    }
  }

  private enum RedeemerAction {
    CANCEL,
    FULL_MATCH,
    UNKNOWN,
    MALFORMED
  }

  private static RedeemerAction redeemerAction(byte[] raw) {
    try {
      PlutusData data = PlutusData.decode(raw);
      if (!(data instanceof PlutusData.Constr c) || !c.fields().isEmpty()) {
        return RedeemerAction.MALFORMED;
      }
      if (c.alternative() == 0) {
        return RedeemerAction.CANCEL;
      }
      if (c.alternative() == 1) {
        return RedeemerAction.FULL_MATCH;
      }
      return RedeemerAction.UNKNOWN;
    } catch (RuntimeException e) {
      return RedeemerAction.MALFORMED;
    }
  }

  private static void capture(List<CandidateExample> examples, CandidateExample example) {
    if (examples.size() < MAX_EXAMPLES) {
      examples.add(example);
    }
  }

  private record CandidateExample(
      String ref,
      String txId,
      long outputIndex,
      long createdSlot,
      String version,
      String datum,
      boolean spent,
      String spendingTxId,
      Long spendSlot,
      Long spendInputIndex,
      boolean nativeAssets,
      String redeemerAction) {

    private static CandidateExample of(Match match, String version, RedeemerAction action) {
      Match.Spend spend = match.spentAt();
      return new CandidateExample(
          match.ref().toString(),
          match.ref().txIdHex(),
          match.ref().index(),
          match.createdAt().slot(),
          version,
          datumKind(match),
          spend != null,
          spend == null ? null : HEX.formatHex(spend.spendingTxId()),
          spend == null ? null : spend.point().slot(),
          spend == null ? null : spend.inputIndex(),
          !match.assets().isEmpty(),
          action == null ? null : redeemerActionName(action));
    }

    private String toJson() {
      Json.Obj obj =
          Json.obj()
              .str("ref", ref)
              .str("tx_id", txId)
              .num("output_index", outputIndex)
              .num("created_slot", createdSlot)
              .str("version", version)
              .str("datum", datum)
              .bool("spent", spent)
              .bool("native_assets", nativeAssets);
      if (spendingTxId != null) {
        obj.str("spending_tx_id", spendingTxId)
            .num("spend_slot", spendSlot)
            .num("spend_input_index", spendInputIndex);
      }
      if (redeemerAction != null) {
        obj.str("redeemer_action", redeemerAction);
      }
      return obj.build();
    }
  }

  private static String examplesJson(List<CandidateExample> examples) {
    Json.Arr arr = Json.arr();
    for (CandidateExample example : examples) {
      arr.raw(example.toJson());
    }
    return arr.build();
  }

  private static String datumKind(Match match) {
    return switch (match.datum().kind()) {
      case NONE -> "none";
      case HASH -> "hash";
      case INLINE -> "inline";
    };
  }

  private static String redeemerActionName(RedeemerAction action) {
    return switch (action) {
      case CANCEL -> "cancel";
      case FULL_MATCH -> "full_match";
      case UNKNOWN -> "unknown";
      case MALFORMED -> "malformed";
    };
  }

  public record Summary(
      long credentialMatches,
      long wrongAddress,
      long orderCandidates,
      long v1Orders,
      long v11Orders,
      long unspentOrders,
      long spentOrders,
      long datumNone,
      long datumHash,
      long datumInline,
      long nativeAssetOrders,
      long spentWithRedeemer,
      long spentWithoutRedeemer,
      long cancelRedeemers,
      long fullMatchRedeemers,
      long unknownRedeemers,
      long malformedRedeemers,
      List<CandidateExample> orderExamples,
      List<CandidateExample> spentOrderExamples,
      List<CandidateExample> spentWithoutRedeemerExamples,
      List<CandidateExample> cancelRedeemerExamples,
      List<CandidateExample> fullMatchRedeemerExamples,
      List<CandidateExample> unknownRedeemerExamples,
      List<CandidateExample> malformedRedeemerExamples,
      List<CandidateExample> wrongAddressExamples) {

    public Summary {
      orderExamples = List.copyOf(orderExamples);
      spentOrderExamples = List.copyOf(spentOrderExamples);
      spentWithoutRedeemerExamples = List.copyOf(spentWithoutRedeemerExamples);
      cancelRedeemerExamples = List.copyOf(cancelRedeemerExamples);
      fullMatchRedeemerExamples = List.copyOf(fullMatchRedeemerExamples);
      unknownRedeemerExamples = List.copyOf(unknownRedeemerExamples);
      malformedRedeemerExamples = List.copyOf(malformedRedeemerExamples);
      wrongAddressExamples = List.copyOf(wrongAddressExamples);
    }

    public String toJson() {
      return toJson("complete");
    }

    String toJson(String status) {
      return Json.obj()
          .str("status", status)
          .str("dex", Dex.MUESLISWAP_ORDERBOOK.name())
          .str("order_v1_credential", MuesliSwapOrderBook.ORDER_V1_CRED_HEX)
          .str("order_v1_1_credential", MuesliSwapOrderBook.ORDER_V1_1_CRED_HEX)
          .num("credential_matches", credentialMatches)
          .num("wrong_address", wrongAddress)
          .num("order_candidates", orderCandidates)
          .raw("versions", Json.obj().num("v1", v1Orders).num("v1_1", v11Orders).build())
          .raw(
              "spend_status",
              Json.obj()
                  .num("unspent", unspentOrders)
                  .num("spent", spentOrders)
                  .num("spent_with_redeemer", spentWithRedeemer)
                  .num("spent_without_redeemer", spentWithoutRedeemer)
                  .build())
          .raw(
              "redeemers",
              Json.obj()
                  .num("cancel", cancelRedeemers)
                  .num("full_match", fullMatchRedeemers)
                  .num("unknown", unknownRedeemers)
                  .num("malformed", malformedRedeemers)
                  .build())
          .raw(
              "datum",
              Json.obj()
                  .num("none", datumNone)
                  .num("hash", datumHash)
                  .num("inline", datumInline)
                  .build())
          .num("native_asset_orders", nativeAssetOrders)
          .raw(
              "examples",
              Json.obj()
                  .raw("orders", examplesJson(orderExamples))
                  .raw("spent_orders", examplesJson(spentOrderExamples))
                  .raw("spent_without_redeemer", examplesJson(spentWithoutRedeemerExamples))
                  .raw("cancel_redeemers", examplesJson(cancelRedeemerExamples))
                  .raw("full_match_redeemers", examplesJson(fullMatchRedeemerExamples))
                  .raw("unknown_redeemers", examplesJson(unknownRedeemerExamples))
                  .raw("malformed_redeemers", examplesJson(malformedRedeemerExamples))
                  .raw("wrong_addresses", examplesJson(wrongAddressExamples))
                  .build())
          .build();
    }
  }

  public static boolean hasSpentOrder(Summary summary) {
    return summary.spentOrders() > 0;
  }

  public static boolean hasFullMatchRedeemer(Summary summary) {
    return summary.fullMatchRedeemers() > 0;
  }

  public static boolean hasCancelRedeemer(Summary summary) {
    return summary.cancelRedeemers() > 0;
  }
}
