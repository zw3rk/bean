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
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.cnt.PlutusData;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Credential;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Consumer;

/** Local audit for finding GeniusYield order-book config and execution candidates. */
public final class GeniusYieldOrderBookAudit {

  private static final HexFormat HEX = HexFormat.of();
  private static final int MAX_EXAMPLES = 5;
  static final String CONFIG_V1_CRED_HEX =
      "443796e89785a60a2df3a6673f95345fd1c034b1facfe367af1615fe";
  static final String CONFIG_V1_1_CRED_HEX =
      "b00b36f9f0309b0313bfd990e7c2de58d5c16b61d8d483e61897d029";
  static final String REFERENCE_CRED_HEX =
      "51936f3c98a04b6609aa9b5c832ba1182cf43a58e534fcc05db09d69";
  static final String V2_ORDER_SPEND_CRED_HEX =
      "b3d5336486b95c0111e21acb79b03363f33313c03b0cf82b9d0a71f4";
  static final String V2_ORDER_MINT_HASH =
      "757fbf9389a9d65b5a6d5174614080afa6007e43614bf990fc2404b2";
  static final String V2_STAKE_CANCEL_HASH =
      "bdbd054ac6fdc478fdaa42952214752183dd99defed59be2c29cc4cf";
  static final String V2_STAKE_FILL_HASH =
      "4cdd598594717af96c8629a43f87538b664a9997bd078e45b64a3bf8";
  static final String REF_NFT_POLICY =
      "fae686ea8f21d567841d703dea4d4221c2af071a6f2b433ff07c0af2";
  static final String REF_NFT_V1_NAME =
      "4aff78908ef2dce98bfe435fb3fd2529747b1c4564dff5adebedf4e46d0fc63d";
  static final String REF_NFT_V1_1_NAME =
      "682fd5d4b0d834a3aa219880fa193869b946ffb80dba5532abca0910c55ad5cd";

  private static final List<String> PAYMENT_CREDENTIALS =
      List.of(
          CONFIG_V1_CRED_HEX, CONFIG_V1_1_CRED_HEX, REFERENCE_CRED_HEX, V2_ORDER_SPEND_CRED_HEX);

  private GeniusYieldOrderBookAudit() {}

  /**
   * Scan the index for source-pinned GeniusYield config/reference and V2 order-spend credentials.
   */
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
      for (String credential : PAYMENT_CREDENTIALS) {
        offHeap.forEachMatchByPaymentCredential(scriptCredential(credential), accept);
      }
      Summary summary = acc.summary();
      progress.accept(summary);
      return summary;
    }
    for (String credential : PAYMENT_CREDENTIALS) {
      index.matchesByPaymentCredential(scriptCredential(credential)).forEach(accept);
    }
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

  private static Credential scriptCredential(String hex) {
    return Credential.scriptHash(HEX.parseHex(hex));
  }

  private static final class Accumulator {
    private final GeniusYieldConfigDecoder configDecoder = new GeniusYieldConfigDecoder();
    private long credentialMatches;
    private long wrongAddress;
    private long configCandidates;
    private long configV1;
    private long configV11;
    private long configDecoded;
    private long configMissingInlineDatum;
    private long configMalformedDatum;
    private long configWrongRefNft;
    private long referenceCandidates;
    private long referenceUnspent;
    private long referenceSpent;
    private long orderCandidates;
    private long v2OrderSpendCandidates;
    private long unspentOrders;
    private long spentOrders;
    private long datumNone;
    private long datumHash;
    private long datumInline;
    private long nativeAssetOrders;
    private long spentWithRedeemer;
    private long spentWithoutRedeemer;
    private long cancelRedeemers;
    private long fillRedeemers;
    private long unknownRedeemers;
    private long malformedRedeemers;
    private final List<CandidateExample> configExamples = new ArrayList<>();
    private final List<CandidateExample> decodedConfigExamples = new ArrayList<>();
    private final List<CandidateExample> missingInlineConfigExamples = new ArrayList<>();
    private final List<CandidateExample> malformedConfigExamples = new ArrayList<>();
    private final List<CandidateExample> wrongRefNftConfigExamples = new ArrayList<>();
    private final List<CandidateExample> referenceExamples = new ArrayList<>();
    private final List<CandidateExample> orderExamples = new ArrayList<>();
    private final List<CandidateExample> spentOrderExamples = new ArrayList<>();
    private final List<CandidateExample> spentWithoutRedeemerExamples = new ArrayList<>();
    private final List<CandidateExample> cancelRedeemerExamples = new ArrayList<>();
    private final List<CandidateExample> fillRedeemerExamples = new ArrayList<>();
    private final List<CandidateExample> unknownRedeemerExamples = new ArrayList<>();
    private final List<CandidateExample> malformedRedeemerExamples = new ArrayList<>();
    private final List<CandidateExample> wrongAddressExamples = new ArrayList<>();

    private void accept(Match match) {
      credentialMatches++;
      switch (surfaceOf(match)) {
        case CONFIG_V1 -> acceptConfig(match, "v1", refNft(REF_NFT_V1_NAME));
        case CONFIG_V1_1 -> acceptConfig(match, "v1.1", refNft(REF_NFT_V1_1_NAME));
        case REFERENCE -> acceptReference(match);
        case V2_ORDER_SPEND -> acceptOrder(match);
        case UNKNOWN -> {
          wrongAddress++;
          capture(wrongAddressExamples, CandidateExample.of(match, "unknown", null, null, null));
        }
      }
    }

    private void acceptConfig(Match match, String version, AssetId expectedRefNft) {
      configCandidates++;
      capture(configExamples, CandidateExample.of(match, "config", version, "candidate", null));
      if ("v1".equals(version)) {
        configV1++;
      } else {
        configV11++;
      }
      if (match.datum().kind() != Match.DatumRef.Kind.INLINE) {
        configMissingInlineDatum++;
        capture(
            missingInlineConfigExamples,
            CandidateExample.of(match, "config", version, "missing_inline_datum", null));
        return;
      }
      byte[] inline = match.datum().inline();
      if (configDecoder.decode(inline).isEmpty()) {
        configMalformedDatum++;
        capture(
            malformedConfigExamples,
            CandidateExample.of(match, "config", version, "malformed_datum", null));
      } else if (configDecoder.decode(inline, match.assets(), expectedRefNft).isPresent()) {
        configDecoded++;
        capture(
            decodedConfigExamples, CandidateExample.of(match, "config", version, "decoded", null));
      } else {
        configWrongRefNft++;
        capture(
            wrongRefNftConfigExamples,
            CandidateExample.of(match, "config", version, "wrong_ref_nft", null));
      }
    }

    private void acceptReference(Match match) {
      referenceCandidates++;
      capture(referenceExamples, CandidateExample.of(match, "reference", null, null, null));
      if (match.isUnspent()) {
        referenceUnspent++;
      } else {
        referenceSpent++;
      }
    }

    private void acceptOrder(Match match) {
      orderCandidates++;
      v2OrderSpendCandidates++;
      capture(orderExamples, CandidateExample.of(match, "v2_order_spend", "v2", null, null));
      if (match.isUnspent()) {
        unspentOrders++;
      } else {
        spentOrders++;
        capture(spentOrderExamples, CandidateExample.of(match, "v2_order_spend", "v2", null, null));
        byte[] redeemer = match.spentAt().redeemer();
        if (redeemer != null) {
          spentWithRedeemer++;
          RedeemerAction action = redeemerAction(redeemer);
          switch (action) {
            case CANCEL -> {
              cancelRedeemers++;
              capture(
                  cancelRedeemerExamples,
                  CandidateExample.of(match, "v2_order_spend", "v2", null, action));
            }
            case FILL -> {
              fillRedeemers++;
              capture(
                  fillRedeemerExamples,
                  CandidateExample.of(match, "v2_order_spend", "v2", null, action));
            }
            case UNKNOWN -> {
              unknownRedeemers++;
              capture(
                  unknownRedeemerExamples,
                  CandidateExample.of(match, "v2_order_spend", "v2", null, action));
            }
            case MALFORMED -> {
              malformedRedeemers++;
              capture(
                  malformedRedeemerExamples,
                  CandidateExample.of(match, "v2_order_spend", "v2", null, action));
            }
          }
        } else {
          spentWithoutRedeemer++;
          capture(
              spentWithoutRedeemerExamples,
              CandidateExample.of(match, "v2_order_spend", "v2", null, null));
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
    }

    private Summary summary() {
      return new Summary(
          credentialMatches,
          wrongAddress,
          configCandidates,
          configV1,
          configV11,
          configDecoded,
          configMissingInlineDatum,
          configMalformedDatum,
          configWrongRefNft,
          referenceCandidates,
          referenceUnspent,
          referenceSpent,
          orderCandidates,
          v2OrderSpendCandidates,
          unspentOrders,
          spentOrders,
          datumNone,
          datumHash,
          datumInline,
          nativeAssetOrders,
          spentWithRedeemer,
          spentWithoutRedeemer,
          cancelRedeemers,
          fillRedeemers,
          unknownRedeemers,
          malformedRedeemers,
          configExamples,
          decodedConfigExamples,
          missingInlineConfigExamples,
          malformedConfigExamples,
          wrongRefNftConfigExamples,
          referenceExamples,
          orderExamples,
          spentOrderExamples,
          spentWithoutRedeemerExamples,
          cancelRedeemerExamples,
          fillRedeemerExamples,
          unknownRedeemerExamples,
          malformedRedeemerExamples,
          wrongAddressExamples);
    }
  }

  private enum Surface {
    CONFIG_V1,
    CONFIG_V1_1,
    REFERENCE,
    V2_ORDER_SPEND,
    UNKNOWN
  }

  private enum RedeemerAction {
    CANCEL,
    FILL,
    UNKNOWN,
    MALFORMED
  }

  private static Surface surfaceOf(Match match) {
    return CardanoAddress.paymentCredentialHex(match.address())
        .map(
            credential ->
                switch (credential) {
                  case CONFIG_V1_CRED_HEX -> Surface.CONFIG_V1;
                  case CONFIG_V1_1_CRED_HEX -> Surface.CONFIG_V1_1;
                  case REFERENCE_CRED_HEX -> Surface.REFERENCE;
                  case V2_ORDER_SPEND_CRED_HEX -> Surface.V2_ORDER_SPEND;
                  default -> Surface.UNKNOWN;
                })
        .orElse(Surface.UNKNOWN);
  }

  private static RedeemerAction redeemerAction(byte[] raw) {
    try {
      PlutusData data = PlutusData.decode(raw);
      if (!(data instanceof PlutusData.Constr c)) {
        return RedeemerAction.MALFORMED;
      }
      if (c.alternative() == 0) {
        return RedeemerAction.CANCEL;
      }
      if (c.alternative() == 1) {
        return RedeemerAction.FILL;
      }
      return RedeemerAction.UNKNOWN;
    } catch (RuntimeException e) {
      return RedeemerAction.MALFORMED;
    }
  }

  static AssetId refNft(String assetNameHex) {
    return new AssetId(HEX.parseHex(REF_NFT_POLICY), HEX.parseHex(assetNameHex));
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
      String surface,
      String version,
      String outcome,
      String datum,
      boolean spent,
      String spendingTxId,
      Long spendSlot,
      Long spendInputIndex,
      boolean nativeAssets,
      String redeemerAction) {

    private static CandidateExample of(
        Match match, String surface, String version, String outcome, RedeemerAction action) {
      Match.Spend spend = match.spentAt();
      return new CandidateExample(
          match.ref().toString(),
          match.ref().txIdHex(),
          match.ref().index(),
          match.createdAt().slot(),
          surface,
          version,
          outcome,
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
              .str("surface", surface)
              .str("version", version)
              .str("outcome", outcome)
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
      case FILL -> "fill";
      case UNKNOWN -> "unknown";
      case MALFORMED -> "malformed";
    };
  }

  public record Summary(
      long credentialMatches,
      long wrongAddress,
      long configCandidates,
      long configV1,
      long configV11,
      long configDecoded,
      long configMissingInlineDatum,
      long configMalformedDatum,
      long configWrongRefNft,
      long referenceCandidates,
      long referenceUnspent,
      long referenceSpent,
      long orderCandidates,
      long v2OrderSpendCandidates,
      long unspentOrders,
      long spentOrders,
      long datumNone,
      long datumHash,
      long datumInline,
      long nativeAssetOrders,
      long spentWithRedeemer,
      long spentWithoutRedeemer,
      long cancelRedeemers,
      long fillRedeemers,
      long unknownRedeemers,
      long malformedRedeemers,
      List<CandidateExample> configExamples,
      List<CandidateExample> decodedConfigExamples,
      List<CandidateExample> missingInlineConfigExamples,
      List<CandidateExample> malformedConfigExamples,
      List<CandidateExample> wrongRefNftConfigExamples,
      List<CandidateExample> referenceExamples,
      List<CandidateExample> orderExamples,
      List<CandidateExample> spentOrderExamples,
      List<CandidateExample> spentWithoutRedeemerExamples,
      List<CandidateExample> cancelRedeemerExamples,
      List<CandidateExample> fillRedeemerExamples,
      List<CandidateExample> unknownRedeemerExamples,
      List<CandidateExample> malformedRedeemerExamples,
      List<CandidateExample> wrongAddressExamples) {

    public Summary {
      configExamples = List.copyOf(configExamples);
      decodedConfigExamples = List.copyOf(decodedConfigExamples);
      missingInlineConfigExamples = List.copyOf(missingInlineConfigExamples);
      malformedConfigExamples = List.copyOf(malformedConfigExamples);
      wrongRefNftConfigExamples = List.copyOf(wrongRefNftConfigExamples);
      referenceExamples = List.copyOf(referenceExamples);
      orderExamples = List.copyOf(orderExamples);
      spentOrderExamples = List.copyOf(spentOrderExamples);
      spentWithoutRedeemerExamples = List.copyOf(spentWithoutRedeemerExamples);
      cancelRedeemerExamples = List.copyOf(cancelRedeemerExamples);
      fillRedeemerExamples = List.copyOf(fillRedeemerExamples);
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
          .str("dex", Dex.GENIUSYIELD.name())
          .str("config_v1_credential", CONFIG_V1_CRED_HEX)
          .str("config_v1_1_credential", CONFIG_V1_1_CRED_HEX)
          .str("reference_credential", REFERENCE_CRED_HEX)
          .str("v2_order_spend_credential", V2_ORDER_SPEND_CRED_HEX)
          .str("v2_order_mint_hash", V2_ORDER_MINT_HASH)
          .str("v2_stake_cancel_hash", V2_STAKE_CANCEL_HASH)
          .str("v2_stake_fill_hash", V2_STAKE_FILL_HASH)
          .bool("v1_v1_1_order_credentials_verified", false)
          .num("credential_matches", credentialMatches)
          .num("wrong_address", wrongAddress)
          .raw(
              "config",
              Json.obj()
                  .num("candidates", configCandidates)
                  .num("v1", configV1)
                  .num("v1_1", configV11)
                  .num("decoded", configDecoded)
                  .num("missing_inline_datum", configMissingInlineDatum)
                  .num("malformed_datum", configMalformedDatum)
                  .num("wrong_ref_nft", configWrongRefNft)
                  .build())
          .raw(
              "references",
              Json.obj()
                  .num("candidates", referenceCandidates)
                  .num("unspent", referenceUnspent)
                  .num("spent", referenceSpent)
                  .build())
          .raw(
              "orders",
              Json.obj()
                  .num("candidates", orderCandidates)
                  .num("v2_order_spend", v2OrderSpendCandidates)
                  .num("unspent", unspentOrders)
                  .num("spent", spentOrders)
                  .num("native_asset_orders", nativeAssetOrders)
                  .build())
          .raw(
              "order_datum",
              Json.obj()
                  .num("none", datumNone)
                  .num("hash", datumHash)
                  .num("inline", datumInline)
                  .build())
          .raw(
              "order_redeemers",
              Json.obj()
                  .num("spent_with_redeemer", spentWithRedeemer)
                  .num("spent_without_redeemer", spentWithoutRedeemer)
                  .num("cancel", cancelRedeemers)
                  .num("fill", fillRedeemers)
                  .num("unknown", unknownRedeemers)
                  .num("malformed", malformedRedeemers)
                  .build())
          .raw(
              "examples",
              Json.obj()
                  .raw("configs", examplesJson(configExamples))
                  .raw("decoded_configs", examplesJson(decodedConfigExamples))
                  .raw("missing_inline_configs", examplesJson(missingInlineConfigExamples))
                  .raw("malformed_configs", examplesJson(malformedConfigExamples))
                  .raw("wrong_ref_nft_configs", examplesJson(wrongRefNftConfigExamples))
                  .raw("references", examplesJson(referenceExamples))
                  .raw("orders", examplesJson(orderExamples))
                  .raw("spent_orders", examplesJson(spentOrderExamples))
                  .raw("spent_without_redeemer", examplesJson(spentWithoutRedeemerExamples))
                  .raw("cancel_redeemers", examplesJson(cancelRedeemerExamples))
                  .raw("fill_redeemers", examplesJson(fillRedeemerExamples))
                  .raw("unknown_redeemers", examplesJson(unknownRedeemerExamples))
                  .raw("malformed_redeemers", examplesJson(malformedRedeemerExamples))
                  .raw("wrong_addresses", examplesJson(wrongAddressExamples))
                  .build())
          .build();
    }
  }

  public static boolean hasDecodedConfig(Summary summary) {
    return summary.configDecoded() > 0;
  }

  public static boolean hasOrderCandidate(Summary summary) {
    return summary.orderCandidates() > 0;
  }

  public static boolean hasSpentOrder(Summary summary) {
    return summary.spentOrders() > 0;
  }

  public static boolean hasFillRedeemer(Summary summary) {
    return summary.fillRedeemers() > 0;
  }

  public static boolean hasCancelRedeemer(Summary summary) {
    return summary.cancelRedeemers() > 0;
  }
}
