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
import com.zw3rk.bean.index.OutputRef;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.cnt.PlutusData;
import com.zw3rk.bean.kalxas.adapter.LedgerValueAdapter;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Local GeniusYield V2 fixed-price order-book fill decoder for synthetic context tests.
 *
 * <p>This is deliberately package-private and not part of public mainnet registry coverage. It
 * proves the order-book row path and fail-closed context boundaries until real GY fill vectors are
 * captured.
 */
final class GeniusYieldOrderBookFillDecoder implements DexTransactionContextOrderBookFillDecoder {

  private static final HexFormat HEX = HexFormat.of();
  private static final String ORDER_VERSION = "v2-fixed";
  private static final String REDEEMER_FILL = "FillOrder";
  private static final byte[] ORDER_MINT_POLICY =
      HEX.parseHex(GeniusYieldOrderBookAudit.V2_ORDER_MINT_HASH);

  private final GeniusYieldConfigDecoder configDecoder;

  GeniusYieldOrderBookFillDecoder() {
    this(new GeniusYieldConfigDecoder());
  }

  GeniusYieldOrderBookFillDecoder(GeniusYieldConfigDecoder configDecoder) {
    this.configDecoder = Objects.requireNonNull(configDecoder, "configDecoder");
  }

  @Override
  public List<DexOrderBookFill> decode(
      long slot, long blockNo, LedgerIndexingProjection.IndexingView indexing, QueryIndex index) {
    LedgerTransactionProjection.TransactionView transaction =
        DexTransactionProjection.requireUsable(indexing);
    Objects.requireNonNull(index, "index");
    try {
      Optional<ConfigContext> config = configContext(transaction, index);
      Optional<OutputRef> reference = singleReferenceContext(transaction, index);
      if (config.isEmpty() || reference.isEmpty()) {
        return List.of();
      }
      List<DexOrderBookFill> out = new ArrayList<>();
      int fillIndex = 0;
      for (int i = 0; i < transaction.inputs().size(); i++) {
        LedgerTransactionProjection.Input input = transaction.inputs().get(i);
        OutputRef ref = OutputRef.projected(input.txId(), input.index());
        Optional<Match> match = index.getMatch(ref);
        if (match.isEmpty() || !isV2OrderSpend(match.get())) {
          continue;
        }
        Optional<DexOrderBookFill> row =
            decodeOrder(slot, blockNo, transaction, fillIndex, ref, match.get(), config.get());
        if (row.isPresent()) {
          out.add(row.get());
          fillIndex++;
        }
      }
      return out;
    } catch (RuntimeException e) {
      return List.of();
    }
  }

  private Optional<DexOrderBookFill> decodeOrder(
      long slot,
      long blockNo,
      LedgerTransactionProjection.TransactionView projected,
      int fillIndex,
      OutputRef ref,
      Match match,
      ConfigContext config) {
    Optional<OrderDatum> datum = datum(match, config.index());
    if (datum.isEmpty()
        || datum.get().priceKind() != PriceKind.FIXED
        || !datum.get().validAt(slot)
        || !fillRedeemer(match, projected)
        || !offerMatches(match, datum.get(), config.config())) {
      return Optional.empty();
    }
    Optional<Integer> payoutIndex = exactPayoutIndex(projected, datum.get(), config.config());
    if (payoutIndex.isEmpty()) {
      return Optional.empty();
    }
    String txId = HEX.formatHex(projected.txId());
    BigInteger makerFee = config.config().makerFlatFee();
    BigInteger takerFee = config.config().takerFee();
    return Optional.of(
        new DexOrderBookFill(
            Dex.GENIUSYIELD,
            txId,
            ref.txIdHex() + "#" + ref.index(),
            fillIndex,
            ORDER_VERSION,
            REDEEMER_FILL,
            config.ref().txIdHex() + "#" + config.ref().index(),
            datum.get().offer().asset(),
            datum.get().offer().amount(),
            datum.get().request().asset(),
            datum.get().request().amount(),
            makerFee,
            takerFee,
            makerFee.add(takerFee),
            HEX.formatHex(datum.get().creator()),
            txId + "#" + payoutIndex.get(),
            "",
            "",
            slot,
            blockNo));
  }

  private Optional<ConfigContext> configContext(
      LedgerTransactionProjection.TransactionView transaction, QueryIndex index) {
    List<ConfigContext> found = new ArrayList<>();
    for (LedgerTransactionProjection.Input input : transaction.referenceInputs()) {
      OutputRef ref = OutputRef.projected(input.txId(), input.index());
      Optional<Match> match = index.getMatch(ref);
      if (match.isEmpty() || !isConfig(match.get())) {
        continue;
      }
      byte[] inline = match.get().datum().inline();
      if (inline == null) {
        return Optional.empty();
      }
      Optional<AssetId> expectedRefNft = expectedConfigRefNft(match.get());
      if (expectedRefNft.isEmpty()) {
        return Optional.empty();
      }
      Optional<GeniusYieldConfigDecoder.Config> config =
          configDecoder.decode(inline, match.get().assets(), expectedRefNft.get());
      if (config.isPresent()) {
        found.add(new ConfigContext(ref, config.get(), index));
      } else {
        return Optional.empty();
      }
    }
    return found.size() == 1 ? Optional.of(found.getFirst()) : Optional.empty();
  }

  private Optional<OutputRef> singleReferenceContext(
      LedgerTransactionProjection.TransactionView transaction, QueryIndex index) {
    List<OutputRef> found = new ArrayList<>();
    for (LedgerTransactionProjection.Input input : transaction.referenceInputs()) {
      OutputRef ref = OutputRef.projected(input.txId(), input.index());
      Optional<Match> match = index.getMatch(ref);
      if (match.isPresent() && isReference(match.get())) {
        found.add(ref);
      }
    }
    return found.size() == 1 ? Optional.of(found.getFirst()) : Optional.empty();
  }

  private Optional<OrderDatum> datum(Match match, QueryIndex index) {
    byte[] inline = match.datum().inline();
    if (inline == null && match.datum().hash() != null) {
      Optional<byte[]> resolved = index.datum(match.datum().hash());
      if (resolved.isEmpty()
          || !Arrays.equals(Blake2b.hash256(resolved.get()), match.datum().hash())) {
        return Optional.empty();
      }
      inline = resolved.get();
    }
    if (inline == null) {
      return Optional.empty();
    }
    try {
      PlutusData data = PlutusData.decode(inline);
      if (!(data instanceof PlutusData.Constr c)
          || c.alternative() != 0
          || c.fields().size() != 9
          || !(c.fields().get(0) instanceof PlutusData.DataBytes creator)
          || creator.bytes().length == 0
          || !(c.fields().get(1) instanceof PlutusData.DataBytes orderNftName)
          || orderNftName.bytes().length == 0
          || orderNftName.bytes().length > 32
          || !(c.fields().get(3) instanceof PlutusData.DataInt offerAmount)
          || offerAmount.value().signum() <= 0
          || !(c.fields().get(5) instanceof PlutusData.DataInt requestAmount)
          || requestAmount.value().signum() <= 0
          || !(c.fields().get(6) instanceof PlutusData.Constr price)
          || !(c.fields().get(7) instanceof PlutusData.DataInt validFrom)
          || !(c.fields().get(8) instanceof PlutusData.DataInt validUntil)) {
        return Optional.empty();
      }
      Optional<AssetRef> offerAsset = assetRef(c.fields().get(2));
      Optional<AssetRef> requestAsset = assetRef(c.fields().get(4));
      Optional<PriceKind> priceKind = priceKind(price);
      Optional<Long> validFromSlot = validSlot(validFrom);
      Optional<Long> validUntilSlot = validSlot(validUntil);
      if (offerAsset.isEmpty()
          || requestAsset.isEmpty()
          || priceKind.isEmpty()
          || validFromSlot.isEmpty()
          || validUntilSlot.isEmpty()
          || validFromSlot.get() > validUntilSlot.get()) {
        return Optional.empty();
      }
      return Optional.of(
          new OrderDatum(
              creator.bytes(),
              orderNftName.bytes(),
              new AssetAmount(offerAsset.get().asset(), offerAmount.value()),
              new AssetAmount(requestAsset.get().asset(), requestAmount.value()),
              priceKind.get(),
              validFromSlot.get(),
              validUntilSlot.get()));
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  private static Optional<Long> validSlot(PlutusData.DataInt value) {
    try {
      long slot = value.value().longValueExact();
      return slot >= 0 ? Optional.of(slot) : Optional.empty();
    } catch (ArithmeticException e) {
      return Optional.empty();
    }
  }

  private static Optional<PriceKind> priceKind(PlutusData.Constr price) {
    if (!price.fields().isEmpty()) {
      return Optional.empty();
    }
    return switch ((int) price.alternative()) {
      case 0 -> Optional.of(PriceKind.FIXED);
      case 1 -> Optional.of(PriceKind.DELTA_ORACLE);
      default -> Optional.empty();
    };
  }

  private static Optional<AssetRef> assetRef(PlutusData data) {
    if (!(data instanceof PlutusData.Constr c)
        || c.alternative() != 0
        || c.fields().size() != 2
        || !(c.fields().get(0) instanceof PlutusData.DataBytes policy)
        || !(c.fields().get(1) instanceof PlutusData.DataBytes name)) {
      return Optional.empty();
    }
    if (policy.bytes().length == 0 && name.bytes().length == 0) {
      return Optional.of(new AssetRef(Optional.empty()));
    }
    if (policy.bytes().length != 28 || name.bytes().length > 32) {
      return Optional.empty();
    }
    return Optional.of(new AssetRef(Optional.of(new AssetId(policy.bytes(), name.bytes()))));
  }

  private static boolean fillRedeemer(
      Match match, LedgerTransactionProjection.TransactionView transaction) {
    Optional<Match.Spend> spent = match.spent();
    if (spent.isEmpty()
        || !Arrays.equals(spent.get().spendingTxId(), transaction.txId())
        || spent.get().redeemer() == null) {
      return false;
    }
    try {
      PlutusData data = PlutusData.decode(spent.get().redeemer());
      return data instanceof PlutusData.Constr c && c.alternative() == 1 && c.fields().isEmpty();
    } catch (RuntimeException e) {
      return false;
    }
  }

  private static boolean offerMatches(
      Match match, OrderDatum datum, GeniusYieldConfigDecoder.Config config) {
    if (!allAssetQuantitiesPositive(match) || !orderNftMatches(match, datum)) {
      return false;
    }
    List<AssetAmount> tradeAssets = positiveTradeAssets(match, datum);
    if (datum.offer().asset().isEmpty()) {
      return tradeAssets.isEmpty()
          && BigInteger.valueOf(match.coin())
              .equals(datum.offer().amount().add(config.minDeposit()));
    }
    return BigInteger.valueOf(match.coin()).equals(config.minDeposit())
        && tradeAssets.size() == 1
        && sameAsset(tradeAssets.getFirst().asset(), datum.offer().asset())
        && tradeAssets.getFirst().amount().equals(datum.offer().amount());
  }

  private static boolean orderNftMatches(Match match, OrderDatum datum) {
    List<AssetAmount> orderNfts =
        match.assets().quantities().entrySet().stream()
            .filter(e -> Arrays.equals(e.getKey().policyId(), ORDER_MINT_POLICY))
            .map(e -> new AssetAmount(Optional.of(e.getKey()), e.getValue()))
            .toList();
    return orderNfts.size() == 1
        && orderNfts.getFirst().amount().equals(BigInteger.ONE)
        && orderNfts.getFirst().asset().isPresent()
        && Arrays.equals(orderNfts.getFirst().asset().get().assetName(), datum.orderNftName());
  }

  private static Optional<Integer> exactPayoutIndex(
      LedgerTransactionProjection.TransactionView projected,
      OrderDatum datum,
      GeniusYieldConfigDecoder.Config config) {
    List<Integer> matches = new ArrayList<>();
    for (int i = 0; i < projected.outputs().size(); i++) {
      LedgerTransactionProjection.Output out = projected.outputs().get(i);
      if (Arrays.equals(out.address(), datum.creator())
          && exactValue(out.value(), datum.request(), config)) {
        matches.add(i);
      }
    }
    return matches.size() == 1 ? Optional.of(matches.getFirst()) : Optional.empty();
  }

  private static boolean exactValue(
      LedgerTransactionProjection.Value value,
      AssetAmount expected,
      GeniusYieldConfigDecoder.Config config) {
    MultiAsset assets = LedgerValueAdapter.multiAsset(value);
    if (!allAssetQuantitiesPositive(assets)) {
      return false;
    }
    if (expected.asset().isEmpty()) {
      return positiveAssets(assets).isEmpty()
          && BigInteger.valueOf(value.lovelace()).equals(expected.amount());
    }
    List<AssetAmount> positive = positiveAssets(assets);
    return BigInteger.valueOf(value.lovelace()).equals(config.minDeposit())
        && positive.size() == 1
        && sameAsset(positive.getFirst().asset(), expected.asset())
        && positive.getFirst().amount().equals(expected.amount());
  }

  private static List<AssetAmount> positiveAssets(Match match) {
    return match.assets().quantities().entrySet().stream()
        .filter(e -> e.getValue().signum() > 0)
        .map(e -> new AssetAmount(Optional.of(e.getKey()), e.getValue()))
        .toList();
  }

  private static List<AssetAmount> positiveTradeAssets(Match match, OrderDatum datum) {
    return match.assets().quantities().entrySet().stream()
        .filter(e -> e.getValue().signum() > 0)
        .filter(
            e ->
                !Arrays.equals(e.getKey().policyId(), ORDER_MINT_POLICY)
                    || !Arrays.equals(e.getKey().assetName(), datum.orderNftName()))
        .map(e -> new AssetAmount(Optional.of(e.getKey()), e.getValue()))
        .toList();
  }

  private static List<AssetAmount> positiveAssets(MultiAsset value) {
    return value.quantities().entrySet().stream()
        .filter(e -> e.getValue().signum() > 0)
        .map(e -> new AssetAmount(Optional.of(e.getKey()), e.getValue()))
        .toList();
  }

  private static boolean allAssetQuantitiesPositive(Match match) {
    return match.assets().quantities().values().stream().allMatch(v -> v.signum() > 0);
  }

  private static boolean allAssetQuantitiesPositive(MultiAsset value) {
    return value.quantities().values().stream().allMatch(v -> v.signum() > 0);
  }

  private static boolean isV2OrderSpend(Match match) {
    return hasCredential(match, GeniusYieldOrderBookAudit.V2_ORDER_SPEND_CRED_HEX);
  }

  private static boolean isReference(Match match) {
    return hasCredential(match, GeniusYieldOrderBookAudit.REFERENCE_CRED_HEX);
  }

  private static boolean isConfig(Match match) {
    return hasCredential(match, GeniusYieldOrderBookAudit.CONFIG_V1_CRED_HEX)
        || hasCredential(match, GeniusYieldOrderBookAudit.CONFIG_V1_1_CRED_HEX);
  }

  private static Optional<AssetId> expectedConfigRefNft(Match match) {
    if (hasCredential(match, GeniusYieldOrderBookAudit.CONFIG_V1_CRED_HEX)) {
      return Optional.of(
          GeniusYieldOrderBookAudit.refNft(GeniusYieldOrderBookAudit.REF_NFT_V1_NAME));
    }
    if (hasCredential(match, GeniusYieldOrderBookAudit.CONFIG_V1_1_CRED_HEX)) {
      return Optional.of(
          GeniusYieldOrderBookAudit.refNft(GeniusYieldOrderBookAudit.REF_NFT_V1_1_NAME));
    }
    return Optional.empty();
  }

  private static boolean hasCredential(Match match, String credential) {
    return CardanoAddress.paymentCredentialHex(match.address())
        .map(credential::equals)
        .orElse(false);
  }

  private static boolean sameAsset(Optional<AssetId> a, Optional<AssetId> b) {
    return Objects.equals(a, b);
  }

  private enum PriceKind {
    FIXED,
    DELTA_ORACLE
  }

  private record ConfigContext(
      OutputRef ref, GeniusYieldConfigDecoder.Config config, QueryIndex index) {}

  private record AssetRef(Optional<AssetId> asset) {
    private AssetRef {
      asset = asset == null ? Optional.empty() : asset;
    }
  }

  private record AssetAmount(Optional<AssetId> asset, BigInteger amount) {
    private AssetAmount {
      asset = asset == null ? Optional.empty() : asset;
      Objects.requireNonNull(amount, "amount");
    }
  }

  private record OrderDatum(
      byte[] creator,
      byte[] orderNftName,
      AssetAmount offer,
      AssetAmount request,
      PriceKind priceKind,
      long validFrom,
      long validUntil) {
    private OrderDatum {
      creator = creator.clone();
      orderNftName = orderNftName.clone();
    }

    @Override
    public byte[] creator() {
      return creator.clone();
    }

    @Override
    public byte[] orderNftName() {
      return orderNftName.clone();
    }

    boolean validAt(long slot) {
      return slot >= validFrom && slot <= validUntil;
    }
  }
}
