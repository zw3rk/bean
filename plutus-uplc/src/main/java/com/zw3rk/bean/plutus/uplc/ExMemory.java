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

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.SortedMap;

/**
 * {@code ExMemoryUsage} — the "size" of a value as fed to the Plutus builtin
 * cost functions. These are the {@code memoryUsage} rules from upstream
 * {@code PlutusCore.Evaluation.Machine.ExMemoryUsage} (commit pinned in
 * {@code resources/cost-model/README.md}); they must match byte-for-byte or the
 * computed execution budget diverges from the conformance goldens.
 *
 * <p>All sizes are abstract machine "words" (or item counts). The default
 * measure for a constant is {@link #memUsage(UplcAst.Const)}; some builtins feed
 * a particular argument through a <em>special</em> measure (e.g.
 * {@link #numBytesAsWords} for {@code integerToByteString}'s width,
 * {@link #dataNodeCount} for {@code unValueData}). Those overrides live in
 * {@link BuiltinCostModel}.
 */
final class ExMemory {

    private ExMemory() {}

    // ── Scalar measures ──────────────────────────────────────────────────────

    /**
     * Memory usage of an integer, in 64-bit words:
     * {@code 0 -> 1}; otherwise {@code integerLog2(|i|) `div` 64 + 1}, where
     * {@code integerLog2 = floor(log2) = bitLength(|i|) - 1}.
     */
    static long memInteger(BigInteger i) {
        if (i.signum() == 0) {
            return 1;
        }
        int log2 = i.abs().bitLength() - 1; // floor(log2(|i|))
        return (log2 / 64) + 1;
    }

    /**
     * Memory usage of a byte string, in 64-bit words: {@code ((n - 1) `quot` 8) + 1}
     * (truncating division; empty string {@code -> 1}).
     */
    static long byteStringWords(long len) {
        return ((len - 1) / 8) + 1; // Java / truncates toward zero, matching Haskell `quot`
    }

    /**
     * {@code NumBytesCostedAsNumWords}: {@code ((|n| - 1) `div` 8) + 1} (floor
     * division; {@code n == 0 -> 0}). Used for {@code integerToByteString}'s
     * width argument and {@code replicateByte}'s count. Saturates for inputs
     * that overflow {@code long}.
     */
    static long numBytesAsWords(BigInteger n) {
        BigInteger abs = n.abs();
        // ((|n| - 1) `div` 8) + 1 with floor division. For |n| == 0 this is
        // ((-1) `div` 8) + 1 = -1 + 1 = 0 (Haskell `div` floors; BigInteger's
        // truncating `divide` would wrongly give 0 + 1 = 1). For |n| >= 1 the
        // numerator is non-negative, where truncation and floor coincide.
        if (abs.signum() == 0) {
            return 0;
        }
        BigInteger words = abs.subtract(BigInteger.ONE).divide(BigInteger.valueOf(8)).add(BigInteger.ONE);
        return clampToLong(words);
    }

    /** {@code IntegerCostedLiterally}: {@code |n|} (the literal magnitude), saturating. */
    static long integerLiterally(BigInteger n) {
        return clampToLong(n.abs());
    }

    private static final BigInteger LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE);

    /** Clamp a non-negative {@link BigInteger} into {@code long} (saturating to {@code Long.MAX_VALUE}). */
    private static long clampToLong(BigInteger v) {
        return v.compareTo(LONG_MAX) > 0 ? Long.MAX_VALUE : v.longValue();
    }

    // ── Default per-constant measure ──────────────────────────────────────────

    /** The default memory usage of a constant value. */
    static long memUsage(UplcAst.Const c) {
        return switch (c) {
            case UplcAst.Const.IntegerValue(var n) -> memInteger(n);
            case UplcAst.Const.ByteStringValue(var b) -> byteStringWords(b.length);
            // TextCostedByByteLength: the UTF-8 byte length truncated by 4. This
            // is the measure equalsString/appendString/encodeUtf8 are costed by
            // (the only string-argument builtins); a `(con string …)` constant
            // never feeds a cost function any other way.
            case UplcAst.Const.StringValue(var s) ->
                s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length / 4L;
            case UplcAst.Const.UnitValue() -> 1;
            case UplcAst.Const.BoolValue(var ignored) -> 1;
            case UplcAst.Const.DataValue(var cbor) -> dataSize(cbor);
            case UplcAst.Const.Bls12_381_G1_Element(var ignored) -> 18;
            case UplcAst.Const.Bls12_381_G2_Element(var ignored) -> 36;
            case UplcAst.Const.Bls12_381_MlResult(var ignored) -> 72;
            case UplcAst.Const.ProtoList(var elems) -> elems.size();
            case UplcAst.Const.ProtoArray(var elems) -> elems.size();
            case UplcAst.Const.ProtoPair(var f, var s) -> Long.MAX_VALUE; // pairs are constant-cost only
            case UplcAst.Const.ValueValue(var v) -> valueTotalSize(v);
        };
    }

    // ── Multi-asset Value measures (CIP-153) ──────────────────────────────────

    /** {@code ValueTotalSize}: total number of (policy, token) entries. */
    static long valueTotalSize(SortedMap<String, SortedMap<String, BigInteger>> v) {
        long total = 0;
        for (var inner : v.values()) {
            total += inner.size();
        }
        return total;
    }

    /**
     * {@code ValueMaxDepth}: {@code logOuter + logInner} where
     * {@code logX = size > 0 ? floor(log2(size)) + 1 : 0}; outer size = number of
     * policies, inner size = the largest token-map size across policies.
     */
    static long valueMaxDepth(SortedMap<String, SortedMap<String, BigInteger>> v) {
        long outer = v.size();
        long maxInner = 0;
        for (var inner : v.values()) {
            maxInner = Math.max(maxInner, inner.size());
        }
        return ceilLog2Plus1(outer) + ceilLog2Plus1(maxInner);
    }

    /** {@code size > 0 ? floor(log2(size)) + 1 : 0} (= bit length for size &ge; 1). */
    private static long ceilLog2Plus1(long size) {
        return size > 0 ? (64 - Long.numberOfLeadingZeros(size)) : 0;
    }

    // ── Data measures ─────────────────────────────────────────────────────────

    /**
     * The default {@code Data} memory usage: 4 words per node, plus the integer
     * word-size of each {@code I} leaf and the byte-string word-size of each
     * {@code B} leaf. ({@code equalsData}, {@code serialiseData}.)
     */
    static long dataSize(byte[] cbor) {
        long[] acc = new long[2]; // {sizeData, nodeCount}
        walkData(reader(cbor), acc);
        return acc[0];
    }

    /** {@code DataNodeCount}: the number of {@code Data} nodes (1 per node). ({@code unValueData}.) */
    static long dataNodeCount(byte[] cbor) {
        long[] acc = new long[2];
        walkData(reader(cbor), acc);
        return acc[1];
    }

    private static CborReader reader(byte[] cbor) {
        return new CborReader(MemorySegment.ofArray(cbor));
    }

    /**
     * Walk a Plutus {@code Data} CBOR value, accumulating {@code acc[0] += sizeData}
     * (4 per node + leaf word sizes) and {@code acc[1] += nodeCount} (1 per node).
     */
    private static void walkData(CborReader r, long[] acc) {
        int major = r.peekMajorType();
        switch (major) {
            case 0, 1 -> { // I — integer leaf
                BigInteger n = r.readBigInteger();
                acc[0] += 4 + memInteger(n);
                acc[1] += 1;
            }
            case 2 -> { // B — byte string leaf (definite or indefinite chunks)
                long len = byteStringLength(r);
                acc[0] += 4 + byteStringWords(len);
                acc[1] += 1;
            }
            case 4 -> { // List
                acc[0] += 4;
                acc[1] += 1;
                long n = r.readArrayHeader();
                if (n < 0) {
                    while (!r.tryReadBreak()) walkData(r, acc);
                } else {
                    for (long k = 0; k < n; k++) walkData(r, acc);
                }
            }
            case 5 -> { // Map — each key and value is a Data child
                acc[0] += 4;
                acc[1] += 1;
                long n = r.readMapHeader();
                if (n < 0) {
                    while (!r.tryReadBreak()) { walkData(r, acc); walkData(r, acc); }
                } else {
                    for (long k = 0; k < n; k++) { walkData(r, acc); walkData(r, acc); }
                }
            }
            case 6 -> { // tag: bignum (2/3 → I leaf) or Constr (121-127 / 1280+ / 102)
                long tag = r.readTag();
                if (tag == 2 || tag == 3) {
                    BigInteger mag = new BigInteger(1,
                        r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
                    BigInteger n = (tag == 3) ? BigInteger.valueOf(-1).subtract(mag) : mag;
                    acc[0] += 4 + memInteger(n);
                    acc[1] += 1;
                } else {
                    acc[0] += 4; // the Constr node
                    acc[1] += 1;
                    if (tag == 102) {
                        // general form: [ constrIndex, [ fields... ] ]
                        r.readArrayHeader(); // 2-element wrapper
                        r.skipValue();       // the constructor index (metadata, not a Data node)
                        walkConstrFields(r, acc);
                    } else {
                        // compact form (tag 121-127 / 1280+): wraps the fields array directly
                        walkConstrFields(r, acc);
                    }
                }
            }
            default -> { // defensive: count as a single node
                r.skipValue();
                acc[0] += 4;
                acc[1] += 1;
            }
        }
    }

    /** Walk a Constr's fields array (the fields are Data nodes; the array itself is not). */
    private static void walkConstrFields(CborReader r, long[] acc) {
        long n = r.readArrayHeader();
        if (n < 0) {
            while (!r.tryReadBreak()) walkData(r, acc);
        } else {
            for (long k = 0; k < n; k++) walkData(r, acc);
        }
    }

    /**
     * Length of a {@code Data} byte-string leaf, consuming it. The cost model
     * needs the abstract byte length; our Data encoder writes definite-length
     * byte strings, so a direct read is exact.
     */
    private static long byteStringLength(CborReader r) {
        return r.readByteString().byteSize();
    }
}
