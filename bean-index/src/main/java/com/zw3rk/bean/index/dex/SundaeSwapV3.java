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

import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.cnt.PlutusData;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * SundaeSwap V3 pool-state decoder.
 *
 * <p>Sundae V3 is registered for mainnet pool/order identification. Trade emission remains
 * context-only via {@link #requiresContextTradeDecoder()}, so a deployment without the transaction
 * context decoder fails closed instead of emitting reserve-delta approximations.
 */
public final class SundaeSwapV3 implements DexDef {

  static final byte[] POOL_POLICY =
      HexFormat.of().parseHex("e0302560ced2fdcbfcb2602697df970cd0d6a38f94b32703f51c312b");
  static final String POOL_CRED_HEX = HexFormat.of().formatHex(POOL_POLICY);
  static final byte[] POOL_NFT_LABEL = HexFormat.of().parseHex("000de140"); // CIP-67 label 222
  static final int POOL_ID_BYTES = 28;
  static final int POOL_NFT_NAME_BYTES = POOL_NFT_LABEL.length + POOL_ID_BYTES;
  static final String ORDER_CRED_HEX = "fa6a58bbe2d0ff05534431c8e2f0ef2cbdc1602a8456e4b13c8f3077";

  private static final int FEE_DENOMINATOR = 10_000;
  private static final int FIELD_IDENTIFIER = 0;
  private static final int FIELD_ASSETS = 1;
  private static final int FIELD_BID_FEE = 3;
  private static final int FIELD_ASK_FEE = 4;
  private static final int FIELD_PROTOCOL_FEES = 7;
  private static final int ORDER_FIELD_POOL_IDENT = 0;
  private static final int ORDER_FIELD_DETAILS = 4;
  private static final int ORDER_DETAIL_SWAP = 1;

  @Override
  public Dex dex() {
    return Dex.SUNDAESWAP_V3;
  }

  /** The SundaeSwap V3 pool NFT policy id. Returns a defensive copy. */
  public static byte[] poolPolicy() {
    return POOL_POLICY.clone();
  }

  /** Prefix of encoded pool-NFT asset keys: policy id followed by the CIP-67 pool NFT label. */
  public static byte[] poolNftAssetPrefix() {
    byte[] prefix = new byte[POOL_POLICY.length + POOL_NFT_LABEL.length];
    System.arraycopy(POOL_POLICY, 0, prefix, 0, POOL_POLICY.length);
    System.arraycopy(POOL_NFT_LABEL, 0, prefix, POOL_POLICY.length, POOL_NFT_LABEL.length);
    return prefix;
  }

  /** The SundaeSwap V3 order script payment credential hash. Returns a defensive copy. */
  public static byte[] orderCredentialHash() {
    return HexFormat.of().parseHex(ORDER_CRED_HEX);
  }

  @Override
  public boolean requiresContextTradeDecoder() {
    return true;
  }

  @Override
  public Optional<String> poolIdOf(MultiAsset value) {
    String poolId = null;
    for (Map.Entry<AssetId, BigInteger> e : value.quantities().entrySet()) {
      AssetId a = e.getKey();
      if (e.getValue().signum() <= 0 || !Arrays.equals(a.policyId(), POOL_POLICY)) {
        continue;
      }
      byte[] name = a.assetName();
      if (name.length != POOL_NFT_NAME_BYTES || !startsWith(name, POOL_NFT_LABEL)) {
        continue;
      }
      String id =
          HexFormat.of().formatHex(Arrays.copyOfRange(name, POOL_NFT_LABEL.length, name.length));
      if (poolId != null && !poolId.equals(id)) {
        return Optional.empty();
      }
      poolId = id;
    }
    return Optional.ofNullable(poolId);
  }

  @Override
  public boolean isOrderAddress(byte[] address) {
    return CardanoAddress.paymentCredentialHex(address).map(ORDER_CRED_HEX::equals).orElse(false);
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
                        order.minReceived().asset(), order.minReceived().amount())));
  }

  @Override
  public boolean isSystemAsset(AssetId asset) {
    return Arrays.equals(asset.policyId(), POOL_POLICY);
  }

  @Override
  public Fee feeOf(byte[] inlineDatum) {
    return parseDatum(inlineDatum).map(PoolDatum::fee).orElse(new Fee(0, FEE_DENOMINATOR));
  }

  @Override
  public Optional<PoolState> decodePool(
      MultiAsset value, long coin, byte[] inlineDatum, long slot, long blockNo, String txId) {
    Optional<String> poolId = poolIdOf(value);
    if (poolId.isEmpty()) {
      return Optional.empty();
    }
    Optional<PoolDatum> datum = parseDatum(inlineDatum);
    if (datum.isEmpty() || !poolId.get().equals(datum.get().poolIdHex())) {
      return Optional.empty();
    }
    AssetRef a = datum.get().assetA();
    AssetRef b = datum.get().assetB();
    if (a.equals(b)) {
      return Optional.empty();
    }
    if (!valueMatchesDatumAssets(value, a, b)) {
      return Optional.empty();
    }
    Optional<BigInteger> reserveA = reserve(value, coin, datum.get().protocolFees(), a);
    Optional<BigInteger> reserveB = reserve(value, coin, datum.get().protocolFees(), b);
    if (reserveA.isEmpty() || reserveB.isEmpty()) {
      return Optional.empty();
    }
    Fee fee = datum.get().fee();
    Fee bidFee = datum.get().bidFee();
    Fee askFee = datum.get().askFee();
    return Optional.of(
        new PoolState(
            dex(),
            poolId.get(),
            a.asset(),
            reserveA.get(),
            b.asset(),
            reserveB.get(),
            fee.numerator(),
            fee.denominator(),
            bidFee.numerator(),
            bidFee.denominator(),
            askFee.numerator(),
            askFee.denominator(),
            slot,
            blockNo,
            txId));
  }

  @Override
  public Optional<PoolState> decodePool(
      MultiAsset value,
      long coin,
      byte[] inlineDatum,
      byte[] address,
      long slot,
      long blockNo,
      String txId) {
    if (!isPoolAddress(address)) {
      return Optional.empty();
    }
    return decodePool(value, coin, inlineDatum, slot, blockNo, txId);
  }

  private static boolean isPoolAddress(byte[] address) {
    return address != null
        && CardanoAddress.paymentCredentialHex(address).map(POOL_CRED_HEX::equals).orElse(false);
  }

  /** Explain why a Sundae V3 pool candidate does or does not decode under the current model. */
  public PoolDecodeDiagnostic diagnosePool(
      MultiAsset value, long coin, byte[] inlineDatum, byte[] address) {
    Optional<String> poolId = poolIdOf(value);
    if (poolId.isEmpty()) {
      return PoolDecodeDiagnostic.of(PoolDecodeStatus.NOT_POOL_CANDIDATE);
    }
    if (!isPoolAddress(address)) {
      return PoolDecodeDiagnostic.of(PoolDecodeStatus.WRONG_POOL_ADDRESS, poolId.get());
    }
    if (inlineDatum == null) {
      return PoolDecodeDiagnostic.of(PoolDecodeStatus.MISSING_INLINE_DATUM, poolId.get());
    }
    Optional<RawPoolDatum> raw = parseRawDatum(inlineDatum);
    if (raw.isEmpty()) {
      return PoolDecodeDiagnostic.of(PoolDecodeStatus.MALFORMED_DATUM, poolId.get());
    }
    RawPoolDatum datum = raw.get();
    if (!poolId.get().equals(datum.poolIdHex())) {
      return PoolDecodeDiagnostic.withFees(
          PoolDecodeStatus.POOL_ID_MISMATCH, poolId.get(), datum.bidFee(), datum.askFee());
    }
    if (datum.assetA().equals(datum.assetB())) {
      return PoolDecodeDiagnostic.withFees(
          PoolDecodeStatus.SAME_ASSET_PAIR, poolId.get(), datum.bidFee(), datum.askFee());
    }
    try {
      datum.bidFee().intValueExact();
      datum.askFee().intValueExact();
    } catch (ArithmeticException e) {
      return PoolDecodeDiagnostic.withFees(
          PoolDecodeStatus.MALFORMED_DATUM, poolId.get(), datum.bidFee(), datum.askFee());
    }
    if (!valueMatchesDatumAssets(value, datum.assetA(), datum.assetB())) {
      return PoolDecodeDiagnostic.withFees(
          PoolDecodeStatus.EXTRA_TRADED_ASSET, poolId.get(), datum.bidFee(), datum.askFee());
    }
    PoolDecodeStatus reserveA = reserveStatus(value, coin, datum.protocolFees(), datum.assetA());
    if (reserveA != PoolDecodeStatus.DECODED) {
      return PoolDecodeDiagnostic.withFees(reserveA, poolId.get(), datum.bidFee(), datum.askFee());
    }
    PoolDecodeStatus reserveB = reserveStatus(value, coin, datum.protocolFees(), datum.assetB());
    if (reserveB != PoolDecodeStatus.DECODED) {
      return PoolDecodeDiagnostic.withFees(reserveB, poolId.get(), datum.bidFee(), datum.askFee());
    }
    return PoolDecodeDiagnostic.withFees(
        PoolDecodeStatus.DECODED, poolId.get(), datum.bidFee(), datum.askFee());
  }

  /** Decode the intent of a Sundae V3 swap order datum. Non-swap order variants are ignored. */
  public Optional<SwapOrder> decodeSwapOrder(byte[] inlineDatum) {
    if (inlineDatum == null) {
      return Optional.empty();
    }
    try {
      Optional<ParsedOrderDatum> parsed = parseOrderDatum(inlineDatum);
      if (parsed.isEmpty() || parsed.get().kind() != OrderKind.SWAP) {
        return Optional.empty();
      }
      PlutusData.Constr swap = parsed.get().details();
      if (swap.fields().size() != 2) {
        return Optional.empty();
      }
      Optional<OrderAsset> offer = singletonValue(swap.fields().get(0));
      Optional<OrderAsset> minReceived = singletonValue(swap.fields().get(1));
      if (offer.isEmpty()
          || minReceived.isEmpty()
          || offer.get().asset().equals(minReceived.get().asset())) {
        return Optional.empty();
      }
      return Optional.of(new SwapOrder(parsed.get().poolId(), offer.get(), minReceived.get()));
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  /**
   * Classify a structurally valid Sundae V3 order datum by its detail constructor.
   *
   * <p>This lets readiness tests prove recognized non-swap orders stay fail-closed without confusing
   * them with malformed datums. Unknown detail constructors are reported as {@link
   * OrderKind#UNKNOWN}.
   */
  public Optional<OrderKind> classifyOrder(byte[] inlineDatum) {
    if (inlineDatum == null) {
      return Optional.empty();
    }
    try {
      return parseOrderDatum(inlineDatum).map(ParsedOrderDatum::kind);
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  private static Optional<ParsedOrderDatum> parseOrderDatum(byte[] inlineDatum) {
    PlutusData data = PlutusData.decode(inlineDatum);
    if (!(data instanceof PlutusData.Constr order)
        || order.alternative() != 0
        || order.fields().size() != 6) {
      return Optional.empty();
    }
    Optional<Optional<String>> poolIdent =
        orderPoolIdent(order.fields().get(ORDER_FIELD_POOL_IDENT));
    if (poolIdent.isEmpty()) {
      return Optional.empty();
    }
    PlutusData details = order.fields().get(ORDER_FIELD_DETAILS);
    if (!(details instanceof PlutusData.Constr detail)) {
      return Optional.empty();
    }
    return Optional.of(
        new ParsedOrderDatum(
            poolIdent.get(), OrderKind.fromAlternative(detail.alternative()), detail));
  }

  private static Optional<BigInteger> reserve(
      MultiAsset value, long coin, BigInteger protocolFees, AssetRef asset) {
    if (asset.isAda()) {
      BigInteger reserve = BigInteger.valueOf(coin).subtract(protocolFees);
      return reserve.signum() > 0 ? Optional.of(reserve) : Optional.empty();
    }
    BigInteger amount = value.quantities().get(asset.asset().orElseThrow());
    return amount != null && amount.signum() > 0 ? Optional.of(amount) : Optional.empty();
  }

  private static PoolDecodeStatus reserveStatus(
      MultiAsset value, long coin, BigInteger protocolFees, AssetRef asset) {
    if (asset.isAda() && protocolFees.compareTo(BigInteger.valueOf(coin)) >= 0) {
      return PoolDecodeStatus.PROTOCOL_FEES_EXCEED_COIN;
    }
    return reserve(value, coin, protocolFees, asset).isPresent()
        ? PoolDecodeStatus.DECODED
        : PoolDecodeStatus.MISSING_RESERVE;
  }

  private boolean valueMatchesDatumAssets(MultiAsset value, AssetRef a, AssetRef b) {
    for (Map.Entry<AssetId, BigInteger> e : value.quantities().entrySet()) {
      if (e.getValue().signum() <= 0 || isSystemAsset(e.getKey())) {
        continue;
      }
      if (!a.matches(e.getKey()) && !b.matches(e.getKey())) {
        return false;
      }
    }
    return true;
  }

  private static Optional<PoolDatum> parseDatum(byte[] inlineDatum) {
    try {
      Optional<RawPoolDatum> raw = parseRawDatum(inlineDatum);
      if (raw.isEmpty()) {
        return Optional.empty();
      }
      int bidFee = raw.get().bidFee().intValueExact();
      int askFee = raw.get().askFee().intValueExact();
      return Optional.of(
          new PoolDatum(
              raw.get().poolIdHex(),
              raw.get().assetA(),
              raw.get().assetB(),
              new Fee(bidFee, FEE_DENOMINATOR),
              new Fee(bidFee, FEE_DENOMINATOR),
              new Fee(askFee, FEE_DENOMINATOR),
              raw.get().protocolFees()));
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  private static Optional<RawPoolDatum> parseRawDatum(byte[] inlineDatum) {
    if (inlineDatum == null) {
      return Optional.empty();
    }
    try {
      PlutusData data = PlutusData.decode(inlineDatum);
      if (!(data instanceof PlutusData.Constr c)
          || c.alternative() != 0
          || c.fields().size() <= FIELD_PROTOCOL_FEES) {
        return Optional.empty();
      }
      byte[] id = bytes(c.fields().get(FIELD_IDENTIFIER)).orElse(null);
      Optional<List<AssetRef>> assets = assetPair(c.fields().get(FIELD_ASSETS));
      Optional<BigInteger> bid = integer(c.fields().get(FIELD_BID_FEE));
      Optional<BigInteger> ask = integer(c.fields().get(FIELD_ASK_FEE));
      Optional<BigInteger> protocolFees = integer(c.fields().get(FIELD_PROTOCOL_FEES));
      if (id == null
          || id.length != POOL_ID_BYTES
          || assets.isEmpty()
          || bid.isEmpty()
          || ask.isEmpty()
          || protocolFees.isEmpty()
          || bid.get().signum() < 0
          || ask.get().signum() < 0
          || protocolFees.get().signum() < 0) {
        return Optional.empty();
      }
      return Optional.of(
          new RawPoolDatum(
              HexFormat.of().formatHex(id),
              assets.get().get(0),
              assets.get().get(1),
              bid.get(),
              ask.get(),
              protocolFees.get()));
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  private static Optional<List<AssetRef>> assetPair(PlutusData data) {
    if (!(data instanceof PlutusData.DataList list) || list.items().size() != 2) {
      return Optional.empty();
    }
    Optional<AssetRef> a = assetRef(list.items().get(0));
    Optional<AssetRef> b = assetRef(list.items().get(1));
    if (a.isEmpty() || b.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(List.of(a.get(), b.get()));
  }

  private static Optional<AssetRef> assetRef(PlutusData data) {
    List<PlutusData> fields;
    if (data instanceof PlutusData.DataList list) {
      fields = list.items();
    } else if (data instanceof PlutusData.Constr c && c.alternative() == 0) {
      fields = c.fields();
    } else {
      return Optional.empty();
    }
    if (fields.size() != 2) {
      return Optional.empty();
    }
    Optional<byte[]> policy = bytes(fields.get(0));
    Optional<byte[]> name = bytes(fields.get(1));
    if (policy.isEmpty() || name.isEmpty()) {
      return Optional.empty();
    }
    if (policy.get().length == 0 && name.get().length == 0) {
      return Optional.of(AssetRef.ADA);
    }
    if (policy.get().length != 28 || name.get().length > 32) {
      return Optional.empty();
    }
    return Optional.of(new AssetRef(Optional.of(new AssetId(policy.get(), name.get()))));
  }

  private static Optional<Optional<String>> orderPoolIdent(PlutusData data) {
    if (!(data instanceof PlutusData.Constr option)) {
      return Optional.empty();
    }
    if (option.alternative() == 1 && option.fields().isEmpty()) {
      return Optional.of(Optional.empty());
    }
    if (option.alternative() != 0 || option.fields().size() != 1) {
      return Optional.empty();
    }
    Optional<byte[]> id = bytes(option.fields().get(0));
    if (id.isEmpty() || id.get().length != POOL_ID_BYTES) {
      return Optional.empty();
    }
    return Optional.of(Optional.of(HexFormat.of().formatHex(id.get())));
  }

  private static Optional<OrderAsset> singletonValue(PlutusData data) {
    if (!(data instanceof PlutusData.DataList tuple) || tuple.items().size() != 3) {
      return Optional.empty();
    }
    Optional<AssetRef> asset =
        assetRef(new PlutusData.DataList(List.of(tuple.items().get(0), tuple.items().get(1))));
    Optional<BigInteger> amount = integer(tuple.items().get(2));
    if (asset.isEmpty() || amount.isEmpty() || amount.get().signum() <= 0) {
      return Optional.empty();
    }
    return Optional.of(new OrderAsset(asset.get().asset(), amount.get()));
  }

  private static Optional<byte[]> bytes(PlutusData data) {
    return data instanceof PlutusData.DataBytes b ? Optional.of(b.bytes()) : Optional.empty();
  }

  private static Optional<BigInteger> integer(PlutusData data) {
    return data instanceof PlutusData.DataInt i ? Optional.of(i.value()) : Optional.empty();
  }

  private static boolean startsWith(byte[] actual, byte[] prefix) {
    if (actual.length < prefix.length) {
      return false;
    }
    for (int i = 0; i < prefix.length; i++) {
      if (actual[i] != prefix[i]) {
        return false;
      }
    }
    return true;
  }

  public enum PoolDecodeStatus {
    NOT_POOL_CANDIDATE,
    WRONG_POOL_ADDRESS,
    MISSING_INLINE_DATUM,
    MALFORMED_DATUM,
    POOL_ID_MISMATCH,
    SAME_ASSET_PAIR,
    ASYMMETRIC_FEES,
    EXTRA_TRADED_ASSET,
    MISSING_RESERVE,
    PROTOCOL_FEES_EXCEED_COIN,
    DECODED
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
      if (alternative == 0) {
        return STRATEGY;
      }
      if (alternative == ORDER_DETAIL_SWAP) {
        return SWAP;
      }
      if (alternative == 2) {
        return DEPOSIT;
      }
      if (alternative == 3) {
        return WITHDRAWAL;
      }
      if (alternative == 4) {
        return DONATION;
      }
      if (alternative == 5) {
        return RECORD;
      }
      return UNKNOWN;
    }
  }

  public record PoolDecodeDiagnostic(
      PoolDecodeStatus status,
      Optional<String> poolId,
      Optional<BigInteger> bidFee,
      Optional<BigInteger> askFee) {
    static PoolDecodeDiagnostic of(PoolDecodeStatus status) {
      return new PoolDecodeDiagnostic(status, Optional.empty(), Optional.empty(), Optional.empty());
    }

    static PoolDecodeDiagnostic of(PoolDecodeStatus status, String poolId) {
      return new PoolDecodeDiagnostic(
          status, Optional.of(poolId), Optional.empty(), Optional.empty());
    }

    static PoolDecodeDiagnostic withFees(
        PoolDecodeStatus status, String poolId, BigInteger bidFee, BigInteger askFee) {
      return new PoolDecodeDiagnostic(
          status, Optional.of(poolId), Optional.of(bidFee), Optional.of(askFee));
    }

    boolean hasDirectionalFees() {
      return bidFee.isPresent() && askFee.isPresent() && !bidFee.get().equals(askFee.get());
    }
  }

  private record RawPoolDatum(
      String poolIdHex,
      AssetRef assetA,
      AssetRef assetB,
      BigInteger bidFee,
      BigInteger askFee,
      BigInteger protocolFees) {}

  private record PoolDatum(
      String poolIdHex,
      AssetRef assetA,
      AssetRef assetB,
      Fee fee,
      Fee bidFee,
      Fee askFee,
      BigInteger protocolFees) {}

  private record ParsedOrderDatum(
      Optional<String> poolId, OrderKind kind, PlutusData.Constr details) {}

  public record SwapOrder(Optional<String> poolId, OrderAsset offer, OrderAsset minReceived) {}

  public record OrderAsset(Optional<AssetId> asset, BigInteger amount) {
    public boolean isAda() {
      return asset.isEmpty();
    }
  }

  private record AssetRef(Optional<AssetId> asset) {
    static final AssetRef ADA = new AssetRef(Optional.empty());

    boolean isAda() {
      return asset.isEmpty();
    }

    boolean matches(AssetId other) {
      return asset.filter(a -> a.equals(other)).isPresent();
    }
  }
}
