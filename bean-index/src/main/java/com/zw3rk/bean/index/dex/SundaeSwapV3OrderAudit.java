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
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.kalxas.model.Credential;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/** Local audit for finding remaining SundaeSwap V3 order fixture candidates. */
public final class SundaeSwapV3OrderAudit {

  private static final HexFormat HEX = HexFormat.of();
  private static final int MAX_EXAMPLES = 5;
  private static final SundaeSwapV3 DEF = new SundaeSwapV3();
  private static final Credential ORDER_CREDENTIAL =
      Credential.scriptHash(HEX.parseHex(SundaeSwapV3.ORDER_CRED_HEX));

  private SundaeSwapV3OrderAudit() {}

  /** Scan the index for SundaeSwap V3 order-script outputs. */
  public static Summary scan(QueryIndex index) {
    Accumulator acc = new Accumulator(index::datum);
    if (index instanceof OffHeapIndex offHeap) {
      offHeap.forEachMatchByPaymentCredential(ORDER_CREDENTIAL, acc::accept);
      return acc.summary();
    }
    index.matchesByPaymentCredential(ORDER_CREDENTIAL).forEach(acc::accept);
    return acc.summary();
  }

  static Summary scan(Iterable<Match> matches) {
    return scan(matches, hash -> Optional.empty());
  }

  static Summary scan(Iterable<Match> matches, Function<byte[], Optional<byte[]>> datumResolver) {
    Accumulator acc = new Accumulator(datumResolver);
    for (Match match : matches) {
      acc.accept(match);
    }
    return acc.summary();
  }

  private static final class Accumulator {
    private final Function<byte[], Optional<byte[]>> datumResolver;
    private final EnumMap<SundaeSwapV3.OrderKind, Long> kinds =
        new EnumMap<>(SundaeSwapV3.OrderKind.class);
    private final Set<String> stakeCredentials = new HashSet<>();
    private long credentialMatches;
    private long wrongAddress;
    private long orderCandidates;
    private long baseAddresses;
    private long enterpriseAddresses;
    private long pointerAddresses;
    private long otherAddressForms;
    private long unspentOrders;
    private long spentOrders;
    private long spentWithRedeemer;
    private long spentWithoutRedeemer;
    private long datumNone;
    private long datumHash;
    private long datumHashResolved;
    private long datumHashUnresolved;
    private long datumInline;
    private long malformedOrderDatums;
    private final List<CandidateExample> orderExamples = new ArrayList<>();
    private final List<CandidateExample> recordExamples = new ArrayList<>();
    private final List<CandidateExample> spentOrderExamples = new ArrayList<>();
    private final List<CandidateExample> spentWithRedeemerExamples = new ArrayList<>();
    private final List<CandidateExample> malformedDatumExamples = new ArrayList<>();
    private final List<CandidateExample> hashUnresolvedExamples = new ArrayList<>();
    private final List<CandidateExample> wrongAddressExamples = new ArrayList<>();

    private Accumulator(Function<byte[], Optional<byte[]>> datumResolver) {
      this.datumResolver = datumResolver;
    }

    private void accept(Match match) {
      credentialMatches++;
      if (!DEF.isOrderAddress(match.address())) {
        wrongAddress++;
        capture(wrongAddressExamples, CandidateExample.of(match, "unknown", null));
        return;
      }
      orderCandidates++;
      classifyAddress(match.address());
      if (match.isUnspent()) {
        unspentOrders++;
      } else {
        spentOrders++;
        capture(spentOrderExamples, CandidateExample.of(match, addressForm(match.address()), null));
        if (match.spentAt().redeemer() == null) {
          spentWithoutRedeemer++;
        } else {
          spentWithRedeemer++;
          capture(
              spentWithRedeemerExamples,
              CandidateExample.of(match, addressForm(match.address()), null));
        }
      }

      byte[] datum = resolvedDatum(match);
      SundaeSwapV3.OrderKind kind = null;
      if (datum != null) {
        Optional<SundaeSwapV3.OrderKind> classified = DEF.classifyOrder(datum);
        if (classified.isPresent()) {
          kind = classified.get();
          kinds.merge(kind, 1L, Long::sum);
        } else {
          malformedOrderDatums++;
          capture(
              malformedDatumExamples,
              CandidateExample.of(match, addressForm(match.address()), "malformed"));
        }
      }
      CandidateExample example =
          CandidateExample.of(match, addressForm(match.address()), kindName(kind));
      capture(orderExamples, example);
      if (kind == SundaeSwapV3.OrderKind.RECORD) {
        capture(recordExamples, example);
      }
    }

    private void classifyAddress(byte[] address) {
      int type = address.length == 0 ? -1 : (address[0] & 0xFF) >>> 4;
      switch (type) {
        case 0, 1, 2, 3 -> {
          baseAddresses++;
          if (address.length >= 57) {
            stakeCredentials.add(HEX.formatHex(Arrays.copyOfRange(address, 29, 57)));
          }
        }
        case 4, 5 -> pointerAddresses++;
        case 6, 7 -> enterpriseAddresses++;
        default -> otherAddressForms++;
      }
    }

    private byte[] resolvedDatum(Match match) {
      switch (match.datum().kind()) {
        case NONE -> {
          datumNone++;
          return null;
        }
        case INLINE -> {
          datumInline++;
          return match.datum().inline();
        }
        case HASH -> {
          datumHash++;
          byte[] hash = match.datum().hash();
          Optional<byte[]> resolved = datumResolver.apply(hash);
          if (resolved.isPresent() && Arrays.equals(Blake2b.hash256(resolved.get()), hash)) {
            datumHashResolved++;
            return resolved.get();
          }
          datumHashUnresolved++;
          capture(
              hashUnresolvedExamples,
              CandidateExample.of(match, addressForm(match.address()), "hash_unresolved"));
          return null;
        }
      }
      throw new IllegalStateException("unhandled datum kind " + match.datum().kind());
    }

    private Summary summary() {
      return new Summary(
          credentialMatches,
          wrongAddress,
          orderCandidates,
          baseAddresses,
          enterpriseAddresses,
          pointerAddresses,
          otherAddressForms,
          stakeCredentials.size(),
          unspentOrders,
          spentOrders,
          spentWithRedeemer,
          spentWithoutRedeemer,
          datumNone,
          datumHash,
          datumHashResolved,
          datumHashUnresolved,
          datumInline,
          malformedOrderDatums,
          count(SundaeSwapV3.OrderKind.STRATEGY),
          count(SundaeSwapV3.OrderKind.SWAP),
          count(SundaeSwapV3.OrderKind.DEPOSIT),
          count(SundaeSwapV3.OrderKind.WITHDRAWAL),
          count(SundaeSwapV3.OrderKind.DONATION),
          count(SundaeSwapV3.OrderKind.RECORD),
          count(SundaeSwapV3.OrderKind.UNKNOWN),
          orderExamples,
          recordExamples,
          spentOrderExamples,
          spentWithRedeemerExamples,
          malformedDatumExamples,
          hashUnresolvedExamples,
          wrongAddressExamples);
    }

    private long count(SundaeSwapV3.OrderKind kind) {
      return kinds.getOrDefault(kind, 0L);
    }
  }

  private record CandidateExample(
      String ref,
      String txId,
      long outputIndex,
      long createdSlot,
      String address,
      String addressForm,
      String datum,
      String orderKind,
      boolean spent,
      String spendingTxId,
      Long spendSlot,
      Long spendInputIndex,
      boolean hasRedeemer) {

    private static CandidateExample of(Match match, String addressForm, String orderKind) {
      Match.Spend spend = match.spentAt();
      return new CandidateExample(
          match.ref().toString(),
          match.ref().txIdHex(),
          match.ref().index(),
          match.createdAt().slot(),
          CardanoAddress.toBech32(match.address()),
          addressForm,
          datumKind(match),
          orderKind,
          spend != null,
          spend == null ? null : HEX.formatHex(spend.spendingTxId()),
          spend == null ? null : spend.point().slot(),
          spend == null ? null : spend.inputIndex(),
          spend != null && spend.redeemer() != null);
    }

    private String toJson() {
      Json.Obj obj =
          Json.obj()
              .str("ref", ref)
              .str("tx_id", txId)
              .num("output_index", outputIndex)
              .num("created_slot", createdSlot)
              .str("address", address)
              .str("address_form", addressForm)
              .str("datum", datum)
              .bool("spent", spent)
              .bool("has_redeemer", hasRedeemer);
      if (orderKind != null) {
        obj.str("order_kind", orderKind);
      }
      if (spendingTxId != null) {
        obj.str("spending_tx_id", spendingTxId)
            .num("spend_slot", spendSlot)
            .num("spend_input_index", spendInputIndex);
      }
      return obj.build();
    }
  }

  private static void capture(List<CandidateExample> examples, CandidateExample example) {
    if (examples.size() < MAX_EXAMPLES) {
      examples.add(example);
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

  private static String addressForm(byte[] address) {
    int type = address.length == 0 ? -1 : (address[0] & 0xFF) >>> 4;
    return switch (type) {
      case 0, 1, 2, 3 -> "base";
      case 4, 5 -> "pointer";
      case 6, 7 -> "enterprise";
      default -> "other";
    };
  }

  private static String kindName(SundaeSwapV3.OrderKind kind) {
    return kind == null ? null : kind.name().toLowerCase(java.util.Locale.ROOT);
  }

  public record Summary(
      long credentialMatches,
      long wrongAddress,
      long orderCandidates,
      long baseAddresses,
      long enterpriseAddresses,
      long pointerAddresses,
      long otherAddressForms,
      long uniqueStakeCredentials,
      long unspentOrders,
      long spentOrders,
      long spentWithRedeemer,
      long spentWithoutRedeemer,
      long datumNone,
      long datumHash,
      long datumHashResolved,
      long datumHashUnresolved,
      long datumInline,
      long malformedOrderDatums,
      long strategyOrders,
      long swapOrders,
      long depositOrders,
      long withdrawalOrders,
      long donationOrders,
      long recordOrders,
      long unknownOrders,
      List<CandidateExample> orderExamples,
      List<CandidateExample> recordExamples,
      List<CandidateExample> spentOrderExamples,
      List<CandidateExample> spentWithRedeemerExamples,
      List<CandidateExample> malformedDatumExamples,
      List<CandidateExample> hashUnresolvedExamples,
      List<CandidateExample> wrongAddressExamples) {

    public Summary {
      orderExamples = List.copyOf(orderExamples);
      recordExamples = List.copyOf(recordExamples);
      spentOrderExamples = List.copyOf(spentOrderExamples);
      spentWithRedeemerExamples = List.copyOf(spentWithRedeemerExamples);
      malformedDatumExamples = List.copyOf(malformedDatumExamples);
      hashUnresolvedExamples = List.copyOf(hashUnresolvedExamples);
      wrongAddressExamples = List.copyOf(wrongAddressExamples);
    }

    public String toJson() {
      return Json.obj()
          .str("dex", Dex.SUNDAESWAP_V3.name())
          .str("order_credential", SundaeSwapV3.ORDER_CRED_HEX)
          .num("credential_matches", credentialMatches)
          .num("wrong_address", wrongAddress)
          .num("order_candidates", orderCandidates)
          .raw(
              "address_forms",
              Json.obj()
                  .num("base", baseAddresses)
                  .num("enterprise", enterpriseAddresses)
                  .num("pointer", pointerAddresses)
                  .num("other", otherAddressForms)
                  .num("unique_stake_credentials", uniqueStakeCredentials)
                  .build())
          .raw(
              "spend_status",
              Json.obj()
                  .num("unspent", unspentOrders)
                  .num("spent", spentOrders)
                  .num("spent_with_redeemer", spentWithRedeemer)
                  .num("spent_without_redeemer", spentWithoutRedeemer)
                  .build())
          .raw(
              "datum",
              Json.obj()
                  .num("none", datumNone)
                  .num("hash", datumHash)
                  .num("hash_resolved", datumHashResolved)
                  .num("hash_unresolved", datumHashUnresolved)
                  .num("inline", datumInline)
                  .num("malformed_order", malformedOrderDatums)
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
              "examples",
              Json.obj()
                  .raw("orders", examplesJson(orderExamples))
                  .raw("record_orders", examplesJson(recordExamples))
                  .raw("spent_orders", examplesJson(spentOrderExamples))
                  .raw("spent_with_redeemer", examplesJson(spentWithRedeemerExamples))
                  .raw("malformed_datums", examplesJson(malformedDatumExamples))
                  .raw("hash_unresolved", examplesJson(hashUnresolvedExamples))
                  .raw("wrong_addresses", examplesJson(wrongAddressExamples))
                  .build())
          .build();
    }
  }

  public static boolean hasRecordOrder(Summary summary) {
    return summary.recordOrders() > 0;
  }

  public static boolean hasSpentOrder(Summary summary) {
    return summary.spentOrders() > 0;
  }

  public static boolean hasAdditionalStakeVariant(Summary summary) {
    return summary.uniqueStakeCredentials() > 1 || summary.enterpriseAddresses() > 0;
  }
}
