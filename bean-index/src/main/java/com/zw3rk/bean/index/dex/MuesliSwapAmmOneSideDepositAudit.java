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
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.ledger.conway.Credential;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.Map;

/** Local audit for finding real MuesliSwap AMM OneSideDeposit batch-order candidates. */
public final class MuesliSwapAmmOneSideDepositAudit {

  private static final HexFormat HEX = HexFormat.of();
  private static final MuesliSwapAmm DEF = new MuesliSwapAmm();
  private static final Credential BATCH_ORDER_CREDENTIAL =
      Credential.scriptHash(HEX.parseHex(MuesliSwapAmm.BATCH_ORDER_CRED_HEX));

  private MuesliSwapAmmOneSideDepositAudit() {}

  /** Scan the index for source-pinned MuesliSwap AMM batch-order script outputs. */
  public static Summary scan(QueryIndex index) {
    if (index instanceof OffHeapIndex offHeap) {
      Accumulator acc = new Accumulator();
      offHeap.forEachMatchByPaymentCredential(BATCH_ORDER_CREDENTIAL, acc::accept);
      return acc.summary();
    }
    return scan(index.matchesByPaymentCredential(BATCH_ORDER_CREDENTIAL));
  }

  static Summary scan(Iterable<Match> matches) {
    Accumulator acc = new Accumulator();
    for (Match match : matches) {
      acc.accept(match);
    }
    return acc.summary();
  }

  private static final class Accumulator {
    private final EnumMap<MuesliSwapAmm.BatchOrderStep, Long> steps =
        new EnumMap<>(MuesliSwapAmm.BatchOrderStep.class);
    private long credentialMatches;
    private long wrongAddress;
    private long batchOrderCandidates;
    private long unspentBatchOrders;
    private long spentBatchOrders;
    private long malformedBatchOrders;
    private long unspentOneSideDeposits;
    private long spentOneSideDeposits;

    private void accept(Match match) {
      credentialMatches++;
      if (!DEF.isOrderAddress(match.address())) {
        wrongAddress++;
        return;
      }
      batchOrderCandidates++;
      if (match.isUnspent()) {
        unspentBatchOrders++;
      } else {
        spentBatchOrders++;
      }
      DEF.batchOrderStepOf(match.address(), inlineDatum(match))
          .ifPresentOrElse(
              step -> {
                steps.merge(step, 1L, Long::sum);
                if (step == MuesliSwapAmm.BatchOrderStep.ONE_SIDE_DEPOSIT) {
                  if (match.isUnspent()) {
                    unspentOneSideDeposits++;
                  } else {
                    spentOneSideDeposits++;
                  }
                }
              },
              () -> malformedBatchOrders++);
    }

    private Summary summary() {
      return new Summary(
          credentialMatches,
          wrongAddress,
          batchOrderCandidates,
          unspentBatchOrders,
          spentBatchOrders,
          malformedBatchOrders,
          count(MuesliSwapAmm.BatchOrderStep.DEPOSIT),
          count(MuesliSwapAmm.BatchOrderStep.WITHDRAW),
          count(MuesliSwapAmm.BatchOrderStep.ONE_SIDE_DEPOSIT),
          unspentOneSideDeposits,
          spentOneSideDeposits);
    }

    private long count(MuesliSwapAmm.BatchOrderStep step) {
      return steps.getOrDefault(step, 0L);
    }
  }

  private static byte[] inlineDatum(Match match) {
    return match.datum().kind() == Match.DatumRef.Kind.INLINE ? match.datum().inline() : null;
  }

  public record Summary(
      long credentialMatches,
      long wrongAddress,
      long batchOrderCandidates,
      long unspentBatchOrders,
      long spentBatchOrders,
      long malformedBatchOrders,
      long deposits,
      long withdraws,
      long oneSideDeposits,
      long unspentOneSideDeposits,
      long spentOneSideDeposits) {

    public String toJson() {
      return Json.obj()
          .str("dex", Dex.MUESLISWAP_AMM.name())
          .str("batch_order_credential", MuesliSwapAmm.BATCH_ORDER_CRED_HEX)
          .num("credential_matches", credentialMatches)
          .num("wrong_address", wrongAddress)
          .num("batch_order_candidates", batchOrderCandidates)
          .num("unspent_batch_orders", unspentBatchOrders)
          .num("spent_batch_orders", spentBatchOrders)
          .num("malformed_batch_orders", malformedBatchOrders)
          .raw(
              "steps",
              Json.obj()
                  .num("deposit", deposits)
                  .num("withdraw", withdraws)
                  .num("one_side_deposit", oneSideDeposits)
                  .num("unspent_one_side_deposit", unspentOneSideDeposits)
                  .num("spent_one_side_deposit", spentOneSideDeposits)
                  .build())
          .build();
    }
  }

  public static boolean hasOneSideDeposit(Summary summary) {
    return summary.oneSideDeposits() > 0;
  }
}
