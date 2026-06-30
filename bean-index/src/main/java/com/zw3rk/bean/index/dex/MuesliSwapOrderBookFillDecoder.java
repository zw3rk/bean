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
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.OutputRef;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.cnt.PlutusData;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Local MuesliSwap legacy order-book fill decoder for the strict two-order {@code FullMatch} model.
 *
 * <p>This decoder is intentionally package-private and is not returned by
 * {@link DexTransactionContextOrderBookFillDecoders#none()}. It proves the transaction-context row
 * model without registering public MuesliSwap coverage.
 */
final class MuesliSwapOrderBookFillDecoder implements DexTransactionContextOrderBookFillDecoder {

  private static final HexFormat HEX = HexFormat.of();
  private static final String REDEEMER_FULL_MATCH = "FullMatch";
  private static final long CREATOR_NATIVE_PAYOUT_ADA = 1_500_000L;
  private final MuesliSwapOrderBook def;

  MuesliSwapOrderBookFillDecoder() {
    this(new MuesliSwapOrderBook());
  }

  MuesliSwapOrderBookFillDecoder(MuesliSwapOrderBook def) {
    this.def = Objects.requireNonNull(def, "def");
  }

  @Override
  public List<DexOrderBookFill> decode(long slot, long blockNo, Transaction tx, QueryIndex index) {
    Objects.requireNonNull(tx, "tx");
    Objects.requireNonNull(index, "index");
    try {
      List<OrderInput> orders = orderInputs(slot, tx, index);
      if (orders.isEmpty()) {
        return List.of();
      }
      Optional<List<OrderInput>> resolvedOrders = reciprocalOrders(orders);
      if (orders.size() != 2
          || !sameVersion(orders)
          || !fullMatch(orders)
          || resolvedOrders.isEmpty()) {
        return List.of();
      }
      orders = resolvedOrders.get();
      List<Integer> payoutIndexes = new ArrayList<>();
      for (OrderInput order : orders) {
        Optional<Integer> payout = exactPayoutIndex(tx, order);
        if (payout.isEmpty()) {
          return List.of();
        }
        payoutIndexes.add(payout.get());
      }
      if (new HashSet<>(payoutIndexes).size() != payoutIndexes.size()) {
        return List.of();
      }
      List<DexOrderBookFill> rows = new ArrayList<>();
      for (int i = 0; i < orders.size(); i++) {
        rows.add(row(slot, blockNo, tx, orders.get(i), i, payoutIndexes.get(i)));
      }
      return rows;
    } catch (RuntimeException e) {
      return List.of();
    }
  }

  private List<OrderInput> orderInputs(long slot, Transaction tx, QueryIndex index) {
    List<OrderInput> orders = new ArrayList<>();
    List<Transaction.Input> inputs = tx.inputs();
    for (int i = 0; i < inputs.size(); i++) {
      OutputRef ref = OutputRef.of(inputs.get(i));
      Optional<Match> match = index.getMatch(ref);
      if (match.isEmpty()) {
        continue;
      }
      Optional<String> version = def.orderVersionOf(match.get().address());
      if (version.isEmpty()) {
        continue;
      }
      Optional<OrderDatum> datum = datum(match.get(), index);
      Optional<AssetAmount> offer = offer(match.get());
      Optional<RedeemerAction> redeemer = redeemer(match.get(), tx);
      if (datum.isEmpty() || offer.isEmpty() || redeemer.isEmpty()) {
        return List.of();
      }
      orders.add(new OrderInput(ref, version.get(), datum.get(), offer.get(), redeemer.get()));
    }
    return orders;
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
          || c.fields().isEmpty()) {
        return Optional.empty();
      }
      Optional<OrderDatum> flat = flatDatum(c);
      if (flat.isPresent()) {
        return flat;
      }
      return legacyNestedDatum(c);
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  private Optional<OrderDatum> flatDatum(PlutusData.Constr c) {
    if (c.fields().size() != 3
        || !(c.fields().get(0) instanceof PlutusData.DataBytes creator)
        || creator.bytes().length == 0
        || !(c.fields().get(2) instanceof PlutusData.DataInt amount)
        || amount.value().signum() <= 0) {
      return Optional.empty();
    }
    return assetRef(c.fields().get(1))
        .map(asset -> new OrderDatum(creator.bytes(), new AssetAmount(asset.asset(), amount.value())));
  }

  private Optional<OrderDatum> legacyNestedDatum(PlutusData.Constr c) {
    if (c.fields().size() != 1
        || !(c.fields().getFirst() instanceof PlutusData.Constr order)
        || order.alternative() != 0
        || order.fields().size() != 4
        || !(order.fields().get(0) instanceof PlutusData.DataBytes creator)
        || creator.bytes().length == 0
        || !(order.fields().get(1) instanceof PlutusData.DataBytes policy)
        || !(order.fields().get(2) instanceof PlutusData.DataBytes name)
        || !(order.fields().get(3) instanceof PlutusData.DataInt amount)
        || amount.value().signum() <= 0) {
      return Optional.empty();
    }
    return assetRef(policy.bytes(), name.bytes())
        .map(asset -> new OrderDatum(creator.bytes(), new AssetAmount(asset.asset(), amount.value())));
  }

  private Optional<AssetAmount> offer(Match match) {
    if (!allAssetQuantitiesPositive(match)) {
      return Optional.empty();
    }
    List<AssetAmount> nativeOffers =
        match.assets().quantities().entrySet().stream()
            .filter(e -> e.getValue().signum() > 0)
            .map(e -> new AssetAmount(Optional.of(e.getKey()), e.getValue()))
            .toList();
    if (nativeOffers.isEmpty() && match.coin() > 0) {
      return Optional.of(new AssetAmount(Optional.empty(), BigInteger.valueOf(match.coin())));
    }
    if (nativeOffers.size() == 1 && match.coin() > 0) {
      return Optional.of(nativeOffers.getFirst());
    }
    return Optional.empty();
  }

  private Optional<RedeemerAction> redeemer(Match match, Transaction tx) {
    Optional<Match.Spend> spend = match.spent();
    if (spend.isEmpty()
        || !Arrays.equals(spend.get().spendingTxId(), tx.txId())
        || spend.get().redeemer() == null) {
      return Optional.empty();
    }
    try {
      PlutusData data = PlutusData.decode(spend.get().redeemer());
      if (!(data instanceof PlutusData.Constr c) || !c.fields().isEmpty()) {
        return Optional.empty();
      }
      return switch ((int) c.alternative()) {
        case 0 -> Optional.of(RedeemerAction.CANCEL);
        case 1 -> Optional.of(RedeemerAction.FULL_MATCH);
        default -> Optional.empty();
      };
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  private static Optional<AssetAmount> assetRef(PlutusData data) {
    if (!(data instanceof PlutusData.Constr c)
        || c.alternative() != 0
        || c.fields().size() != 2
        || !(c.fields().get(0) instanceof PlutusData.DataBytes policy)
        || !(c.fields().get(1) instanceof PlutusData.DataBytes name)) {
      return Optional.empty();
    }
    if (policy.bytes().length == 0 && name.bytes().length == 0) {
      return Optional.of(new AssetAmount(Optional.empty(), BigInteger.ZERO));
    }
    return assetRef(policy.bytes(), name.bytes());
  }

  private static Optional<AssetAmount> assetRef(byte[] policy, byte[] name) {
    if (policy.length == 0 && name.length == 0) {
      return Optional.of(new AssetAmount(Optional.empty(), BigInteger.ZERO));
    }
    if (policy.length != 28 || name.length > 32) {
      return Optional.empty();
    }
    return Optional.of(new AssetAmount(Optional.of(new AssetId(policy, name)), BigInteger.ZERO));
  }

  private static boolean sameVersion(List<OrderInput> orders) {
    return orders.stream().map(OrderInput::version).distinct().count() == 1;
  }

  private static boolean fullMatch(List<OrderInput> orders) {
    return orders.stream().allMatch(o -> o.redeemer() == RedeemerAction.FULL_MATCH);
  }

  private static Optional<List<OrderInput>> reciprocalOrders(List<OrderInput> orders) {
    if (orders.size() != 2) {
      return Optional.empty();
    }
    OrderInput a = orders.get(0);
    OrderInput b = orders.get(1);
    Optional<AssetAmount> aOffer = resolvedOffer(a.offer(), b.datum().request());
    Optional<AssetAmount> bOffer = resolvedOffer(b.offer(), a.datum().request());
    if (aOffer.isEmpty() || bOffer.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(
        List.of(
            new OrderInput(a.ref(), a.version(), a.datum(), aOffer.get(), a.redeemer()),
            new OrderInput(b.ref(), b.version(), b.datum(), bOffer.get(), b.redeemer())));
  }

  private static Optional<AssetAmount> resolvedOffer(AssetAmount rawOffer, AssetAmount peerRequest) {
    if (!sameAsset(rawOffer.asset(), peerRequest.asset())) {
      return Optional.empty();
    }
    if (rawOffer.asset().isPresent()) {
      return rawOffer.amount().equals(peerRequest.amount())
          ? Optional.of(rawOffer)
          : Optional.empty();
    }
    if (rawOffer.amount().compareTo(peerRequest.amount()) < 0) {
      return Optional.empty();
    }
    return Optional.of(new AssetAmount(Optional.empty(), peerRequest.amount()));
  }

  private Optional<Integer> exactPayoutIndex(Transaction tx, OrderInput order) {
    List<Integer> matches = new ArrayList<>();
    for (int i = 0; i < tx.outputs().size(); i++) {
      Transaction.Output out = tx.outputs().get(i);
      if (creatorMatches(out.address(), order.datum().creator())
          && exactValue(out.value(), order.datum().request())) {
        matches.add(i);
      }
    }
    return matches.size() == 1 ? Optional.of(matches.getFirst()) : Optional.empty();
  }

  private static boolean creatorMatches(byte[] payoutAddress, byte[] creator) {
    if (Arrays.equals(payoutAddress, creator)) {
      return true;
    }
    if (creator.length == 28) {
      String creatorHex = HEX.formatHex(creator);
      return CardanoAddress.paymentCredentialHex(payoutAddress)
          .map(creatorHex::equals)
          .orElse(false);
    }
    return false;
  }

  private static boolean exactValue(Transaction.Value value, AssetAmount expected) {
    if (!allAssetQuantitiesPositive(value)) {
      return false;
    }
    if (expected.asset().isEmpty()) {
      return BigInteger.valueOf(value.coin())
          .equals(expected.amount().add(BigInteger.valueOf(CREATOR_NATIVE_PAYOUT_ADA)))
          && positiveAssets(value).isEmpty();
    }
    if (value.coin() != CREATOR_NATIVE_PAYOUT_ADA) {
      return false;
    }
    List<AssetAmount> assets = positiveAssets(value);
    return assets.size() == 1
        && sameAsset(assets.getFirst().asset(), expected.asset())
        && assets.getFirst().amount().equals(expected.amount());
  }

  private static List<AssetAmount> positiveAssets(Transaction.Value value) {
    return value.multiAsset().quantities().entrySet().stream()
        .filter(e -> e.getValue().signum() > 0)
        .map(e -> new AssetAmount(Optional.of(e.getKey()), e.getValue()))
        .toList();
  }

  private static boolean allAssetQuantitiesPositive(Match match) {
    return match.assets().quantities().values().stream().allMatch(v -> v.signum() > 0);
  }

  private static boolean allAssetQuantitiesPositive(Transaction.Value value) {
    return value.multiAsset().quantities().values().stream().allMatch(v -> v.signum() > 0);
  }

  private DexOrderBookFill row(
      long slot, long blockNo, Transaction tx, OrderInput order, int fillIndex, int payoutIndex) {
    String txId = HEX.formatHex(tx.txId());
    return new DexOrderBookFill(
        Dex.MUESLISWAP_ORDERBOOK,
        txId,
        order.ref().txIdHex() + "#" + order.ref().index(),
        fillIndex,
        order.version(),
        REDEEMER_FULL_MATCH,
        "",
        order.offer().asset(),
        order.offer().amount(),
        order.datum().request().asset(),
        order.datum().request().amount(),
        BigInteger.ZERO,
        BigInteger.ZERO,
        BigInteger.ZERO,
        HEX.formatHex(tx.outputs().get(payoutIndex).address()),
        txId + "#" + payoutIndex,
        "",
        "",
        slot,
        blockNo);
  }

  private static boolean sameAsset(Optional<AssetId> a, Optional<AssetId> b) {
    return Objects.equals(a, b);
  }

  private enum RedeemerAction {
    CANCEL,
    FULL_MATCH
  }

  private record AssetAmount(Optional<AssetId> asset, BigInteger amount) {
    private AssetAmount {
      asset = asset == null ? Optional.empty() : asset;
      Objects.requireNonNull(amount, "amount");
    }
  }

  private record OrderDatum(byte[] creator, AssetAmount request) {
    private OrderDatum {
      creator = creator.clone();
    }

    @Override
    public byte[] creator() {
      return creator.clone();
    }
  }

  private record OrderInput(
      OutputRef ref,
      String version,
      OrderDatum datum,
      AssetAmount offer,
      RedeemerAction redeemer) {}
}
