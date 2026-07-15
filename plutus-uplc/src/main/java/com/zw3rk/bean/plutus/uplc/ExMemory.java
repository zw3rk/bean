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
            case UplcAst.Const.ProtoList(var _, var elems) -> elems.size();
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
    //
    // These delegate to the Builtins Data decoders (classifyData /
    // decodeCborInteger / decodeCborByteString / decodeCborList / decodeCborMap /
    // decodeCborConstr), which handle the full on-chain Data CBOR — indefinite
    // arrays/maps, chunked byte strings, and tagged bignums. The sub-Data of a
    // list/map/constr come back as DataValue slices we recurse on. This is the
    // SAME decoding the un*Data builtins use, so the cost size and the evaluated
    // value never disagree on a Data shape.

    /**
     * Nesting backstop for the recursive {@code Data} measures, shared with the three structurally
     * identical sibling walkers ({@link BuiltinCbor#skipCborValue}, {@code
     * BuiltinCbor.canonicalizeData}, {@code BuiltinData.dataStructEquals}) — all use the same {@link
     * BuiltinCbor#MAX_DATA_DEPTH}. These measures run on attacker-controlled {@code Data} as a
     * cost-function <em>input</em>, computed <em>before</em> the budget is checked.
     *
     * <p>Defense-in-depth / parity (PLUTUS-4). In practice a pathological nesting already fails
     * closed <em>in the decoder</em>: the per-node {@code decodeCborConstr}/{@code decodeCborList}/
     * {@code decodeCborMap} calls slice elements via {@link BuiltinCbor#skipCborValue}, which caps at
     * this same {@code MAX_DATA_DEPTH}, so the top-level decode throws before the measure recurses
     * deep. This cap gives {@code dataSize}/{@code dataNodeCount} the SAME explicit self-bound their
     * sibling walkers carry, so the measure stays bounded even if a decoder path ever stopped
     * pre-capping — it does not change any within-cap measure.
     */
    private static final int MAX_DATA_DEPTH = BuiltinCbor.MAX_DATA_DEPTH;

    /**
     * The default {@code Data} memory usage: 4 words per node, plus the integer
     * word-size of each {@code I} leaf and the byte-string word-size of each
     * {@code B} leaf. ({@code equalsData}, {@code serialiseData}.)
     */
    static long dataSize(byte[] cbor) {
        return dataSize(cbor, 0);
    }

    // Depth-guarded recursion (PLUTUS-4): fail closed on pathological nesting rather than
    // StackOverflow, mirroring the sibling Data walkers' MAX_DATA_DEPTH backstop. Within-cap Data
    // measures identically to the prior unguarded code.
    private static long dataSize(byte[] cbor, int depth) {
        if (depth > MAX_DATA_DEPTH) {
            throw new CekMachine.CekException("dataSize: Data nesting exceeds " + MAX_DATA_DEPTH);
        }
        return switch (Builtins.classifyData(cbor)) {
            case 4 -> 4 + memInteger(Builtins.decodeCborInteger(cbor));            // I
            case 5 -> 4 + byteStringWords(Builtins.decodeCborByteString(cbor).length); // B
            case 3 -> { // List
                long s = 4;
                for (var e : Builtins.decodeCborList(cbor).elements()) {
                    s += dataSize(dataBytes(e), depth + 1);
                }
                yield s;
            }
            case 2 -> { // Map: key + value per entry
                long s = 4;
                for (var e : Builtins.decodeCborMap(cbor).elements()) {
                    var p = (UplcAst.Const.ProtoPair) e;
                    s += dataSize(dataBytes(p.fst()), depth + 1) + dataSize(dataBytes(p.snd()), depth + 1);
                }
                yield s;
            }
            case 1 -> { // Constr (the tag is not a node)
                long s = 4;
                var fields = (UplcAst.Const.ProtoList) Builtins.decodeCborConstr(cbor).snd();
                for (var e : fields.elements()) {
                    s += dataSize(dataBytes(e), depth + 1);
                }
                yield s;
            }
            default -> 4;
        };
    }

    /** {@code DataNodeCount}: the number of {@code Data} nodes (1 per node). ({@code unValueData}.) */
    static long dataNodeCount(byte[] cbor) {
        return dataNodeCount(cbor, 0);
    }

    // Depth-guarded recursion (PLUTUS-4): see {@link #dataSize(byte[], int)}.
    private static long dataNodeCount(byte[] cbor, int depth) {
        if (depth > MAX_DATA_DEPTH) {
            throw new CekMachine.CekException("dataNodeCount: Data nesting exceeds " + MAX_DATA_DEPTH);
        }
        return switch (Builtins.classifyData(cbor)) {
            case 4, 5 -> 1; // I / B leaf
            case 3 -> {
                long n = 1;
                for (var e : Builtins.decodeCborList(cbor).elements()) {
                    n += dataNodeCount(dataBytes(e), depth + 1);
                }
                yield n;
            }
            case 2 -> {
                long n = 1;
                for (var e : Builtins.decodeCborMap(cbor).elements()) {
                    var p = (UplcAst.Const.ProtoPair) e;
                    n += dataNodeCount(dataBytes(p.fst()), depth + 1) + dataNodeCount(dataBytes(p.snd()), depth + 1);
                }
                yield n;
            }
            case 1 -> {
                long n = 1;
                var fields = (UplcAst.Const.ProtoList) Builtins.decodeCborConstr(cbor).snd();
                for (var e : fields.elements()) {
                    n += dataNodeCount(dataBytes(e), depth + 1);
                }
                yield n;
            }
            default -> 1;
        };
    }

    private static byte[] dataBytes(UplcAst.Const c) {
        return ((UplcAst.Const.DataValue) c).cbor();
    }
}
