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
package com.zw3rk.bean.plutus.uplc;

import java.math.BigInteger;
import java.util.SortedMap;

/**
 * {@code ExMemoryUsage} — the "size" of a value as fed to the Plutus builtin cost functions. These
 * are the {@code memoryUsage} rules from upstream {@code
 * PlutusCore.Evaluation.Machine.ExMemoryUsage} (commit pinned in {@code
 * resources/cost-model/README.md}); they must match byte-for-byte or the computed execution budget
 * diverges from the conformance goldens.
 *
 * <p>All sizes are abstract machine "words" (or item counts). The default measure for a constant is
 * {@link #memUsage(UplcAst.Const)}; some builtins feed a particular argument through a
 * <em>special</em> measure (e.g. {@link #numBytesAsWords} for {@code integerToByteString}'s width,
 * {@link #dataNodeCount} for {@code unValueData}). Those overrides live in {@link
 * BuiltinCostModel}.
 */
final class ExMemory {

  private ExMemory() {}

  // ── Scalar measures ──────────────────────────────────────────────────────

  /**
   * Memory usage of an integer, in 64-bit words: {@code 0 -> 1}; otherwise {@code integerLog2(|i|)
   * `div` 64 + 1}, where {@code integerLog2 = floor(log2) = bitLength(|i|) - 1}.
   */
  static long memInteger(BigInteger i) {
    int bitLen = i.bitLength();
    if (bitLen <= 63) {
      return 1L;
    }
    if (bitLen == DeferredBigInteger.SENTINEL_BIT_LENGTH) {
      return DeferredBigInteger.memWords(i);
    }
    int log2 = (i.signum() < 0 && i.getLowestSetBit() == bitLen) ? bitLen : (bitLen - 1);
    return (log2 >>> 6) + 1L;
  }

  /**
   * Memory usage of a byte string, in 64-bit words: {@code ((n - 1) `quot` 8) + 1} (truncating
   * division; empty string {@code -> 1}).
   */
  static long byteStringWords(long len) {
    return ((len - 1) / 8) + 1; // Java / truncates toward zero, matching Haskell `quot`
  }

  /**
   * {@code NumBytesCostedAsNumWords}: {@code ((|n| - 1) `div` 8) + 1} (floor division; {@code n ==
   * 0 -> 0}). Used for {@code integerToByteString}'s width argument and {@code replicateByte}'s
   * count. Saturates for inputs that overflow {@code long}.
   */
  static long numBytesAsWords(BigInteger n) {
    if (n.signum() == 0) {
      return 0;
    }
    // The input is already a byte count: ((n - 1) / 8) + 1 counts 8-byte words. For |n| < 2^62
    // the absolute value fits a long exactly, so plain arithmetic replaces BigInteger.abs().
    if (n.bitLength() <= 62) {
      long value = Math.abs(n.longValue());
      return ((value - 1) >>> 3) + 1;
    }
    BigInteger abs = n.abs();
    BigInteger words = abs.subtract(BigInteger.ONE).shiftRight(3).add(BigInteger.ONE);
    return clampToLong(words);
  }

  /**
   * The memory usage of a string, in abstract words: the character count under the pre-vanRossem
   * variants ({@code VARIANT_A..VARIANT_C}, upstream {@code ExMemoryUsage Text}) and {@code
   * TextCostedByByteLength} ({@code utf8ByteLength `quot` 4}, plain truncating division, which is 0
   * for inputs shorter than 4 bytes) from {@code VARIANT_D} on. This is the measure {@code
   * equalsString}/{@code appendString}/{@code encodeUtf8} are costed by (the only string-argument
   * builtins); a {@code (con string …)} constant never feeds a cost function any other way.
   */
  static long stringWords(String s, CostModelFromFlat.CostModelTemplate variant) {
    return switch (variant) {
      case VARIANT_A, VARIANT_B, VARIANT_C -> (long) s.codePointCount(0, s.length());
      default -> utf8ByteLength(s) / 4L;
    };
  }

  /** {@code IntegerCostedLiterally}: {@code |n|} (the literal magnitude), saturating. */
  static long integerLiterally(BigInteger n) {
    if (n.bitLength() <= 62) {
      return Math.abs(n.longValue());
    }
    BigInteger abs = n.abs();
    if (abs.bitLength() > 63) {
      return Long.MAX_VALUE;
    }
    return abs.longValue();
  }

  private static final BigInteger LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE);

  /**
   * Clamp a non-negative {@link BigInteger} into {@code long} (saturating to {@code
   * Long.MAX_VALUE}).
   */
  private static long clampToLong(BigInteger v) {
    return v.compareTo(LONG_MAX) > 0 ? Long.MAX_VALUE : v.longValue();
  }

  // ── Text measures (per builtin-semantics variant, NDC-1) ──────────────────

  /**
   * The A/B/C measure of a {@code Text} argument: its length in characters (Unicode scalar values,
   * i.e. Haskell {@code Char}s), <em>not</em> UTF-16 code units — a supplementary character is two
   * {@code String} units but one {@code Char}.
   *
   * <p>plutus {@code 48e9bf08f4} {@code
   * plutus-core/plutus-core/src/PlutusCore/Evaluation/Machine/ExMemoryUsage.hs:325-333} ({@code
   * instance ExMemoryUsage T.Text}: a {@code CostRose} of 100-character chunks whose sum is {@code
   * T.length}); selected for {@code appendString}/{@code equalsString}/{@code encodeUtf8} under
   * semantics variants A, B and C ({@code Builtins.hs:1502-1582}, the {@code _V1} meanings). The
   * chunking never changes a total (the three cost shapes in use are linear in the summed size), so
   * the total is computed directly.
   */
  static long textCharacters(String s) {
    return s.codePointCount(0, s.length());
  }

  /**
   * The D/E/F/G measure of a {@code Text} argument ({@code TextCostedByByteLength}): the UTF-8 byte
   * length {@code quot} 4. plutus {@code 48e9bf08f4} {@code ExMemoryUsage.hs:335-340}; selected by
   * {@code Builtins.hs:1502-1582} (the {@code _V2} meanings) under variants D and E, and under F
   * and G in plutus 1.71 ({@code 261766ad} {@code Builtins.hs:1519-1605}).
   */
  static long textUtf8BytesDiv4(String s) {
    return utf8ByteLength(s) / 4L;
  }

  /**
   * The exact UTF-8 encoded length of {@code s} without allocating the encoding: 1 byte below
   * {@code 0x80}, 2 below {@code 0x800}, 4 for a valid high+low surrogate pair, 3 for any other
   * non-surrogate, and 1 for an unpaired surrogate (the encoder's {@code '?'} replacement).
   * Verified byte-equal with {@code s.getBytes(UTF_8).length} over every single {@code char} and a
   * 20k-case surrogate fuzz.
   */
  private static int utf8ByteLength(String s) {
    int n = 0;
    for (int i = 0, len = s.length(); i < len; i++) {
      char c = s.charAt(i);
      if (c < 0x80) {
        n += 1;
      } else if (c < 0x800) {
        n += 2;
      } else if (Character.isHighSurrogate(c)
          && i + 1 < len
          && Character.isLowSurrogate(s.charAt(i + 1))) {
        n += 4;
        i++;
      } else if (Character.isSurrogate(c)) {
        n += 1;
      } else {
        n += 3;
      }
    }
    return n;
  }

  // ── Default per-constant measure ──────────────────────────────────────────

  /**
   * The default memory usage of a constant value (the post-vanRossem measure: string arguments are
   * costed by {@code TextCostedByByteLength}).
   */
  static long memUsage(UplcAst.Const c) {
    return memUsage(c, CostModelFromFlat.CostModelTemplate.VARIANT_D);
  }

  /**
   * The memory usage of a constant value under a builtin-semantics {@code variant}. Only the string
   * measure is variant-sensitive: upstream {@code PlutusCore/Default/Builtins.hs:1519-1605} costs
   * {@code appendString}, {@code equalsString} and {@code encodeUtf8} by {@code ExMemoryUsage Text}
   * (the character count) in {@code VARIANT_A..VARIANT_C} and by {@code TextCostedByByteLength}
   * ({@code utf8ByteLength `quot` 4}) only from {@code VARIANT_D} on.
   */
  static long memUsage(UplcAst.Const c, CostModelFromFlat.CostModelTemplate variant) {
    if (c instanceof UplcAst.Const.IntegerValue iv) {
      return memInteger(iv.rawValue());
    }
    if (c instanceof UplcAst.Const.ByteStringValue bsv) {
      return ((bsv.bytes().length - 1L) / 8L) + 1L;
    }
    return switch (c) {
      case UplcAst.Const.IntegerValue iv -> memInteger(iv.rawValue());
      case UplcAst.Const.ByteStringValue(var b) -> byteStringWords(b.length);
      case UplcAst.Const.StringValue(var s) -> stringWords(s, variant);
      case UplcAst.Const.UnitValue() -> 1;
      case UplcAst.Const.BoolValue(var ignored) -> 1;
      case UplcAst.Const.DataValue dv -> DataNodes.size(dv);
      case UplcAst.Const.Bls12_381_G1_Element(var ignored) -> 18;
      case UplcAst.Const.Bls12_381_G2_Element(var ignored) -> 36;
      case UplcAst.Const.Bls12_381_MlResult(var ignored) -> 72;
      case UplcAst.Const.ProtoList(var _, var elems) -> elems.size();
      case UplcAst.Const.ProtoArray(var _, var elems) -> elems.size();
      case UplcAst.Const.ProtoPair(var f, var s) -> Long.MAX_VALUE; // pairs are constant-cost only
      case UplcAst.Const.ValueValue(var v) -> valueTotalSize(v);
    };
  }

  // ── Multi-asset Value measures (CIP-153) ──────────────────────────────────

  /** {@code ValueTotalSize}: total number of (policy, token) entries. */
  static long valueTotalSize(SortedMap<String, SortedMap<String, BigInteger>> v) {
    if (v instanceof UplcAst.Const.ValueValue.FrozenAssets fa) {
      return fa.totalSize;
    }
    long total = 0;
    for (var inner : v.values()) {
      total += inner.size();
    }
    return total;
  }

  /**
   * {@code ValueOuterSize}: the number of policies (the outer map size) — the {@code policies}
   * builtin's {@code linear_in_x} argument measure.
   */
  static long valueOuterSize(SortedMap<String, SortedMap<String, BigInteger>> v) {
    return v.size();
  }

  /**
   * {@code ValueOuterDepth}: {@code outerSize > 0 ? floor(log2(outerSize)) + 1 : 1} — the {@code
   * keepPolicies}/{@code dropPolicies} second-argument measure. The empty value measures 1, not 0,
   * so that a model multiplying the two argument sizes still charges for the list (upstream Note
   * [ValueOuterDepth]).
   */
  static long valueOuterDepth(SortedMap<String, SortedMap<String, BigInteger>> v) {
    int outerSize = v.size();
    return outerSize > 0 ? (64 - Long.numberOfLeadingZeros(outerSize)) : 1;
  }

  /**
   * {@code ValueMaxDepth}: {@code logOuter + logInner} where {@code logX = size > 0 ?
   * floor(log2(size)) + 1 : 0}; outer size = number of policies, inner size = the largest token-map
   * size across policies.
   */
  static long valueMaxDepth(SortedMap<String, SortedMap<String, BigInteger>> v) {
    long outer = v.size();
    long maxInner;
    if (v instanceof UplcAst.Const.ValueValue.FrozenAssets fa) {
      maxInner = fa.maxInner;
    } else {
      maxInner = 0;
      for (var inner : v.values()) {
        maxInner = Math.max(maxInner, inner.size());
      }
    }
    return ceilLog2Plus1(outer) + ceilLog2Plus1(maxInner);
  }

  /** {@code size > 0 ? floor(log2(size)) + 1 : 0} (= bit length for size &ge; 1). */
  private static long ceilLog2Plus1(long size) {
    return size > 0 ? (64 - Long.numberOfLeadingZeros(size)) : 0;
  }

  // ── Data measures ─────────────────────────────────────────────────────────
  //
  // These delegate to the Builtins Data decoders (classifyData /
  // decodeCborInteger / decodeCborByteString / decodeCborList / decodeCborMap /
  // decodeCborConstr), which handle the full on-chain Data CBOR — indefinite
  // arrays/maps, chunked byte strings, and tagged bignums. The sub-Data of a
  // list/map/constr come back as DataValue slices we recurse on. This is the
  // SAME decoding the un*Data builtins use, so the cost size and the evaluated
  // value never disagree on a Data shape.

  /**
   * The default {@code Data} memory usage: 4 words per node, plus the integer word-size of each
   * {@code I} leaf and the byte-string word-size of each {@code B} leaf. ({@code equalsData},
   * {@code serialiseData}.)
   */
  static long dataSize(byte[] cbor) {
    // P-EQ: one pass over the encoding (BuiltinCbor.dataSizeOnePass). The per-node recursion
    // this replaced re-decoded every child and cost O(bytes x depth).
    return BuiltinCbor.dataSizeOnePass(cbor);
  }

  /**
   * {@code DataNodeCount}: the number of {@code Data} nodes (1 per node). ({@code unValueData}.)
   */
  static long dataNodeCount(byte[] cbor) {
    return BuiltinCbor.dataNodeCountOnePass(cbor);
  }
}
