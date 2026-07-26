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
package com.zw3rk.bean.dex.pending;

import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.Optional;

/** Owner-neutral SundaeSwap V3 pending-order definition. */
public final class SundaeSwapV3OrderDef implements DexOrderDef {

  static final String ORDER_CRED_HEX = "fa6a58bbe2d0ff05534431c8e2f0ef2cbdc1602a8456e4b13c8f3077";
  private static final int POOL_ID_BYTES = 28;
  private static final int ORDER_FIELD_POOL_IDENT = 0;
  private static final int ORDER_FIELD_DETAILS = 4;

  @Override
  public Dex dex() {
    return Dex.SUNDAESWAP_V3;
  }

  @Override
  public boolean isOrderAddress(byte[] address) {
    return PendingOrderAddress.hasPaymentCredential(address, ORDER_CRED_HEX);
  }

  @Override
  public Optional<DexOrderIntent> decodeOrderIntent(
      MultiAsset value, long coin, byte[] inlineDatum) {
    return decodeSwapOrder(inlineDatum)
        .map(
            order ->
                DexOrderIntent.swapExactIn(
                    order.poolId(),
                    new DexOrderIntent.AssetAmount(order.offer().asset(), order.offer().amount()),
                    new DexOrderIntent.AssetAmount(
                        order.minimumReceived().asset(), order.minimumReceived().amount())));
  }

  public Optional<SwapOrder> decodeSwapOrder(byte[] inlineDatum) {
    if (inlineDatum == null) {
      return Optional.empty();
    }
    try {
      Optional<ParsedOrderDatum> parsed = parseOrderDatum(inlineDatum);
      if (parsed.isEmpty() || parsed.get().kind() != OrderKind.SWAP) {
        return Optional.empty();
      }
      PendingPlutusData.Constr swap = parsed.get().details();
      if (swap.fields().size() != 2) {
        return Optional.empty();
      }
      Optional<OrderAsset> offer = singletonValue(swap.fields().get(0));
      Optional<OrderAsset> minimumReceived = singletonValue(swap.fields().get(1));
      if (offer.isEmpty()
          || minimumReceived.isEmpty()
          || offer.get().asset().equals(minimumReceived.get().asset())) {
        return Optional.empty();
      }
      return Optional.of(new SwapOrder(parsed.get().poolId(), offer.get(), minimumReceived.get()));
    } catch (RuntimeException exception) {
      return Optional.empty();
    }
  }

  public Optional<OrderKind> classifyOrder(byte[] inlineDatum) {
    if (inlineDatum == null) {
      return Optional.empty();
    }
    try {
      return parseOrderDatum(inlineDatum).map(ParsedOrderDatum::kind);
    } catch (RuntimeException exception) {
      return Optional.empty();
    }
  }

  private static Optional<ParsedOrderDatum> parseOrderDatum(byte[] inlineDatum) {
    PendingPlutusData data = PendingPlutusData.decode(inlineDatum);
    if (!(data instanceof PendingPlutusData.Constr order)
        || order.alternative() != 0
        || order.fields().size() != 6) {
      return Optional.empty();
    }
    Optional<Optional<String>> poolIdent =
        orderPoolIdent(order.fields().get(ORDER_FIELD_POOL_IDENT));
    if (poolIdent.isEmpty()) {
      return Optional.empty();
    }
    PendingPlutusData details = order.fields().get(ORDER_FIELD_DETAILS);
    if (!(details instanceof PendingPlutusData.Constr detail)) {
      return Optional.empty();
    }
    return Optional.of(
        new ParsedOrderDatum(
            poolIdent.get(), OrderKind.fromAlternative(detail.alternative()), detail));
  }

  private static Optional<Optional<String>> orderPoolIdent(PendingPlutusData data) {
    if (!(data instanceof PendingPlutusData.Constr option)) {
      return Optional.empty();
    }
    if (option.alternative() == 1 && option.fields().isEmpty()) {
      return Optional.of(Optional.empty());
    }
    if (option.alternative() != 0 || option.fields().size() != 1) {
      return Optional.empty();
    }
    Optional<byte[]> id = bytes(option.fields().getFirst());
    if (id.isEmpty() || id.get().length != POOL_ID_BYTES) {
      return Optional.empty();
    }
    return Optional.of(Optional.of(HexFormat.of().formatHex(id.get())));
  }

  private static Optional<OrderAsset> singletonValue(PendingPlutusData data) {
    if (!(data instanceof PendingPlutusData.DataList tuple) || tuple.items().size() != 3) {
      return Optional.empty();
    }
    Optional<Optional<AssetId>> asset = asset(tuple.items().get(0), tuple.items().get(1));
    Optional<BigInteger> amount = integer(tuple.items().get(2));
    if (asset.isEmpty() || amount.isEmpty() || amount.get().signum() <= 0) {
      return Optional.empty();
    }
    return Optional.of(new OrderAsset(asset.get(), amount.get()));
  }

  private static Optional<Optional<AssetId>> asset(
      PendingPlutusData policyData, PendingPlutusData nameData) {
    Optional<byte[]> policy = bytes(policyData);
    Optional<byte[]> name = bytes(nameData);
    if (policy.isEmpty() || name.isEmpty()) {
      return Optional.empty();
    }
    if (policy.get().length == 0 && name.get().length == 0) {
      return Optional.of(Optional.empty());
    }
    if (policy.get().length != 28 || name.get().length > 32) {
      return Optional.empty();
    }
    return Optional.of(Optional.of(new AssetId(policy.get(), name.get())));
  }

  private static Optional<byte[]> bytes(PendingPlutusData data) {
    return data instanceof PendingPlutusData.DataBytes bytes
        ? Optional.of(bytes.bytes())
        : Optional.empty();
  }

  private static Optional<BigInteger> integer(PendingPlutusData data) {
    return data instanceof PendingPlutusData.DataInt integer
        ? Optional.of(integer.value())
        : Optional.empty();
  }

  public enum OrderKind {
    STRATEGY,
    SWAP,
    DEPOSIT,
    WITHDRAWAL,
    DONATION,
    RECORD,
    UNKNOWN;

    static OrderKind fromAlternative(long alternative) {
      return switch ((int) alternative) {
        case 0 -> STRATEGY;
        case 1 -> SWAP;
        case 2 -> DEPOSIT;
        case 3 -> WITHDRAWAL;
        case 4 -> DONATION;
        case 5 -> RECORD;
        default -> UNKNOWN;
      };
    }
  }

  public record SwapOrder(Optional<String> poolId, OrderAsset offer, OrderAsset minimumReceived) {}

  public record OrderAsset(Optional<AssetId> asset, BigInteger amount) {
    boolean isAda() {
      return asset.isEmpty();
    }
  }

  private record ParsedOrderDatum(
      Optional<String> poolId, OrderKind kind, PendingPlutusData.Constr details) {}
}
