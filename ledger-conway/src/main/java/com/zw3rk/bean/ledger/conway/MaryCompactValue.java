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
    int valueTag = u8(seg, pos);
    long coin = MemPackVarLen.word63(seg, pos, "CompactValue coin");
    if (valueTag == 0) {
      return new Transaction.Value(coin, MultiAsset.EMPTY); // ada-only
    }
    if (valueTag != 1) {
      throw new IllegalStateException("unknown CompactValue tag " + valueTag);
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
