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

  /** The canonical CBOR bytes of {@code ma}, byte-identical to the reference {@code MultiAsset} encoder. */
  static byte[] encodeMultiAsset(MultiAsset ma) {
    CborWriter w = new CborWriter();
    encodeMultiAsset(w, ma);
    return w.toByteArray();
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
   * The coin as the unsigned integer the wire carries. A {@code value} coin is a {@code Word64}
   * (cardano-ledger {@code a8202cd7f3}, eras/mary/impl/.../Mary/Value.hs:299-303: {@code
   * decodeWord64}); bean keeps its raw 64 bits in a signed {@code long}, so a coin of 2^63 or more
   * reads negative and must be widened before it is written, or it would come back as a negative
   * integer. No ledger coin approaches 2^63 (supply is about 4.5e16), so this only matters for
   * bytes a decoder accepts and a ledger rule later refuses.
   */
  private static BigInteger coin(Transaction.Value value) {
    return ValueConservation.u64(value.coin());
  }

  private static void encodeMultiAsset(CborWriter w, MultiAsset ma) {
    // Regroup the flat (policyId, assetName) -> qty map into policyId -> (assetName -> qty), with
    // both levels sorted by lexicographic unsigned-byte order (the reference's Map key order).
    // CBOR-36: cardano-ledger's encodeMapSkel (Binary/Encoding/Encoder.hs:402-407, 432-443)
    // writes indefinite-length map framing (2 overhead bytes: 0xbf ... 0xff) whenever a map
    // has MORE than 23 entries, so the byte measure used by OutputTooBigUTxO must do the same.
    var byPolicy = ma.groupedReadOnly(LEX);
    boolean outerIndef = byPolicy.size() > 23;
    if (outerIndef) {
      w.beginIndefiniteMap();
    } else {
      w.writeMapHeader(byPolicy.size());
    }
    byPolicy.forEach(
        (policy, assets) -> {
          w.writeBytes(policy);
          boolean innerIndef = assets.size() > 23;
          if (innerIndef) {
            w.beginIndefiniteMap();
          } else {
            w.writeMapHeader(assets.size());
          }
          assets.forEach(
              (name, amount) -> {
                w.writeBytes(name);
                w.writeInteger(amount);
              });
          if (innerIndef) {
            w.writeBreak();
          }
        });
    if (outerIndef) {
      w.writeBreak();
    }
  }
}
