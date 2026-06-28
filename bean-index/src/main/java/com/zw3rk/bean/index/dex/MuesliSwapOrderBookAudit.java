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

import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.OffHeapIndex;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.cnt.PlutusData;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.ledger.conway.Credential;
import java.util.HexFormat;

/** Local audit for finding real MuesliSwap order-book fill/cancel candidates. */
public final class MuesliSwapOrderBookAudit {

  private static final HexFormat HEX = HexFormat.of();
  private static final MuesliSwapOrderBook DEF = new MuesliSwapOrderBook();
  private static final Credential ORDER_V1_CREDENTIAL =
      Credential.scriptHash(HEX.parseHex(MuesliSwapOrderBook.ORDER_V1_CRED_HEX));
  private static final Credential ORDER_V1_1_CREDENTIAL =
      Credential.scriptHash(HEX.parseHex(MuesliSwapOrderBook.ORDER_V1_1_CRED_HEX));

  private MuesliSwapOrderBookAudit() {}

  /** Scan the index for source-pinned MuesliSwap V1/V1.1 order script outputs. */
  public static Summary scan(QueryIndex index) {
    Accumulator acc = new Accumulator();
    if (index instanceof OffHeapIndex offHeap) {
      offHeap.forEachMatchByPaymentCredential(ORDER_V1_CREDENTIAL, acc::accept);
      offHeap.forEachMatchByPaymentCredential(ORDER_V1_1_CREDENTIAL, acc::accept);
      return acc.summary();
    }
    index.matchesByPaymentCredential(ORDER_V1_CREDENTIAL).forEach(acc::accept);
    index.matchesByPaymentCredential(ORDER_V1_1_CREDENTIAL).forEach(acc::accept);
    return acc.summary();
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

    private void accept(Match match) {
      credentialMatches++;
      DEF.orderVersionOf(match.address())
          .ifPresentOrElse(
              version -> {
                orderCandidates++;
                if ("v1".equals(version)) {
                  v1Orders++;
                } else if ("v1.1".equals(version)) {
                  v11Orders++;
                }
                if (match.isUnspent()) {
                  unspentOrders++;
                } else {
                  spentOrders++;
                  byte[] redeemer = match.spentAt().redeemer();
                  if (redeemer != null) {
                    spentWithRedeemer++;
                    switch (redeemerAction(redeemer)) {
                      case CANCEL -> cancelRedeemers++;
                      case FULL_MATCH -> fullMatchRedeemers++;
                      case UNKNOWN -> unknownRedeemers++;
                      case MALFORMED -> malformedRedeemers++;
                    }
                  } else {
                    spentWithoutRedeemer++;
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
              () -> wrongAddress++);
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
          malformedRedeemers);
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
      long malformedRedeemers) {

    public String toJson() {
      return Json.obj()
          .str("dex", Dex.MUESLISWAP_ORDERBOOK.name())
          .str("order_v1_credential", MuesliSwapOrderBook.ORDER_V1_CRED_HEX)
          .str("order_v1_1_credential", MuesliSwapOrderBook.ORDER_V1_1_CRED_HEX)
          .num("credential_matches", credentialMatches)
          .num("wrong_address", wrongAddress)
          .num("order_candidates", orderCandidates)
          .raw(
              "versions",
              Json.obj().num("v1", v1Orders).num("v1_1", v11Orders).build())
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
              Json.obj().num("none", datumNone).num("hash", datumHash).num("inline", datumInline).build())
          .num("native_asset_orders", nativeAssetOrders)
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
