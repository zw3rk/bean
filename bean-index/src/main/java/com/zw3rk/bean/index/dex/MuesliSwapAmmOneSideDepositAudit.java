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
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.cnt.PlutusData;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.ledger.conway.Credential;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Consumer;

/** Local audit for finding real MuesliSwap AMM OneSideDeposit batch-order candidates. */
public final class MuesliSwapAmmOneSideDepositAudit {

  private static final HexFormat HEX = HexFormat.of();
  private static final int MAX_EXAMPLES = 5;
  private static final MuesliSwapAmm DEF = new MuesliSwapAmm();
  private static final Credential BATCH_ORDER_CREDENTIAL =
      Credential.scriptHash(HEX.parseHex(MuesliSwapAmm.BATCH_ORDER_CRED_HEX));

  private MuesliSwapAmmOneSideDepositAudit() {}

  /** Scan the index for source-pinned MuesliSwap AMM batch-order script outputs. */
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
      offHeap.forEachMatchByPaymentCredential(BATCH_ORDER_CREDENTIAL, accept);
      Summary summary = acc.summary();
      progress.accept(summary);
      return summary;
    }
    index.matchesByPaymentCredential(BATCH_ORDER_CREDENTIAL).forEach(accept);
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
    private final List<CandidateExample> batchOrderExamples = new ArrayList<>();
    private final List<CandidateExample> spentBatchOrderExamples = new ArrayList<>();
    private final List<CandidateExample> depositExamples = new ArrayList<>();
    private final List<CandidateExample> withdrawExamples = new ArrayList<>();
    private final List<CandidateExample> oneSideDepositExamples = new ArrayList<>();
    private final List<CandidateExample> unspentOneSideDepositExamples = new ArrayList<>();
    private final List<CandidateExample> spentOneSideDepositExamples = new ArrayList<>();
    private final List<CandidateExample> malformedBatchOrderExamples = new ArrayList<>();
    private final List<CandidateExample> wrongAddressExamples = new ArrayList<>();

    private void accept(Match match) {
      credentialMatches++;
      if (!DEF.isOrderAddress(match.address())) {
        wrongAddress++;
        capture(wrongAddressExamples, CandidateExample.of(match, "wrong_address"));
        return;
      }
      batchOrderCandidates++;
      capture(batchOrderExamples, CandidateExample.of(match, "candidate"));
      if (match.isUnspent()) {
        unspentBatchOrders++;
      } else {
        spentBatchOrders++;
        capture(spentBatchOrderExamples, CandidateExample.of(match, "candidate"));
      }
      DEF.batchOrderStepOf(match.address(), inlineDatum(match))
          .ifPresentOrElse(
              step -> {
                String stepClass = stepName(step);
                steps.merge(step, 1L, Long::sum);
                capture(stepExamples(step), CandidateExample.of(match, stepClass));
                if (step == MuesliSwapAmm.BatchOrderStep.ONE_SIDE_DEPOSIT) {
                  if (match.isUnspent()) {
                    unspentOneSideDeposits++;
                    capture(unspentOneSideDepositExamples, CandidateExample.of(match, stepClass));
                  } else {
                    spentOneSideDeposits++;
                    capture(spentOneSideDepositExamples, CandidateExample.of(match, stepClass));
                  }
                }
              },
              () -> {
                malformedBatchOrders++;
                capture(malformedBatchOrderExamples, CandidateExample.of(match, "malformed"));
              });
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
          spentOneSideDeposits,
          batchOrderExamples,
          spentBatchOrderExamples,
          depositExamples,
          withdrawExamples,
          oneSideDepositExamples,
          unspentOneSideDepositExamples,
          spentOneSideDepositExamples,
          malformedBatchOrderExamples,
          wrongAddressExamples);
    }

    private long count(MuesliSwapAmm.BatchOrderStep step) {
      return steps.getOrDefault(step, 0L);
    }

    private List<CandidateExample> stepExamples(MuesliSwapAmm.BatchOrderStep step) {
      return switch (step) {
        case DEPOSIT -> depositExamples;
        case WITHDRAW -> withdrawExamples;
        case ONE_SIDE_DEPOSIT -> oneSideDepositExamples;
      };
    }
  }

  private static byte[] inlineDatum(Match match) {
    return match.datum().kind() == Match.DatumRef.Kind.INLINE ? match.datum().inline() : null;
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
      String stepClass,
      String datum,
      String datumHash,
      boolean spent,
      String spendingTxId,
      Long spendSlot,
      Long spendInputIndex,
      boolean nativeAssets,
      String redeemer,
      String redeemerHash,
      String redeemerClass) {

    private static CandidateExample of(Match match, String stepClass) {
      Match.Spend spend = match.spentAt();
      byte[] redeemer = spend == null ? null : spend.redeemer();
      return new CandidateExample(
          match.ref().toString(),
          match.ref().txIdHex(),
          match.ref().index(),
          match.createdAt().slot(),
          stepClass,
          datumKind(match),
          MuesliSwapAmmOneSideDepositAudit.datumHash(match),
          spend != null,
          spend == null ? null : HEX.formatHex(spend.spendingTxId()),
          spend == null ? null : spend.point().slot(),
          spend == null ? null : spend.inputIndex(),
          !match.assets().isEmpty(),
          redeemer == null ? "none" : "present",
          redeemer == null ? null : HEX.formatHex(Blake2b.hash256(redeemer)),
          MuesliSwapAmmOneSideDepositAudit.redeemerClass(redeemer));
    }

    private String toJson() {
      Json.Obj obj =
          Json.obj()
              .str("ref", ref)
              .str("tx_id", txId)
              .num("output_index", outputIndex)
              .num("created_slot", createdSlot)
              .str("step_class", stepClass)
              .str("datum", datum)
              .str("datum_hash", datumHash)
              .bool("spent", spent)
              .bool("native_assets", nativeAssets)
              .str("redeemer", redeemer);
      if (spendingTxId != null) {
        obj.str("spending_tx_id", spendingTxId)
            .num("spend_slot", spendSlot)
            .num("spend_input_index", spendInputIndex);
      }
      if (redeemerHash != null) {
        obj.str("redeemer_hash", redeemerHash).str("redeemer_class", redeemerClass);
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

  private static String datumHash(Match match) {
    byte[] hash = match.datum().hash();
    return hash == null ? null : HEX.formatHex(hash);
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

  private static String stepName(MuesliSwapAmm.BatchOrderStep step) {
    return switch (step) {
      case DEPOSIT -> "deposit";
      case WITHDRAW -> "withdraw";
      case ONE_SIDE_DEPOSIT -> "one_side_deposit";
    };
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
      long spentOneSideDeposits,
      List<CandidateExample> batchOrderExamples,
      List<CandidateExample> spentBatchOrderExamples,
      List<CandidateExample> depositExamples,
      List<CandidateExample> withdrawExamples,
      List<CandidateExample> oneSideDepositExamples,
      List<CandidateExample> unspentOneSideDepositExamples,
      List<CandidateExample> spentOneSideDepositExamples,
      List<CandidateExample> malformedBatchOrderExamples,
      List<CandidateExample> wrongAddressExamples) {

    public Summary {
      batchOrderExamples = List.copyOf(batchOrderExamples);
      spentBatchOrderExamples = List.copyOf(spentBatchOrderExamples);
      depositExamples = List.copyOf(depositExamples);
      withdrawExamples = List.copyOf(withdrawExamples);
      oneSideDepositExamples = List.copyOf(oneSideDepositExamples);
      unspentOneSideDepositExamples = List.copyOf(unspentOneSideDepositExamples);
      spentOneSideDepositExamples = List.copyOf(spentOneSideDepositExamples);
      malformedBatchOrderExamples = List.copyOf(malformedBatchOrderExamples);
      wrongAddressExamples = List.copyOf(wrongAddressExamples);
    }

    public String toJson() {
      return toJson("complete");
    }

    String toJson(String status) {
      return Json.obj()
          .str("status", status)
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
          .raw(
              "examples",
              Json.obj()
                  .raw("batch_orders", examplesJson(batchOrderExamples))
                  .raw("spent_batch_orders", examplesJson(spentBatchOrderExamples))
                  .raw("deposits", examplesJson(depositExamples))
                  .raw("withdraws", examplesJson(withdrawExamples))
                  .raw("one_side_deposits", examplesJson(oneSideDepositExamples))
                  .raw("unspent_one_side_deposits", examplesJson(unspentOneSideDepositExamples))
                  .raw("spent_one_side_deposits", examplesJson(spentOneSideDepositExamples))
                  .raw("malformed_batch_orders", examplesJson(malformedBatchOrderExamples))
                  .raw("wrong_addresses", examplesJson(wrongAddressExamples))
                  .build())
          .build();
    }
  }

  public static boolean hasOneSideDeposit(Summary summary) {
    return summary.oneSideDeposits() > 0;
  }
}
