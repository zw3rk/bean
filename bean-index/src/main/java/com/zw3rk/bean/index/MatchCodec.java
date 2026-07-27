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
package com.zw3rk.bean.index;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A compact, byte-exact CBOR codec for {@link Match} (ADR-0011, Tier&nbsp;0 off-heap) — the value
 * encoding {@code SegmentMatchStore} writes into an off-heap {@code IndexSegment}. The round-trip
 * is lossless ({@code decode(encode(m)).equals(m)}): every field (ref, indices, address, coin, the
 * asset bundle, the datum kind/hash/inline, the reference-script hash, and the create/spend
 * lifecycle) is preserved.
 */
public final class MatchCodec {

  private MatchCodec() {}

  /** Encode a match to its CBOR bytes. */
  public static byte[] encode(Match m) {
    CborWriter w = new CborWriter().writeArrayHeader(10);
    w.writeBytes(m.ref().txId());
    w.writeUInt(m.ref().index());
    w.writeUInt(m.transactionIndex());
    w.writeBytes(m.address());
    w.writeUInt(m.coin());
    encodeAssets(w, m.assets());
    encodeDatum(w, m.datum());
    writeBytesOrNull(w, m.scriptHash());
    encodePoint(w, m.createdAt());
    encodeSpend(w, m.spent().orElse(null));
    return w.toByteArray();
  }

  /** Decode a match from its CBOR bytes. */
  public static Match decode(byte[] bytes) {
    CborReader r = new CborReader(MemorySegment.ofArray(bytes));
    r.readArrayHeader(); // 10
    OutputRef ref = new OutputRef(bytes(r), r.readUInt());
    int transactionIndex = (int) r.readUInt();
    byte[] address = bytes(r);
    long coin = r.readUInt();
    MultiAsset assets = decodeAssets(r);
    Match.DatumRef datum = decodeDatum(r);
    byte[] scriptHash = readBytesOrNull(r);
    IndexPoint createdAt = decodePoint(r);
    Match.Spend spend = decodeSpend(r);

    Match created =
        Match.created(ref, transactionIndex, address, coin, assets, datum, scriptHash, createdAt);
    return spend == null ? created : created.withSpend(spend);
  }

  /**
   * Encode <b>just</b> a match's spend (the off-heap spend-side store, ADR-0021 #130). Storing the
   * spend in a separate map keyed by the same output-ref lets the create record stay immutable in
   * the matches map — a spend never rewrites it, so the matches {@code .dat} carries no dead-space.
   * The byte format is exactly the spend arm of {@link #encode}, so a future migration is trivial.
   */
  public static byte[] encodeSpend(Match.Spend spend) {
    CborWriter w = new CborWriter();
    encodeSpend(w, spend);
    return w.toByteArray();
  }

  /** Decode a standalone spend written by {@link #encodeSpend(Match.Spend)}. */
  public static Match.Spend decodeSpend(byte[] bytes) {
    return decodeSpend(new CborReader(MemorySegment.ofArray(bytes)));
  }

  // ---- components ------------------------------------------------------------------------------

  private static void encodeAssets(CborWriter w, MultiAsset assets) {
    Map<AssetId, BigInteger> q = assets.quantities();
    w.writeArrayHeader(q.size());
    for (Map.Entry<AssetId, BigInteger> e : q.entrySet()) {
      w.writeArrayHeader(3).writeBytes(e.getKey().policyId()).writeBytes(e.getKey().assetName());
      w.writeInteger(e.getValue());
    }
  }

  private static MultiAsset decodeAssets(CborReader r) {
    long n = r.readArrayHeader();
    if (n == 0) {
      return MultiAsset.EMPTY;
    }
    Map<AssetId, BigInteger> q = new LinkedHashMap<>();
    for (long i = 0; i < n; i++) {
      r.readArrayHeader(); // 3
      byte[] policy = bytes(r);
      byte[] name = bytes(r);
      q.put(new AssetId(policy, name), decodeAssetQuantity(r));
    }
    return new MultiAsset(q);
  }

  /**
   * Read the arbitrary-precision integer form emitted by {@link CborWriter#writeInteger}.
   *
   * <p>{@link CborReader#readBigInteger()} deliberately handles only the ledger quantity range
   * encoded directly as major type 0/1. Match persistence has historically allowed wider Kalxas
   * quantities, whose existing bytes use RFC 8949 tags 2/3 around an unsigned magnitude.
   */
  private static BigInteger decodeAssetQuantity(CborReader r) {
    if (r.peekMajorType() != 6) {
      return r.readBigInteger();
    }

    long tag = r.readTag();
    if (tag != 2 && tag != 3) {
      throw new CborException("expected asset quantity bignum tag 2/3 but found tag " + tag);
    }
    BigInteger magnitude = new BigInteger(1, bytes(r));
    return tag == 2 ? magnitude : BigInteger.valueOf(-1).subtract(magnitude);
  }

  private static void encodeDatum(CborWriter w, Match.DatumRef datum) {
    w.writeArrayHeader(3).writeUInt(datum.kind().ordinal());
    writeBytesOrNull(w, datum.hash());
    writeBytesOrNull(w, datum.inline());
  }

  private static Match.DatumRef decodeDatum(CborReader r) {
    r.readArrayHeader(); // 3
    int kind = (int) r.readUInt();
    byte[] hash = readBytesOrNull(r);
    byte[] inline = readBytesOrNull(r);
    return switch (Match.DatumRef.Kind.values()[kind]) {
      case NONE -> Match.DatumRef.NONE;
      case HASH -> Match.DatumRef.ofHash(hash);
      case INLINE -> Match.DatumRef.ofInline(hash, inline);
    };
  }

  private static void encodePoint(CborWriter w, IndexPoint p) {
    w.writeArrayHeader(2).writeUInt(p.slot()).writeBytes(p.hash());
  }

  private static IndexPoint decodePoint(CborReader r) {
    r.readArrayHeader(); // 2
    return new IndexPoint(r.readUInt(), bytes(r));
  }

  private static void encodeSpend(CborWriter w, Match.Spend spend) {
    if (spend == null) {
      w.writeNull();
      return;
    }
    w.writeArrayHeader(5);
    encodePoint(w, spend.point());
    w.writeBytes(spend.spendingTxId());
    w.writeUInt(spend.inputIndex());
    writeBytesOrNull(w, spend.redeemer());
  }

  private static Match.Spend decodeSpend(CborReader r) {
    if (r.peekMajorType() == 7) {
      r.readNull();
      return null;
    }
    r.readArrayHeader(); // 5
    IndexPoint point = decodePoint(r);
    byte[] spendingTxId = bytes(r);
    long inputIndex = r.readUInt();
    byte[] redeemer = readBytesOrNull(r);
    return new Match.Spend(point, spendingTxId, inputIndex, redeemer);
  }

  // ---- helpers ---------------------------------------------------------------------------------

  private static byte[] bytes(CborReader r) {
    return r.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }

  private static void writeBytesOrNull(CborWriter w, byte[] b) {
    if (b == null) {
      w.writeNull();
    } else {
      w.writeBytes(b);
    }
  }

  private static byte[] readBytesOrNull(CborReader r) {
    if (r.peekMajorType() == 7) {
      r.readNull();
      return null;
    }
    return bytes(r);
  }
}
