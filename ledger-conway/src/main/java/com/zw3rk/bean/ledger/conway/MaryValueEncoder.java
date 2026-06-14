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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.cbor.CborWriter;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Map;
import java.util.TreeMap;

/**
 * A byte-identical re-encoder for a Conway/Mary {@code value} (coin + native-asset bundle),
 * matching cardano-ledger {@code Cardano.Ledger.Mary.Value}'s {@code EncCBOR MaryValue}:
 *
 * <ul>
 *   <li>an <b>ada-only</b> value (empty multi-asset) is just the coin — {@code encCBOR c};
 *   <li>a <b>multi-asset</b> value is {@code [coin, multiasset]} ({@code encodeListLen 2}).
 * </ul>
 *
 * <p>The multi-asset is a nested CBOR map {@code policyId -> (assetName -> quantity)}. The
 * reference stores it as a Haskell {@code Map} and re-serializes in ascending key order; for {@code
 * PolicyID} (a {@code ScriptHash}) and {@code AssetName} (a {@code ShortByteString}) that {@code
 * Ord} is <em>pure lexicographic unsigned-byte order</em> — shorter-prefix-less, <em>not</em> CBOR
 * length-first canonical order. We therefore sort with {@link Arrays#compareUnsigned} at both
 * levels. Coin and asset quantities go through {@link CborWriter#writeInteger}, which emits the
 * same canonical uint64 / nint64 / bignum forms as cborg. The result is byte-for-byte what the node
 * would produce, so {@link #encodedSize} gives the exact {@code BSL.length (serialize v)} that
 * cardano-ledger's {@code OutputTooBigUTxO} (maxValueSize) check measures.
 *
 * <p>bean's {@link MultiAsset} is a <em>flat</em> {@code (policyId, assetName) -> quantity} map, so
 * we regroup it by policy before emitting. Non-canonical wire encodings (e.g. the on-chain {@code
 * [coin, {}]} empty-multiasset form, which decodes to an empty bundle) collapse to the canonical
 * shorter form here — exactly the value the node measures.
 */
public final class MaryValueEncoder {

  private MaryValueEncoder() {}

  /** Ascending Haskell {@code Ord} on {@code ScriptHash}/{@code ShortByteString} keys. */
  private static final Comparator<byte[]> LEX = Arrays::compareUnsigned;

  /** The canonical CBOR bytes of {@code value}, byte-identical to the reference encoder. */
  public static byte[] encode(Transaction.Value value) {
    CborWriter w = new CborWriter();
    encodeInto(w, value);
    return w.toByteArray();
  }

  /**
   * The canonical serialized size of {@code value} — the measure node's maxValueSize check uses.
   */
  public static int encodedSize(Transaction.Value value) {
    return encode(value).length;
  }

  static void encodeInto(CborWriter w, Transaction.Value value) {
    MultiAsset ma = value.multiAsset();
    if (ma.isEmpty()) {
      w.writeInteger(coin(value)); // ada-only: just the coin
      return;
    }
    w.writeArrayHeader(2);
    w.writeInteger(coin(value));
    encodeMultiAsset(w, ma);
  }

  /**
   * Coin is a non-negative lovelace amount; total supply (~45e15) is far within {@code long}, so
   * the value is always representable and non-negative.
   */
  private static BigInteger coin(Transaction.Value value) {
    return BigInteger.valueOf(value.coin());
  }

  private static void encodeMultiAsset(CborWriter w, MultiAsset ma) {
    // Regroup the flat (policyId, assetName) -> qty map into policyId -> (assetName -> qty), with
    // both levels sorted by lexicographic unsigned-byte order (the reference's Map key order).
    TreeMap<byte[], TreeMap<byte[], BigInteger>> byPolicy = new TreeMap<>(LEX);
    for (Map.Entry<AssetId, BigInteger> entry : ma.quantities().entrySet()) {
      AssetId id = entry.getKey();
      byPolicy
          .computeIfAbsent(id.policyId(), p -> new TreeMap<>(LEX))
          .put(id.assetName(), entry.getValue());
    }
    w.writeMapHeader(byPolicy.size());
    for (Map.Entry<byte[], TreeMap<byte[], BigInteger>> policy : byPolicy.entrySet()) {
      w.writeBytes(policy.getKey());
      TreeMap<byte[], BigInteger> assets = policy.getValue();
      w.writeMapHeader(assets.size());
      for (Map.Entry<byte[], BigInteger> asset : assets.entrySet()) {
        w.writeBytes(asset.getKey());
        w.writeInteger(asset.getValue());
      }
    }
  }
}
