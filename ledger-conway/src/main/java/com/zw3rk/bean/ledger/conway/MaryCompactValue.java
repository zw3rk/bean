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
import java.util.HashMap;
import java.util.Map;
import java.util.TreeSet;

/**
 * Decoder for the on-disk MemPack {@code CompactForm (MaryValue)} — the coin and
 * native-asset bundle of a {@code BabbageTxOut} (constructor tags 0/1/4/5).
 * Verified against cardano-ledger {@code Cardano.Ledger.Mary.Value} (commit
 * {@code faa7a9dc347697b11d4da5b7818b1731e11aeeef}); see
 * lode/research/ledger/snapshot-format.md.
 *
 * <p>Layout: a 1-byte value tag (0 = ada-only, 1 = multi-asset), then a VarLen
 * coin. For multi-asset there follow a VarLen entry count {@code n} and a
 * length-prefixed {@code rep} blob of five regions (all offsets relative to the
 * rep start, all fixed-width words host-endian):
 *
 * <pre>
 *   A quantities    n × u64   at  8·i
 *   B policy offsets n × u16   at  8·n + 2·i
 *   C name offsets   n × u16   at 10·n + 2·i
 *   D unique 28-byte policy ids (pointed at by B)
 *   E unique asset-name bytes  (pointed at by C; lengths by offset-differencing)
 * </pre>
 */
public final class MaryCompactValue {

  private MaryCompactValue() {}

  // On-disk MemPack words are written in the producer's host order — little-endian
  // for every real Cardano snapshot. Matches the Addr28Extra read in Addresses.
  private static final ValueLayout.OfLong LONG_NATIVE =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.nativeOrder());
  private static final ValueLayout.OfShort SHORT_NATIVE =
      ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.nativeOrder());

  private static final int POLICY_ID_BYTES = 28; // Blake2b-224 script hash

  /**
   * Decode the value at {@code pos[0]} (just after the CompactAddr), advancing
   * {@code pos} past it. Returns the coin and (possibly empty) asset bundle.
   */
  public static Transaction.Value decodeValue(MemorySegment seg, long[] pos) {
    int valueTag = u8(seg, pos);
    long coin = varLen(seg, pos);
    if (valueTag == 0) {
      return new Transaction.Value(coin, MultiAsset.EMPTY); // ada-only
    }
    if (valueTag != 1) {
      throw new IllegalStateException("unknown CompactValue tag " + valueTag);
    }
    int n = (int) varLen(seg, pos); // number of asset entries
    long repLen = varLen(seg, pos); // byte length of the rep blob
    long repBase = pos[0];
    MultiAsset assets = decodeRep(seg, repBase, repLen, n);
    pos[0] += repLen; // advance past the rep
    return new Transaction.Value(coin, assets);
  }

  /**
   * Decode the {@code rep} blob's {@code n} {@code (policyId, assetName,
   * quantity)} entries into an asset bundle.
   */
  public static MultiAsset decodeRep(MemorySegment seg, long repBase, long repLen, int n) {
    if (n == 0) {
      return MultiAsset.EMPTY;
    }
    // Asset-name lengths are not stored: a name runs from its offset to the next
    // distinct greater offset (or the rep end). Collect the boundary offsets.
    TreeSet<Long> boundaries = new TreeSet<>();
    boundaries.add(repLen); // the rep end terminates the last (and any empty) name
    for (int i = 0; i < n; i++) {
      boundaries.add((long) u16(seg, repBase + 10L * n + 2L * i)); // region C
    }
    Map<AssetId, BigInteger> quantities = new HashMap<>();
    for (int i = 0; i < n; i++) {
      long quantity = seg.get(LONG_NATIVE, repBase + 8L * i); // region A (node-stored int64)
      long policyOff = u16(seg, repBase + 8L * n + 2L * i); // region B
      long nameOff = u16(seg, repBase + 10L * n + 2L * i); // region C
      byte[] policyId = slice(seg, repBase + policyOff, POLICY_ID_BYTES);
      Long next = boundaries.higher(nameOff); // next distinct offset, else null
      int nameLen = (int) ((next == null ? repLen : next) - nameOff);
      byte[] assetName = slice(seg, repBase + nameOff, nameLen);
      quantities.merge(new AssetId(policyId, assetName), BigInteger.valueOf(quantity), BigInteger::add);
    }
    return new MultiAsset(quantities);
  }

  private static int u8(MemorySegment seg, long[] pos) {
    return seg.get(ValueLayout.JAVA_BYTE, pos[0]++) & 0xFF;
  }

  private static int u16(MemorySegment seg, long offset) {
    return seg.get(SHORT_NATIVE, offset) & 0xFFFF;
  }

  /** MemPack VarLen: base-128 big-endian varint, high bit continues. */
  private static long varLen(MemorySegment seg, long[] pos) {
    long value = 0;
    int b;
    do {
      b = u8(seg, pos);
      value = (value << 7) | (b & 0x7F);
    } while ((b & 0x80) != 0);
    return value;
  }

  private static byte[] slice(MemorySegment seg, long offset, int length) {
    byte[] out = new byte[length];
    MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, offset, out, 0, length);
    return out;
  }
}
