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

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Decoder for the on-disk MemPack {@code CompactForm (MaryValue)} — the coin and native-asset
 * bundle of a {@code BabbageTxOut} (constructor tags 0/1/4/5). Verified against cardano-ledger
 * {@code Cardano.Ledger.Mary.Value} (commit {@code faa7a9dc347697b11d4da5b7818b1731e11aeeef}); see
 * lode/research/ledger/snapshot-format.md.
 *
 * <p>Layout: a 1-byte value tag (0 = ada-only, 1 = multi-asset), then a VarLen coin. For
 * multi-asset there follow a VarLen entry count {@code n} and a length-prefixed {@code rep} blob of
 * five regions (all offsets relative to the rep start, all fixed-width words host-endian):
 *
 * <pre>
 *   A quantities    n × u64   at  8·i
 *   B policy offsets n × u16   at  8·n + 2·i
 *   C name offsets   n × u16   at 10·n + 2·i
 *   D unique 28-byte policy ids (pointed at by B)
 *   E unique asset-name bytes  (pointed at by C; lengths by offset-differencing)
 * </pre>
 *
 * <p>That flat layout is the pre-12.0.0 (snapshot encoding v1/v2) form. cardano-node 12.0.0
 * (snapshot encoding v3) carries the {@code packMultiAssetM} sequential form instead — upstream
 * cardano-ledger {@code 61438f022714696b1f60fcc928eee8983e2300a8} ("Change MaryValue compaction
 * algorithm using MemPack", 2026-12-23, in 12.0.0's CHaP index-state of 2026-12-24), {@code
 * eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs} {@code instance MemPack CompactValue :535},
 * {@code packMultiAssetM} (:868) / {@code unpackMultiAssetM} (:904): tag 1, VarLen coin, a
 * VarLen {@code rep} length (a MemPack {@code ByteArray} — NO asset-count field), then inside the
 * rep, policies and asset names each in strictly descending order:
 *
 * <pre>
 *   VarLen policyCount
 *   per policy: 28-byte policyId, VarLen assetCount
 *   per asset:  1 header byte (top 6 bits = asset-name length, bottom 2 bits = quantity width
 *               code 0/1/2/3 → 1/2/4/8 bytes), the quantity little-endian in that width, then
 *               the asset-name bytes
 * </pre>
 *
 * <p>The writer picks the narrowest width that fits the quantity ({@code sizeBucket}, :800); the
 * reader accepts any width. Quantities are unsigned {@code [0, 2^64-1]} ({@code fromIntegerST}
 * refuses negatives and overflow on the Integer path), so there is no signed/negative form to
 * handle. {@link #decodeValue(MemorySegment, long[], boolean)} selects the layout from the
 * snapshot encoding version; the two-argument form keeps the legacy v1/v2 reading.</p>
 *
 * <p>Every offset in B and C must point past regions A-C and stay inside the rep, a name is at most
 * 32 bytes, and an asset id is written once (see {@link #decodeRep}). A rep that breaks one of
 * these is refused with {@link IllegalStateException}.
 */
public final class MaryCompactValue {

  private MaryCompactValue() {}

  // On-disk MemPack words are written in the producer's host order — little-endian
  // for every real Cardano snapshot. Matches the Addr28Extra read in Addresses.
  // Pinned to LITTLE_ENDIAN: on a little-endian JVM that is nativeOrder().
  private static final ValueLayout.OfLong LONG_NATIVE =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
  private static final ValueLayout.OfShort SHORT_NATIVE =
      ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.nativeOrder());

  private static final int POLICY_ID_BYTES = 28; // Blake2b-224 script hash
  private static final int ASSET_NAME_MAX_BYTES = 32; // DecCBOR AssetName, Mary/Value.hs:126-135

  private static final BigInteger TWO_POW_64 = BigInteger.ONE.shiftLeft(64);

  /**
   * Decode the value at {@code pos[0]} (just after the CompactAddr), advancing {@code pos} past it.
   * Returns the coin and (possibly empty) asset bundle.
   */
  public static Transaction.Value decodeValue(MemorySegment seg, long[] pos) {
    return decodeValue(seg, pos, false);
  }

  /**
   * As {@link #decodeValue(MemorySegment, long[])}, selecting the multi-asset rep layout by
   * snapshot encoding version: {@code compactValueV3} (encoding v3, cardano-node 12.0.0) reads the
   * length-prefixed sequential {@code packMultiAssetM} rep with NO asset-count field; {@code
   * false} reads the legacy v1/v2 flat rep (VarLen entry count, then the rep). The ada-only tag
   * is byte-identical in both.
   */
  public static Transaction.Value decodeValue(
      MemorySegment seg, long[] pos, boolean compactValueV3) {
    int valueTag = u8(seg, pos);
    long coin = MemPackVarLen.word63(seg, pos, "CompactValue coin");
    if (valueTag == 0) {
      return new Transaction.Value(coin, MultiAsset.EMPTY); // ada-only
    }
    if (valueTag != 1) {
      throw new IllegalStateException("unknown CompactValue tag " + valueTag);
    }
    if (compactValueV3) {
      int repLen = MemPackVarLen.length(seg, pos, "CompactValue rep");
      long repBase = pos[0];
      MultiAsset assets = decodeRepV3(seg, repBase, repLen);
      pos[0] += repLen; // advance past the rep
      return new Transaction.Value(coin, assets);
    }
    long count = MemPackVarLen.word32(seg, pos, "CompactValue asset count");
    int repLen = MemPackVarLen.length(seg, pos, "CompactValue rep");
    // Regions A-C take 12 bytes per entry, so a count the rep cannot hold is malformed. Checking it
    // here also keeps the count well inside int range: it can never become negative (L-SNAP).
    if (count > repLen / 12) {
      throw new IllegalStateException(
          "CompactValue asset count " + count + " does not fit its " + repLen + "-byte rep");
    }
    int n = (int) count;
    long repBase = pos[0];
    MultiAsset assets = decodeRep(seg, repBase, repLen, n);
    pos[0] += repLen; // advance past the rep
    return new Transaction.Value(coin, assets);
  }

  /**
   * Decode the {@code rep} blob's {@code n} {@code (policyId, assetName, quantity)} entries into an
   * asset bundle. The caller has checked that regions A-C fit the rep ({@code 12n <= repLen}), as
   * {@link #decodeValue} does.
   *
   * <p>The bounds are the writer's, cardano-ledger {@code a8202cd7f3}, {@code
   * eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs}, function {@code to} ({@code :591-711}):
   *
   * <ul>
   *   <li>a policy offset is {@code 12n + 28k}, inside region D ({@code pidOffsetMap}, {@code
   *       :676-683}), so its 28 bytes start at or after {@code 12n} and end inside the rep;
   *   <li>a name offset is the start of region E plus the lengths of the names before it ({@code
   *       assetNameOffsetMap}, {@code :695-700}), so it lies in {@code [12n, repLen]}; the empty
   *       name points at the rep end ({@code repSize}, {@code :707});
   *   <li>a name is at most 32 bytes ({@code DecCBOR AssetName}, {@code :126-135});
   *   <li>the triples come from the nested map ({@code gettriples}, {@code :665}, {@code
   *       :932-940}), so an asset id appears once.
   * </ul>
   *
   * <p>The Haskell reader {@code from} ({@code :741-796}) does not check them: it "assume[s]" an
   * offset points into region D or E ({@code :581}, {@code :587-588}) and adds the quantities of a
   * repeated triple ({@code valueFromList}, {@code :912-916}). Trusting the rep the same way turns
   * one that no writer produces into a live output: an asset id read from the quantity and offset
   * words or from the bytes after the rep, or a summed quantity above {@code 2^64-1} (P13). Such a
   * rep is refused here, as {@code LedgerSnapshotCodec.decodeAssets} refuses the same bytes.
   * Regression: {@code Regression_p13_compact_value_offsets_and_repeated_rows}.
   *
   * @throws IllegalStateException if an offset leaves the rep's regions D and E, a name is longer
   *     than 32 bytes, or an asset id is written twice
   */
  public static MultiAsset decodeRep(MemorySegment seg, long repBase, long repLen, int n) {
    if (n <= 0) {
      return MultiAsset.EMPTY;
    }
    // Regions A-C; D and E follow. decodeValue has checked that they fit the rep (12n <= repLen).
    long headerBytes = 12L * n;
    // Asset-name lengths are not stored: a name runs from its offset to the next
    // distinct greater offset (or the rep end). Collect the boundary offsets.
    long[] boundaries = new long[n + 1];
    boundaries[0] = repLen; // the rep end terminates the last (and any empty) name
    for (int i = 0; i < n; i++) {
      long nameOff = u16(seg, repBase + 10L * n + 2L * i); // region C
      if (nameOff < headerBytes || nameOff > repLen) {
        throw new IllegalStateException(
            "CompactValue asset-name offset "
                + nameOff
                + " is outside ["
                + headerBytes
                + ", "
                + repLen
                + "] of its rep");
      }
      boundaries[i + 1] = nameOff;
    }
    Arrays.sort(boundaries);
    Map<AssetId, BigInteger> quantities = HashMap.newHashMap(n);
    for (int i = 0; i < n; i++) {
      BigInteger quantity = unsignedWord64(seg.get(LONG_NATIVE, repBase + 8L * i)); // region A
      long policyOff = u16(seg, repBase + 8L * n + 2L * i); // region B
      long nameOff = u16(seg, repBase + 10L * n + 2L * i); // region C
      if (policyOff < headerBytes || policyOff > repLen - POLICY_ID_BYTES) {
        throw new IllegalStateException(
            "CompactValue policy-id offset "
                + policyOff
                + " is outside ["
                + headerBytes
                + ", "
                + (repLen - POLICY_ID_BYTES)
                + "] of its rep");
      }
      byte[] policyId = slice(seg, repBase + policyOff, POLICY_ID_BYTES);
      long next = nextHigher(boundaries, nameOff, repLen); // next distinct offset, else rep end
      int nameLen = (int) (next - nameOff);
      if (nameLen > ASSET_NAME_MAX_BYTES) {
        throw new IllegalStateException(
            "CompactValue asset name of " + nameLen + " bytes exceeds " + ASSET_NAME_MAX_BYTES);
      }
      byte[] assetName = slice(seg, repBase + nameOff, nameLen);
      AssetId assetId = new AssetId(policyId, assetName);
      if (quantities.putIfAbsent(assetId, quantity) != null) {
        throw new IllegalStateException("CompactValue rep writes asset " + assetId + " twice");
      }
    }
    return new MultiAsset(quantities);
  }

  /**
   * Decode a v3 (cardano-node 12.0.0) sequential {@code rep}: VarLen policy count, then per policy
   * a 28-byte policy id and a VarLen asset count, then per asset a header byte (asset-name length
   * in the top 6 bits, quantity width code in the bottom 2 bits), the little-endian quantity in
   * 1/2/4/8 bytes, and the asset-name bytes. Upstream {@code packMultiAssetM}/{@code
   * unpackMultiAssetM} (cardano-ledger {@code 61438f02}, {@code Mary/Value.hs:868-926}); policies
   * and asset names are stored strictly descending ({@code traverseDescWithKey_} /
   * {@code replicateDistinctDescM}), and the rep is consumed exactly.
   *
   * <p>Bounds mirror the writer's, refused fail-closed as in {@link #decodeRep}: counts that
   * cannot fit the rep, a name over 32 bytes, a repeated or out-of-order policy id or asset name,
   * a truncated quantity/name, and trailing rep bytes all throw {@link IllegalStateException}.
   * Quantities are unsigned in every width, so a quantity above {@code 2^63-1} (8-byte width)
   * decodes to its exact magnitude, never a negative.
   *
   * @throws IllegalStateException if the rep breaks one of those bounds
   */
  public static MultiAsset decodeRepV3(MemorySegment seg, long repBase, long repLen) {
    if (repBase < 0 || repLen < 0 || repBase + repLen > seg.byteSize()) {
      throw new IllegalStateException(
          "CompactValue v3 rep [" + repBase + ", +" + repLen + ") leaves its segment");
    }
    long end = repBase + repLen;
    long[] cur = {repBase};
    long policyCount = readCountV3(seg, cur, end, repLen, "CompactValue v3 policy count");
    Map<AssetId, BigInteger> quantities = new HashMap<>();
    byte[] prevPolicy = null;
    for (long p = 0; p < policyCount; p++) {
      requireRemainingV3(cur, end, POLICY_ID_BYTES, "CompactValue v3 policy id");
      byte[] policyId = slice(seg, cur[0], POLICY_ID_BYTES);
      if (prevPolicy != null && Arrays.compareUnsigned(prevPolicy, policyId) <= 0) {
        throw new IllegalStateException(
            "CompactValue v3 policy ids are not strictly descending (repeated or out of order)");
      }
      prevPolicy = policyId;
      cur[0] += POLICY_ID_BYTES;
      long assetCount = readCountV3(seg, cur, end, repLen, "CompactValue v3 asset count");
      byte[] prevName = null;
      for (long a = 0; a < assetCount; a++) {
        requireRemainingV3(cur, end, 1, "CompactValue v3 asset header");
        int header = seg.get(ValueLayout.JAVA_BYTE, cur[0]++) & 0xFF;
        int nameLen = header >>> 2;
        if (nameLen > ASSET_NAME_MAX_BYTES) {
          throw new IllegalStateException(
              "CompactValue v3 asset name of " + nameLen + " bytes exceeds "
                  + ASSET_NAME_MAX_BYTES);
        }
        int qtyBytes = 1 << (header & 0x03); // width codes 0/1/2/3 -> 1/2/4/8 bytes
        requireRemainingV3(cur, end, qtyBytes + nameLen, "CompactValue v3 asset quantity/name");
        BigInteger quantity = BigInteger.ZERO;
        for (int i = qtyBytes - 1; i >= 0; i--) {
          quantity =
              quantity.shiftLeft(8)
                  .add(BigInteger.valueOf(seg.get(ValueLayout.JAVA_BYTE, cur[0] + i) & 0xFFL));
        }
        cur[0] += qtyBytes;
        byte[] assetName = slice(seg, cur[0], nameLen);
        if (prevName != null && Arrays.compareUnsigned(prevName, assetName) <= 0) {
          throw new IllegalStateException(
              "CompactValue v3 asset names are not strictly descending (repeated or out of"
                  + " order)");
        }
        prevName = assetName;
        cur[0] += nameLen;
        AssetId assetId = new AssetId(policyId, assetName);
        if (quantities.putIfAbsent(assetId, quantity) != null) {
          throw new IllegalStateException("CompactValue v3 rep writes asset " + assetId + " twice");
        }
      }
    }
    if (cur[0] != end) {
      throw new IllegalStateException(
          "CompactValue v3 rep has " + (end - cur[0]) + " trailing bytes");
    }
    return quantities.isEmpty() ? MultiAsset.EMPTY : new MultiAsset(quantities);
  }

  /**
   * A VarLen count inside a v3 rep, read without leaving the rep. The value must fit the rep
   * (every counted item occupies at least one more rep byte), which also keeps it inside int
   * range and bounds the loops in {@link #decodeRepV3} by the rep size.
   */
  private static long readCountV3(
      MemorySegment seg, long[] cur, long end, long repLen, String label) {
    long value = 0;
    int first = -1;
    for (int n = 1; ; n++) {
      if (n > 10) {
        throw new IllegalStateException(label + " VarLen exceeds 10 bytes");
      }
      if (cur[0] >= end) {
        throw new IllegalStateException(label + " VarLen runs past the end of its rep");
      }
      int b = seg.get(ValueLayout.JAVA_BYTE, cur[0]++) & 0xFF;
      if (first < 0) {
        first = b;
      }
      value = (value << 7) | (b & 0x7F);
      if ((b & 0x80) == 0) {
        if (n == 10 && ((first & 0x7F) >>> 1) != 0) {
          throw new IllegalStateException(label + " VarLen has more than 64 bits");
        }
        break;
      }
    }
    if (value < 0 || Long.compareUnsigned(value, repLen) > 0) {
      throw new IllegalStateException(
          label + " " + Long.toUnsignedString(value) + " cannot fit its " + repLen + "-byte rep");
    }
    return value;
  }

  private static void requireRemainingV3(long[] cur, long end, long needed, String label) {
    if (needed > end - cur[0]) {
      throw new IllegalStateException(
          label + " needs " + needed + " bytes but only " + (end - cur[0]) + " remain in its rep");
    }
  }

  /**
   * Reconstruct a region-A asset quantity from its 8 stored bytes. Region A is {@code Word64} — the
   * full <em>unsigned</em> 64-bit range {@code [0, 2^64-1]} (cardano-ledger {@code
   * Cardano.Ledger.Mary.Value}: "A sequence of Word64s representing asset quantities"; a quantity
   * is in range when {@code 0 <= x <= 2^64-1}). A legal native-asset output quantity above {@code
   * 2^63-1} has the high bit set, so reading the word as a <em>signed</em> {@code long} would yield
   * a negative — which then re-encodes as a CBOR negative and trips the Conway {@code
   * positive_coin} (≥ 1) output-value check, disabling the live ledger-state tracker on the
   * snapshot scan. Add {@code 2^64} for the top half of the range so the magnitude is exact
   * (mirrors {@code CborReader#readBigInteger}'s unsigned-uint64 path). Regression: {@code
   * Regression_word64_asset_quantity_unsigned}.
   */
  private static BigInteger unsignedWord64(long bits) {
    return bits >= 0 ? BigInteger.valueOf(bits) : BigInteger.valueOf(bits).add(TWO_POW_64);
  }

  /**
   * The next strictly-greater boundary offset after {@code nameOff} (the asset name runs from its
   * offset to that boundary), or {@code repLen} when none is greater.
   */
  private static long nextHigher(long[] boundaries, long nameOff, long repLen) {
    int i = Arrays.binarySearch(boundaries, nameOff);
    if (i < 0) {
      i = -(i + 1);
    } else {
      while (i < boundaries.length && boundaries[i] <= nameOff) {
        i++;
      }
    }
    return i < boundaries.length ? boundaries[i] : repLen;
  }

  private static int u8(MemorySegment seg, long[] pos) {
    return seg.get(ValueLayout.JAVA_BYTE, pos[0]++) & 0xFF;
  }

  private static int u16(MemorySegment seg, long offset) {
    return seg.get(SHORT_NATIVE, offset) & 0xFFFF;
  }

  private static byte[] slice(MemorySegment seg, long offset, int length) {
    byte[] out = new byte[length];
    MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, offset, out, 0, length);
    return out;
  }
}
