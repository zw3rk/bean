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
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.cnt.PlutusData;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Credential;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;

/** Local audit for finding GeniusYield order-book config and execution candidates. */
public final class GeniusYieldOrderBookAudit {

  private static final HexFormat HEX = HexFormat.of();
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
  private static final String REF_NFT_POLICY =
      "fae686ea8f21d567841d703dea4d4221c2af071a6f2b433ff07c0af2";
  private static final String REF_NFT_V1_NAME =
      "4aff78908ef2dce98bfe435fb3fd2529747b1c4564dff5adebedf4e46d0fc63d";
  private static final String REF_NFT_V1_1_NAME =
      "682fd5d4b0d834a3aa219880fa193869b946ffb80dba5532abca0910c55ad5cd";

  private static final List<String> PAYMENT_CREDENTIALS =
      List.of(CONFIG_V1_CRED_HEX, CONFIG_V1_1_CRED_HEX, REFERENCE_CRED_HEX, V2_ORDER_SPEND_CRED_HEX);

  private GeniusYieldOrderBookAudit() {}

  /** Scan the index for source-pinned GeniusYield config/reference and V2 order-spend credentials. */
  public static Summary scan(QueryIndex index) {
    Accumulator acc = new Accumulator();
    if (index instanceof OffHeapIndex offHeap) {
      for (String credential : PAYMENT_CREDENTIALS) {
        offHeap.forEachMatchByPaymentCredential(scriptCredential(credential), acc::accept);
      }
      return acc.summary();
    }
    for (String credential : PAYMENT_CREDENTIALS) {
      index.matchesByPaymentCredential(scriptCredential(credential)).forEach(acc::accept);
    }
    return acc.summary();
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

    private void accept(Match match) {
      credentialMatches++;
      switch (surfaceOf(match)) {
        case CONFIG_V1 -> acceptConfig(match, "v1", refNft(REF_NFT_V1_NAME));
        case CONFIG_V1_1 -> acceptConfig(match, "v1.1", refNft(REF_NFT_V1_1_NAME));
        case REFERENCE -> acceptReference(match);
        case V2_ORDER_SPEND -> acceptOrder(match);
        case UNKNOWN -> wrongAddress++;
      }
    }

    private void acceptConfig(Match match, String version, AssetId expectedRefNft) {
      configCandidates++;
      if ("v1".equals(version)) {
        configV1++;
      } else {
        configV11++;
      }
      if (match.datum().kind() != Match.DatumRef.Kind.INLINE) {
        configMissingInlineDatum++;
        return;
      }
      byte[] inline = match.datum().inline();
      if (configDecoder.decode(inline).isEmpty()) {
        configMalformedDatum++;
      } else if (configDecoder.decode(inline, match.assets(), expectedRefNft).isPresent()) {
        configDecoded++;
      } else {
        configWrongRefNft++;
      }
    }

    private void acceptReference(Match match) {
      referenceCandidates++;
      if (match.isUnspent()) {
        referenceUnspent++;
      } else {
        referenceSpent++;
      }
    }

    private void acceptOrder(Match match) {
      orderCandidates++;
      v2OrderSpendCandidates++;
      if (match.isUnspent()) {
        unspentOrders++;
      } else {
        spentOrders++;
        byte[] redeemer = match.spentAt().redeemer();
        if (redeemer != null) {
          spentWithRedeemer++;
          switch (redeemerAction(redeemer)) {
            case CANCEL -> cancelRedeemers++;
            case FILL -> fillRedeemers++;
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
          malformedRedeemers);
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

  private static AssetId refNft(String assetNameHex) {
    return new AssetId(HEX.parseHex(REF_NFT_POLICY), HEX.parseHex(assetNameHex));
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
      long malformedRedeemers) {

    public String toJson() {
      return Json.obj()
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
              Json.obj().num("none", datumNone).num("hash", datumHash).num("inline", datumInline).build())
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
