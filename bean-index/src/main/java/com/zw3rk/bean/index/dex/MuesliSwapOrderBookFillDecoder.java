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
  private static final long NATIVE_OFFER_CONTAINED_ADA = 1_900_000L;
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
      if (orders.size() != 2 || !sameVersion(orders) || !fullMatch(orders) || !reciprocal(orders)) {
        return List.of();
      }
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
          || c.fields().size() != 3
          || !(c.fields().get(0) instanceof PlutusData.DataBytes creator)
          || creator.bytes().length == 0
          || !(c.fields().get(2) instanceof PlutusData.DataInt amount)
          || amount.value().signum() <= 0) {
        return Optional.empty();
      }
      return assetRef(c.fields().get(1))
          .map(asset -> new OrderDatum(creator.bytes(), new AssetAmount(asset.asset(), amount.value())));
    } catch (RuntimeException e) {
      return Optional.empty();
    }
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
    if (nativeOffers.size() == 1 && match.coin() == NATIVE_OFFER_CONTAINED_ADA) {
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
    if (policy.bytes().length != 28 || name.bytes().length > 32) {
      return Optional.empty();
    }
    return Optional.of(
        new AssetAmount(Optional.of(new AssetId(policy.bytes(), name.bytes())), BigInteger.ZERO));
  }

  private static boolean sameVersion(List<OrderInput> orders) {
    return orders.stream().map(OrderInput::version).distinct().count() == 1;
  }

  private static boolean fullMatch(List<OrderInput> orders) {
    return orders.stream().allMatch(o -> o.redeemer() == RedeemerAction.FULL_MATCH);
  }

  private static boolean reciprocal(List<OrderInput> orders) {
    OrderInput a = orders.get(0);
    OrderInput b = orders.get(1);
    return sameAsset(a.offer().asset(), b.datum().request().asset())
        && a.offer().amount().equals(b.datum().request().amount())
        && sameAsset(b.offer().asset(), a.datum().request().asset())
        && b.offer().amount().equals(a.datum().request().amount());
  }

  private Optional<Integer> exactPayoutIndex(Transaction tx, OrderInput order) {
    List<Integer> matches = new ArrayList<>();
    for (int i = 0; i < tx.outputs().size(); i++) {
      Transaction.Output out = tx.outputs().get(i);
      if (Arrays.equals(out.address(), order.datum().creator())
          && exactValue(out.value(), order.datum().request())) {
        matches.add(i);
      }
    }
    return matches.size() == 1 ? Optional.of(matches.getFirst()) : Optional.empty();
  }

  private static boolean exactValue(Transaction.Value value, AssetAmount expected) {
    if (!allAssetQuantitiesPositive(value)) {
      return false;
    }
    if (expected.asset().isEmpty()) {
      return BigInteger.valueOf(value.coin()).equals(expected.amount())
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
        HEX.formatHex(order.datum().creator()),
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
