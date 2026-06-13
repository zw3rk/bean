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
package com.zw3rk.bean.plutus.uplc.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcAst.BuiltinFunction;
import com.zw3rk.bean.plutus.uplc.UplcFlatDecoder;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * Regression: bean's builtin <b>flat-encoding tags</b> must equal the canonical
 * Plutus {@code DefaultFun} {@code Flat} instance exactly — they are on the wire.
 *
 * <p>Real on-chain scripts carry these 7-bit tags; bean's {@code byIndex(tag)}
 * (the flat decoder's only consumer) resolves them to a builtin. The conformance
 * corpus addresses builtins by <em>name</em>, so it never exercised {@code byIndex}
 * against a real tag — and bean's enum had drifted into an invented scheme from
 * tag 16 on (tag 16 decoded as {@code sha2_256} instead of {@code lessThanByteString};
 * the secp/BLS region was shifted; phantom {@code *_AGGREGATE} entries occupied
 * 73–77; a duplicate {@code lessThanByteString} sat at 91–92, pushing the
 * multi-scalar-mul ops to 97/98). Real validators therefore decoded the wrong
 * builtin and mis-evaluated. See lode/research/plutus/builtin-flat-tags.md.
 *
 * <p>{@link #CANONICAL_TAGS} is the authoritative {@code tag -> builtin} map
 * (indexed by tag, by the bean enum-constant name), transcribed from upstream
 * {@code IntersectMBO/plutus} {@code PlutusCore.Default.Builtins}
 * ({@code instance Flat DefaultFun}) and independently confirmed against the
 * {@code uplc} reference and a PluC review. It is hard-coded here so it pins the
 * wire mapping rather than restating bean's enum.
 */
class Regression_builtin_flat_tags {

    /** Canonical Plutus DefaultFun Flat tags 0..100 → bean enum-constant name, indexed by tag. */
    private static final String[] CANONICAL_TAGS = {
        "ADD_INTEGER",                      //  0
        "SUBTRACT_INTEGER",                 //  1
        "MULTIPLY_INTEGER",                 //  2
        "DIVIDE_INTEGER",                   //  3
        "QUOTIENT_INTEGER",                 //  4
        "REMAINDER_INTEGER",                //  5
        "MOD_INTEGER",                      //  6
        "EQUALS_INTEGER",                   //  7
        "LESS_THAN_INTEGER",                //  8
        "LESS_THAN_EQUALS_INTEGER",         //  9
        "APPEND_BYTESTRING",                // 10
        "CONS_BYTESTRING",                  // 11
        "SLICE_BYTESTRING",                 // 12
        "LENGTH_OF_BYTESTRING",             // 13
        "INDEX_BYTESTRING",                 // 14
        "EQUALS_BYTESTRING",                // 15
        "LESS_THAN_BYTESTRING",             // 16
        "LESS_THAN_EQUALS_BYTESTRING",      // 17
        "SHA2_256",                         // 18
        "SHA3_256",                         // 19
        "BLAKE2B_256",                      // 20
        "VERIFY_ED25519_SIGNATURE",         // 21
        "APPEND_STRING",                    // 22
        "EQUALS_STRING",                    // 23
        "ENCODE_UTF8",                      // 24
        "DECODE_UTF8",                      // 25
        "IF_THEN_ELSE",                     // 26
        "CHOOSE_UNIT",                      // 27
        "TRACE",                            // 28
        "FST_PAIR",                         // 29
        "SND_PAIR",                         // 30
        "CHOOSE_LIST",                      // 31
        "MK_CONS",                          // 32
        "HEAD_LIST",                        // 33
        "TAIL_LIST",                        // 34
        "NULL_LIST",                        // 35
        "CHOOSE_DATA",                      // 36
        "CONSTR_DATA",                      // 37
        "MAP_DATA",                         // 38
        "LIST_DATA",                        // 39
        "I_DATA",                           // 40
        "B_DATA",                           // 41
        "UN_CONSTR_DATA",                   // 42
        "UN_MAP_DATA",                      // 43
        "UN_LIST_DATA",                     // 44
        "UN_I_DATA",                        // 45
        "UN_B_DATA",                        // 46
        "EQUALS_DATA",                      // 47
        "MK_PAIR_DATA",                     // 48
        "MK_NIL_DATA",                      // 49
        "MK_NIL_PAIR_DATA",                 // 50
        "SERIALISE_DATA",                   // 51
        "VERIFY_ECDSA_SECP256K1_SIGNATURE", // 52
        "VERIFY_SCHNORR_SECP256K1_SIGNATURE", // 53
        "BLS12_381_G1_ADD",                 // 54
        "BLS12_381_G1_NEG",                 // 55
        "BLS12_381_G1_SCALAR_MUL",          // 56
        "BLS12_381_G1_EQUAL",               // 57
        "BLS12_381_G1_COMPRESS",            // 58
        "BLS12_381_G1_UNCOMPRESS",          // 59
        "BLS12_381_G1_HASH_TO_GROUP",       // 60
        "BLS12_381_G2_ADD",                 // 61
        "BLS12_381_G2_NEG",                 // 62
        "BLS12_381_G2_SCALAR_MUL",          // 63
        "BLS12_381_G2_EQUAL",               // 64
        "BLS12_381_G2_COMPRESS",            // 65
        "BLS12_381_G2_UNCOMPRESS",          // 66
        "BLS12_381_G2_HASH_TO_GROUP",       // 67
        "BLS12_381_MILLER_LOOP",            // 68
        "BLS12_381_MUL_ML_RESULT",          // 69
        "BLS12_381_FINAL_VERIFY",           // 70
        "KECCAK_256",                       // 71
        "BLAKE2B_224",                      // 72
        "INTEGER_TO_BYTE_STRING",           // 73
        "BYTE_STRING_TO_INTEGER",           // 74
        "AND_BYTE_STRING",                  // 75
        "OR_BYTE_STRING",                   // 76
        "XOR_BYTE_STRING",                  // 77
        "COMPLEMENT_BYTE_STRING",           // 78
        "READ_BIT",                         // 79
        "WRITE_BITS",                       // 80
        "REPLICATE_BYTE",                   // 81
        "SHIFT_BYTE_STRING",                // 82
        "ROTATE_BYTE_STRING",               // 83
        "COUNT_SET_BITS",                   // 84
        "FIND_FIRST_SET_BIT",               // 85
        "RIPEMD_160",                       // 86
        "EXP_MOD_INTEGER",                  // 87
        "DROP_LIST",                        // 88
        "LENGTH_OF_ARRAY",                  // 89
        "LIST_TO_ARRAY",                    // 90
        "INDEX_ARRAY",                      // 91
        "BLS12_381_G1_MULTI_SCALAR_MUL",    // 92
        "BLS12_381_G2_MULTI_SCALAR_MUL",    // 93
        "INSERT_COIN",                      // 94
        "LOOKUP_COIN",                      // 95
        "UNION_VALUE",                      // 96
        "VALUE_CONTAINS",                   // 97
        "VALUE_DATA",                       // 98
        "UN_VALUE_DATA",                    // 99
        "SCALE_VALUE",                      // 100
    };

    // ── Positive: every canonical tag resolves to the right builtin ───────────

    @Test
    void byIndexMatchesCanonicalDefaultFunTags() {
        for (int tag = 0; tag < CANONICAL_TAGS.length; tag++) {
            BuiltinFunction b = BuiltinFunction.byIndex(tag);
            assertEquals(CANONICAL_TAGS[tag], b.name(), "wrong builtin at flat tag " + tag);
            assertEquals(tag, b.index(), "enum index() disagrees with canonical tag for " + b);
        }
    }

    // ── Positive: each builtin round-trips through the real flat codec ────────

    @Test
    void everyBuiltinRoundTripsThroughFlatCodec() {
        for (int tag = 0; tag < CANONICAL_TAGS.length; tag++) {
            var program = new UplcAst.Program(new UplcAst.Version(1, 1, 0),
                new UplcAst.Term.Builtin(tag));
            byte[] flat = UplcFlatEncoder.encode(program);
            var decoded = UplcFlatDecoder.decode(flat).term();
            if (decoded instanceof UplcAst.Term.Builtin(int idx, var forceTypes)) {
                assertEquals(tag, idx, "flat round-trip changed the builtin tag");
            } else {
                fail("flat round-trip of tag " + tag + " did not decode to a builtin: " + decoded);
            }
        }
    }

    // ── Negative: the exact historical divergences must NOT reappear ──────────

    @Test
    void historicalMisTagsAreGone() {
        assertEquals("LESS_THAN_BYTESTRING", BuiltinFunction.byIndex(16).name(),
            "tag 16 must be lessThanByteString");
        assertNotEquals("SHA2_256", BuiltinFunction.byIndex(16).name(),
            "tag 16 was wrongly sha2_256 in the invented scheme");
        assertEquals("LESS_THAN_EQUALS_BYTESTRING", BuiltinFunction.byIndex(17).name());
        assertEquals("MK_PAIR_DATA", BuiltinFunction.byIndex(48).name(),
            "tag 48 must be mkPairData, not serialiseData");
        assertEquals("VERIFY_ECDSA_SECP256K1_SIGNATURE", BuiltinFunction.byIndex(52).name());
        assertEquals("VERIFY_SCHNORR_SECP256K1_SIGNATURE", BuiltinFunction.byIndex(53).name());
        // multi-scalar-mul stays at 92/93, not pushed to 97/98 by a duplicate.
        assertEquals("BLS12_381_G1_MULTI_SCALAR_MUL", BuiltinFunction.byIndex(92).name());
        assertEquals("BLS12_381_G2_MULTI_SCALAR_MUL", BuiltinFunction.byIndex(93).name());
    }

    // ── Invariant: tags are unique (would catch the old duplicate lessThan) ───

    @Test
    void everyBuiltinHasAUniqueTag() {
        Map<Integer, BuiltinFunction> seen = new HashMap<>();
        for (BuiltinFunction b : BuiltinFunction.values()) {
            BuiltinFunction clash = seen.put(b.index(), b);
            if (clash != null) {
                fail("flat tag " + b.index() + " is shared by " + clash + " and " + b);
            }
        }
    }

    // ── Invariant: non-canonical *_AGGREGATE helpers are parked out-of-band ───
    // They are not in upstream DefaultFun, so they must never collide with a real
    // tag (0..100): sentinel tags >= 200, unreachable by a real flat decode.

    @Test
    void phantomAggregateBuiltinsAreOutOfBand() {
        for (BuiltinFunction b : BuiltinFunction.values()) {
            if (b.name().endsWith("_AGGREGATE")) {
                assertTrue(b.index() >= 200,
                    b + " is not a canonical DefaultFun builtin; it must carry a sentinel tag >= 200, was " + b.index());
            }
        }
        for (int tag = 0; tag < CANONICAL_TAGS.length; tag++) {
            assertTrue(!BuiltinFunction.byIndex(tag).name().endsWith("_AGGREGATE"),
                "canonical tag " + tag + " resolved to a phantom *_AGGREGATE builtin");
        }
    }

    // ── Negative: unknown / gap tags are rejected, not silently mapped ────────

    @Test
    void unknownTagsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> BuiltinFunction.byIndex(-1));
        assertThrows(IllegalArgumentException.class, () -> BuiltinFunction.byIndex(101)); // first gap above canonical
        assertThrows(IllegalArgumentException.class, () -> BuiltinFunction.byIndex(150)); // inside the 101..199 gap
        assertThrows(IllegalArgumentException.class, () -> BuiltinFunction.byIndex(1000));
    }

    // ── Constant universe: DefaultUni ProtoArray = 12, Value = 13 ─────────────

    @Test
    void constantUniverseArrayRoundTrips() {
        var array = new UplcAst.Const.ProtoArray(List.of(
            new UplcAst.Const.IntegerValue(BigInteger.ONE),
            new UplcAst.Const.IntegerValue(BigInteger.TWO)));
        if (roundTripConst(array) instanceof UplcAst.Const.ProtoArray(var elems)) {
            assertEquals(2, elems.size());
        } else {
            fail("array constant (DefaultUni tag 12) did not round-trip to a ProtoArray");
        }
    }

    @Test
    void constantUniverseValueRoundTrips() {
        SortedMap<String, BigInteger> inner = new TreeMap<>();
        inner.put("01", BigInteger.valueOf(5));
        SortedMap<String, SortedMap<String, BigInteger>> assets = new TreeMap<>();
        assets.put("aa", inner);
        var value = new UplcAst.Const.ValueValue(assets);
        assertEquals(value, roundTripConst(value),
            "value constant (DefaultUni tag 13) did not round-trip");
    }

    private static UplcAst.Const roundTripConst(UplcAst.Const c) {
        var program = new UplcAst.Program(new UplcAst.Version(1, 1, 0), new UplcAst.Term.Constant(c));
        var decoded = UplcFlatDecoder.decode(UplcFlatEncoder.encode(program)).term();
        if (decoded instanceof UplcAst.Term.Constant(var value)) {
            return value;
        }
        fail("expected a constant term, got " + decoded);
        throw new AssertionError("unreachable");
    }
}
