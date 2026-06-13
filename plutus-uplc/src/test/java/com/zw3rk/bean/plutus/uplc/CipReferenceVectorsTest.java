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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * Cross-check of the bitwise / integer-bytestring / modular-exponentiation
 * builtins against the <b>worked test vectors published in the CIPs</b> — an
 * independent, spec-author-sourced oracle distinct from the implementation-
 * derived conformance corpus (so a shared upstream bug cannot hide).
 *
 * <p>Every value is transcribed verbatim from:
 * <ul>
 *   <li>CIP-0121 — integerToByteString / byteStringToInteger</li>
 *   <li>CIP-0122 — and/or/xor/complementByteString, readBit, writeBits, replicateByte</li>
 *   <li>CIP-0123 — shift/rotateByteString, countSetBits, findFirstSetBit</li>
 *   <li>CIP-0109 (expModInteger) carries no concrete vectors; the cases here are
 *       the documented behaviours, matching the plutus-conformance corpus.</li>
 * </ul>
 *
 * <p>These overlap the conformance corpus in raw coverage but are net-new in
 * provenance and intent (the spec's hand-worked edge cases: padding-vs-
 * truncation, endianness/zero-padding placement, sub-byte shift/rotate, and the
 * explicit error rows). {@code writeBits} is {@code bs → [Integer] → Bool} (one
 * fill bit for all listed indices), so the CIP's mixed-bit updates are covered
 * only where a single bit value applies.
 */
class CipReferenceVectorsTest {

    /** Sentinel: the program must fail to evaluate. */
    private static final Object FAIL = new Object();

    private record Vec(String name, String program, Object expected) {}

    private final List<Vec> vectors = new ArrayList<>();

    @TestFactory
    List<DynamicTest> cipVectors() {
        // ── CIP-0121: integerToByteString(endianness, width, value) ────────────
        itb("itb-neg-le", false, 0, "-1", FAIL);
        itb("itb-neg-be", true, 0, "-1", FAIL);
        itb("itb-neg-width", false, 100, "-1", FAIL);
        itb("itb-zero-le", false, 0, "0", "");
        itb("itb-zero-be", true, 0, "0", "");
        itb("itb-zero-pad-le", false, 5, "0", "0000000000");
        itb("itb-zero-pad-be", true, 5, "0", "0000000000");
        itb("itb-width-too-large", false, 536870912, "0", FAIL);
        itb("itb-too-narrow-le", false, 1, "404", FAIL);
        itb("itb-too-narrow-be", true, 1, "404", FAIL);
        itb("itb-404-le", false, 2, "404", "9401");
        itb("itb-404-le-min", false, 0, "404", "9401");
        itb("itb-404-be", true, 2, "404", "0194");
        itb("itb-404-be-min", true, 0, "404", "0194");
        itb("itb-404-le-pad", false, 5, "404", "9401000000");
        itb("itb-404-be-pad", true, 5, "404", "0000000194");

        // ── CIP-0121: byteStringToInteger(endianness, bytes) ───────────────────
        bsi("bsi-empty-le", false, "", "0");
        bsi("bsi-empty-be", true, "", "0");
        bsi("bsi-0101-le", false, "0101", "257");
        bsi("bsi-0101-be", true, "0101", "257");
        bsi("bsi-000101-be", true, "000101", "257");
        bsi("bsi-000101-le", false, "000101", "65792");
        bsi("bsi-010100-le", false, "010100", "257");
        bsi("bsi-010100-be", true, "010100", "65792");

        // ── CIP-0122: andByteString(padding, a, b) ─────────────────────────────
        logical("and-trunc-empty1", "andByteString", false, "", "ff", "");
        logical("and-trunc-empty2", "andByteString", false, "ff", "", "");
        logical("and-trunc-ff-00", "andByteString", false, "ff", "00", "00");
        logical("and-trunc-00-ff", "andByteString", false, "00", "ff", "00");
        logical("and-trunc-4f00-f4", "andByteString", false, "4f00", "f4", "44");
        logical("and-pad-empty-ff", "andByteString", true, "", "ff", "ff");
        logical("and-pad-ff-empty", "andByteString", true, "ff", "", "ff");
        logical("and-pad-ff-00", "andByteString", true, "ff", "00", "00");
        logical("and-pad-4f00-f4", "andByteString", true, "4f00", "f4", "4400");

        // ── CIP-0122: orByteString ─────────────────────────────────────────────
        logical("or-trunc-ff-00", "orByteString", false, "ff", "00", "ff");
        logical("or-trunc-4f00-f4", "orByteString", false, "4f00", "f4", "ff");
        logical("or-pad-empty-ff", "orByteString", true, "", "ff", "ff");
        logical("or-pad-4f00-f4", "orByteString", true, "4f00", "f4", "ff00");

        // ── CIP-0122: xorByteString ────────────────────────────────────────────
        logical("xor-trunc-ff-00", "xorByteString", false, "ff", "00", "ff");
        logical("xor-trunc-4f00-f4", "xorByteString", false, "4f00", "f4", "bb");
        logical("xor-pad-4f00-f4", "xorByteString", true, "4f00", "f4", "bb00"); // CIP XOR pad

        // ── CIP-0122: complementByteString(a) ──────────────────────────────────
        unaryBs("comp-empty", "complementByteString", "", "");
        unaryBs("comp-0f", "complementByteString", "0f", "f0");
        unaryBs("comp-4ff4", "complementByteString", "4ff4", "b00b");

        // ── CIP-0122: readBit(bytes, index) ────────────────────────────────────
        readBit("readbit-empty-0", "", "0", FAIL);
        readBit("readbit-empty-neg", "", "-1", FAIL);
        readBit("readbit-f4-0", "f4", "0", false);
        readBit("readbit-f4-2", "f4", "2", true);
        readBit("readbit-f4-3", "f4", "3", false);
        readBit("readbit-f4-7", "f4", "7", true);
        readBit("readbit-f4-8", "f4", "8", FAIL);
        readBit("readbit-fff4-16", "fff4", "16", FAIL);
        // CIP-0122's example table prints `readBit [0xF4,0xFF] 10 => False`, but
        // that is a documentation bug: index 10 is bit 2 of the 0xF4 byte (the
        // CIP's own `readBit [0xF4] 2 => True` is the same bit), and PluC and the
        // upstream conformance corpus (readBit/case-15) both give True.
        readBit("readbit-f4ff-10", "f4ff", "10", true);

        // ── CIP-0122: writeBits(bytes, [indices], fillBit) (same fill) ─────────
        writeBits("wb-empty-fail", "", List.of(0), false, FAIL);
        writeBits("wb-ff-neg", "ff", List.of(-1), false, FAIL);
        writeBits("wb-ff-8", "ff", List.of(8), false, FAIL);
        writeBits("wb-ff-0", "ff", List.of(0), false, "fe");
        writeBits("wb-ff-1", "ff", List.of(1), false, "fd");
        writeBits("wb-ff-7", "ff", List.of(7), false, "7f");
        writeBits("wb-00-5-true", "00", List.of(5), true, "20");
        writeBits("wb-f4ff-10", "f4ff", List.of(10), false, "f0ff");
        writeBits("wb-f4ff-10-1", "f4ff", List.of(10, 1), false, "f0fd");
        writeBits("wb-ff-0-true-noop", "ff", List.of(0), true, "ff");

        // ── CIP-0122: replicateByte(length, byte) ──────────────────────────────
        replicate("rep-neg-len", "-1", "0", FAIL);
        replicate("rep-byte-neg", "1", "-1", FAIL);
        replicate("rep-byte-256", "1", "256", FAIL);
        replicate("rep-0-ff", "0", "255", "");
        replicate("rep-4-ff", "4", "255", "ffffffff");

        // ── CIP-0123: shiftByteString(bytes, amount) ───────────────────────────
        shiftRotate("shift-empty-3", "shiftByteString", "", "3", "");
        shiftRotate("shift-ebfc-5", "shiftByteString", "ebfc", "5", "7f80");
        shiftRotate("shift-ebfc-neg5", "shiftByteString", "ebfc", "-5", "075f");
        shiftRotate("shift-ebfc-16", "shiftByteString", "ebfc", "16", "0000");
        shiftRotate("shift-ebfc-neg16", "shiftByteString", "ebfc", "-16", "0000");

        // ── CIP-0123: rotateByteString(bytes, amount) ──────────────────────────
        shiftRotate("rot-empty-3", "rotateByteString", "", "3", "");
        shiftRotate("rot-ebfc-5", "rotateByteString", "ebfc", "5", "7f9d");
        shiftRotate("rot-ebfc-neg5", "rotateByteString", "ebfc", "-5", "e75f");
        shiftRotate("rot-ebfc-16", "rotateByteString", "ebfc", "16", "ebfc");
        shiftRotate("rot-ebfc-21", "rotateByteString", "ebfc", "21", "7f9d");
        shiftRotate("rot-ebfc-neg21", "rotateByteString", "ebfc", "-21", "e75f");

        // ── CIP-0123: countSetBits(bytes) ──────────────────────────────────────
        unaryBsToInt("count-empty", "countSetBits", "", "0");
        unaryBsToInt("count-0000", "countSetBits", "0000", "0");
        unaryBsToInt("count-0100", "countSetBits", "0100", "1");
        unaryBsToInt("count-0001", "countSetBits", "0001", "1");

        // ── CIP-0123: findFirstSetBit(bytes) ───────────────────────────────────
        unaryBsToInt("ffs-empty", "findFirstSetBit", "", "-1");
        unaryBsToInt("ffs-0000", "findFirstSetBit", "0000", "-1");
        unaryBsToInt("ffs-0002", "findFirstSetBit", "0002", "1");
        unaryBsToInt("ffs-fff2", "findFirstSetBit", "fff2", "1");

        // ── CIP-0109: expModInteger(base, exponent, modulus) ───────────────────
        expMod("expmod-e0", "500", "0", "500", "1");
        expMod("expmod-5", "500", "5", "500", "0");
        expMod("expmod-inv-1", "1", "-3", "4", "1");
        expMod("expmod-inv-2", "2", "-3", "3", "2");
        expMod("expmod-inv-4", "4", "-5", "9", "4");
        expMod("expmod-mod-neg", "1", "1", "-3", FAIL);
        expMod("expmod-mod-zero", "1", "1", "0", FAIL);
        expMod("expmod-neg-noninv", "500", "-5", "5", FAIL);
        expMod("expmod-mod-one", "101", "99", "1", "0");
        expMod("expmod-e0-pos", "-789", "0", "123", "1");

        return vectors.stream()
            .map(v -> DynamicTest.dynamicTest(v.name(), () -> check(v)))
            .toList();
    }

    // ── per-vector evaluation + assertion ─────────────────────────────────────

    private void check(Vec v) {
        if (v.expected() == FAIL) {
            assertThrows(RuntimeException.class, () -> eval(v.program()),
                "expected evaluation failure for " + v.name());
            return;
        }
        UplcAst.Const result = eval(v.program());
        switch (result) {
            case UplcAst.Const.IntegerValue(var n) ->
                assertEquals(new BigInteger((String) v.expected()), n, v.name());
            case UplcAst.Const.BoolValue(var b) ->
                assertEquals(v.expected(), b, v.name());
            case UplcAst.Const.ByteStringValue(var bytes) ->
                assertEquals(((String) v.expected()).toLowerCase(),
                    java.util.HexFormat.of().formatHex(bytes), v.name());
            default -> throw new AssertionError(v.name() + ": unexpected result " + result);
        }
    }

    private static UplcAst.Const eval(String program) {
        UplcAst.Program p = UplcParser.toDeBruijn(UplcParser.parse(program));
        CekMachine.CekValue val = CekMachine.evaluate(p.term());
        if (val instanceof CekMachine.CekValue.Con(var c)) {
            return c;
        }
        throw new AssertionError("non-constant result: " + val);
    }

    // ── program builders + vector registration ────────────────────────────────

    private static String bs(String hex) {
        return "(con bytestring #" + hex + ")";
    }

    private static String i(String n) {
        return "(con integer " + n + ")";
    }

    private static String b(boolean v) {
        return "(con bool " + (v ? "True" : "False") + ")";
    }

    /** Left-nested application: {@code [ [ … [ (builtin name) a0 ] a1 ] … aN ]}. */
    private static String app(String builtin, String... args) {
        StringBuilder sb = new StringBuilder("(builtin " + builtin + ")");
        for (String a : args) {
            sb = new StringBuilder("[ " + sb + " " + a + " ]");
        }
        return "(program 1.0.0 " + sb + ")";
    }

    private void itb(String name, boolean end, long width, String value, Object exp) {
        vectors.add(new Vec(name,
            app("integerToByteString", b(end), i(Long.toString(width)), i(value)), exp));
    }

    private void bsi(String name, boolean end, String hex, String exp) {
        vectors.add(new Vec(name, app("byteStringToInteger", b(end), bs(hex)), exp));
    }

    private void logical(String name, String op, boolean pad, String a, String c, String exp) {
        vectors.add(new Vec(name, app(op, b(pad), bs(a), bs(c)), exp));
    }

    private void unaryBs(String name, String op, String a, String exp) {
        vectors.add(new Vec(name, app(op, bs(a)), exp));
    }

    private void unaryBsToInt(String name, String op, String a, String exp) {
        vectors.add(new Vec(name, app(op, bs(a)), exp));
    }

    private void readBit(String name, String a, String idx, Object exp) {
        vectors.add(new Vec(name, app("readBit", bs(a), i(idx)), exp));
    }

    private void writeBits(String name, String a, List<Integer> idx, boolean fill, Object exp) {
        String list = "(con (list integer) ["
            + String.join(",", idx.stream().map(String::valueOf).toList()) + "])";
        vectors.add(new Vec(name, app("writeBits", bs(a), list, b(fill)), exp));
    }

    private void replicate(String name, String len, String byte_, Object exp) {
        vectors.add(new Vec(name, app("replicateByte", i(len), i(byte_)), exp));
    }

    private void shiftRotate(String name, String op, String a, String amt, String exp) {
        vectors.add(new Vec(name, app(op, bs(a), i(amt)), exp));
    }

    private void expMod(String name, String base, String exp, String mod, Object out) {
        vectors.add(new Vec(name, app("expModInteger", i(base), i(exp), i(mod)), out));
    }
}
