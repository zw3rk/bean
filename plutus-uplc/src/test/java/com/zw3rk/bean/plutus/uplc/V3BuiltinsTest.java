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

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

class V3BuiltinsTest {

  static List<UplcAst.Const> consts(UplcAst.Const... c) {
    return List.of(c);
  }

  @Test
  void andByteString() {
    var r =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.AND_BYTE_STRING, consts(bool(false), bs(0x0f), bs(0x33)));
    assertArrayEquals(new byte[] {0x03}, ((UplcAst.Const.ByteStringValue) r).bytes());
  }

  @Test
  void xorByteString() {
    var r =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.XOR_BYTE_STRING, consts(bool(false), bs(0x0f), bs(0x0a)));
    assertArrayEquals(new byte[] {0x05}, ((UplcAst.Const.ByteStringValue) r).bytes());
  }

  @Test
  void complementByteString() {
    var r =
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.COMPLEMENT_BYTE_STRING, consts(bs(0xf0)));
    assertEquals((byte) 0x0f, ((UplcAst.Const.ByteStringValue) r).bytes()[0]);
  }

  @Test
  void readBit() {
    // LSB indexing: bit 0 is the LSB of the last byte
    var r =
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.READ_BIT, consts(bs(0x01), integer(0)));
    assertTrue(((UplcAst.Const.BoolValue) r).value());
  }

  @Test
  void countSetBits() {
    var r =
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.COUNT_SET_BITS, consts(bs(0x03, 0x01)));
    assertEquals(BigInteger.valueOf(3), ((UplcAst.Const.IntegerValue) r).value());
  }

  @Test
  void findFirstSetBit() {
    // LSB scanning: find lowest-index set bit from the right
    var r =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.FIND_FIRST_SET_BIT, consts(bs(0x08, 0x00)));
    assertEquals(BigInteger.valueOf(11), ((UplcAst.Const.IntegerValue) r).value());
  }

  @Test
  void replicateByte() {
    var r =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.REPLICATE_BYTE, consts(integer(3), integer(0x42)));
    assertArrayEquals(new byte[] {0x42, 0x42, 0x42}, ((UplcAst.Const.ByteStringValue) r).bytes());
  }

  @Test
  void expModInteger() {
    var r =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.EXP_MOD_INTEGER, consts(integer(5), integer(3), integer(13)));
    assertEquals(BigInteger.valueOf(8), ((UplcAst.Const.IntegerValue) r).value());
  }

  // --- BLS12-381 multi-scalar multiplication (CIP-133, VanRossum/PV11) ---

  @Test
  void g1MultiScalarMul_matchesSumOfScalarMul() {
    byte[] p0 = com.zw3rk.bean.crypto.sodium.Bls12381.g1HashToGroup("abc".getBytes());
    byte[] p1 = com.zw3rk.bean.crypto.sodium.Bls12381.g1HashToGroup("def".getBytes());
    BigInteger s0 = BigInteger.valueOf(7), s1 = BigInteger.valueOf(13);
    var scalars =
        new UplcAst.Const.ProtoList(
            List.of(new UplcAst.Const.IntegerValue(s0), new UplcAst.Const.IntegerValue(s1)));
    var points =
        new UplcAst.Const.ProtoList(
            List.of(
                new UplcAst.Const.Bls12_381_G1_Element(p0),
                new UplcAst.Const.Bls12_381_G1_Element(p1)));
    var r =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.BLS12_381_G1_MULTI_SCALAR_MUL, List.of(scalars, points));
    byte[] expected =
        com.zw3rk.bean.crypto.sodium.Bls12381.g1Add(
            com.zw3rk.bean.crypto.sodium.Bls12381.g1ScalarMul(p0, s0),
            com.zw3rk.bean.crypto.sodium.Bls12381.g1ScalarMul(p1, s1));
    assertArrayEquals(expected, ((UplcAst.Const.Bls12_381_G1_Element) r).compressed());
  }

  @Test
  void g2MultiScalarMul_matchesSumOfScalarMul() {
    byte[] p0 = com.zw3rk.bean.crypto.sodium.Bls12381.g2HashToGroup("abc".getBytes());
    byte[] p1 = com.zw3rk.bean.crypto.sodium.Bls12381.g2HashToGroup("def".getBytes());
    BigInteger s0 = BigInteger.valueOf(3), s1 = BigInteger.valueOf(5);
    var scalars =
        new UplcAst.Const.ProtoList(
            List.of(new UplcAst.Const.IntegerValue(s0), new UplcAst.Const.IntegerValue(s1)));
    var points =
        new UplcAst.Const.ProtoList(
            List.of(
                new UplcAst.Const.Bls12_381_G2_Element(p0),
                new UplcAst.Const.Bls12_381_G2_Element(p1)));
    var r =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.BLS12_381_G2_MULTI_SCALAR_MUL, List.of(scalars, points));
    byte[] expected =
        com.zw3rk.bean.crypto.sodium.Bls12381.g2Add(
            com.zw3rk.bean.crypto.sodium.Bls12381.g2ScalarMul(p0, s0),
            com.zw3rk.bean.crypto.sodium.Bls12381.g2ScalarMul(p1, s1));
    assertArrayEquals(expected, ((UplcAst.Const.Bls12_381_G2_Element) r).compressed());
  }

  @Test
  void multiScalarMul_truncatesToShorterList() {
    // CIP-133: extra entries in the longer list are ignored.
    byte[] p0 = com.zw3rk.bean.crypto.sodium.Bls12381.g1HashToGroup("a".getBytes());
    var scalars =
        new UplcAst.Const.ProtoList(
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.TWO),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(3)))); // 2nd scalar ignored
    var points = new UplcAst.Const.ProtoList(List.of(new UplcAst.Const.Bls12_381_G1_Element(p0)));
    var r =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.BLS12_381_G1_MULTI_SCALAR_MUL, List.of(scalars, points));
    byte[] expected = com.zw3rk.bean.crypto.sodium.Bls12381.g1ScalarMul(p0, BigInteger.TWO);
    assertArrayEquals(expected, ((UplcAst.Const.Bls12_381_G1_Element) r).compressed());
  }

  @Test
  void multiScalarMul_emptyYieldsIdentity() {
    // CIP-133: empty input → the zero/identity element (not a failure).
    var empty = new UplcAst.Const.ProtoList(List.<UplcAst.Const>of());
    var r =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.BLS12_381_G1_MULTI_SCALAR_MUL, List.of(empty, empty));
    byte[] identity =
        com.zw3rk.bean.crypto.sodium.Bls12381.g1ScalarMul(
            com.zw3rk.bean.crypto.sodium.Bls12381.g1HashToGroup("x".getBytes()),
            BigInteger.ZERO);
    assertArrayEquals(identity, ((UplcAst.Const.Bls12_381_G1_Element) r).compressed());
  }

  @Test
  void multiScalarMul_boundsScalarToSigned4096() {
    // CIP-133: scalar must satisfy -2^4095 <= s <= 2^4095 - 1 (signed 4096-bit).
    byte[] p0 = com.zw3rk.bean.crypto.sodium.Bls12381.g1HashToGroup("x".getBytes());
    var points = new UplcAst.Const.ProtoList(List.of(new UplcAst.Const.Bls12_381_G1_Element(p0)));
    java.util.function.Consumer<BigInteger> run =
        sc ->
            Builtins.evaluateBuiltin(
                UplcAst.BuiltinFunction.BLS12_381_G1_MULTI_SCALAR_MUL,
                List.of(
                    new UplcAst.Const.ProtoList(List.of(new UplcAst.Const.IntegerValue(sc))),
                    points));
    BigInteger max = BigInteger.ONE.shiftLeft(4095).subtract(BigInteger.ONE); // 2^4095 - 1
    BigInteger min = BigInteger.ONE.shiftLeft(4095).negate(); // -2^4095
    run.accept(max); // OK
    run.accept(min); // OK
    assertThrows(
        CekMachine.CekException.class, () -> run.accept(max.add(BigInteger.ONE))); // 2^4095
    assertThrows(
        CekMachine.CekException.class, () -> run.accept(min.subtract(BigInteger.ONE))); // -2^4095-1
  }

  // --- Array type (CIP-138, VanRossum/PV11): a distinct type from list ---

  @Test
  void listToArray_producesDistinctArrayType() {
    var list = new UplcAst.Const.ProtoList(List.of(integer(11), integer(22), integer(33)));
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.LIST_TO_ARRAY, List.of(list));
    assertInstanceOf(UplcAst.Const.ProtoArray.class, r);
    assertEquals(3, ((UplcAst.Const.ProtoArray) r).elements().size());
  }

  @Test
  void indexArray_reads() {
    var arr = new UplcAst.Const.ProtoArray(List.of(integer(11), integer(22), integer(33)));
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.INDEX_ARRAY, List.of(arr, integer(1)));
    assertEquals(BigInteger.valueOf(22), ((UplcAst.Const.IntegerValue) r).value());
  }

  @Test
  void indexArray_outOfBoundsFails() {
    var arr = new UplcAst.Const.ProtoArray(List.of(integer(11)));
    assertThrows(
        CekMachine.CekException.class,
        () ->
            Builtins.evaluateBuiltin(
                UplcAst.BuiltinFunction.INDEX_ARRAY, List.of(arr, integer(5))));
  }

  @Test
  void lengthOfArray_counts() {
    var arr = new UplcAst.Const.ProtoArray(List.of(integer(1), integer(2)));
    var r = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.LENGTH_OF_ARRAY, List.of(arr));
    assertEquals(BigInteger.valueOf(2), ((UplcAst.Const.IntegerValue) r).value());
  }

  // --- Multi-asset Value / MaryEraValue (CIP-153, VanRossum/PV11) ---

  /** Parse a (con value ...) literal and extract the ValueValue. */
  private static UplcAst.Const.ValueValue value(String literal) {
    var prog = UplcParser.parse("(program 1.0.0 (con value " + literal + "))");
    return (UplcAst.Const.ValueValue) ((UplcAst.Term.Constant) prog.term()).value();
  }

  @Test
  void parsesValueLiteral() {
    var v = value("[(#aa, [(#aa, 100)]), (#bb, [(#cc, 5)])]");
    assertEquals(2, v.assets().size());
    assertEquals(BigInteger.valueOf(100), v.assets().get("aa").get("aa"));
    assertEquals(BigInteger.valueOf(5), v.assets().get("bb").get("cc"));
  }

  @Test
  void lookupCoin_presentAndAbsent() {
    // upstream golden vector: lookupCoin #aa #aa [(#aa,100),(#bb,1)] = 100
    var v = value("[(#aa, [(#aa, 100)]), (#bb, [(#aa, 1)])]");
    assertEquals(
        BigInteger.valueOf(100),
        ((UplcAst.Const.IntegerValue)
                Builtins.evaluateBuiltin(
                    UplcAst.BuiltinFunction.LOOKUP_COIN, List.of(bs(0xaa), bs(0xaa), v)))
            .value());
    assertEquals(
        BigInteger.ZERO,
        ((UplcAst.Const.IntegerValue)
                Builtins.evaluateBuiltin(
                    UplcAst.BuiltinFunction.LOOKUP_COIN, List.of(bs(0xcc), bs(0xaa), v)))
            .value());
  }

  @Test
  void insertCoin_addUpdateRemove() {
    var v = value("[(#aa, [(#aa, 100)])]");
    var added =
        (UplcAst.Const.ValueValue)
            Builtins.evaluateBuiltin(
                UplcAst.BuiltinFunction.INSERT_COIN, List.of(bs(0xaa), bs(0xbb), integer(7), v));
    assertEquals(BigInteger.valueOf(7), added.assets().get("aa").get("bb"));
    var updated =
        (UplcAst.Const.ValueValue)
            Builtins.evaluateBuiltin(
                UplcAst.BuiltinFunction.INSERT_COIN, List.of(bs(0xaa), bs(0xaa), integer(50), v));
    assertEquals(BigInteger.valueOf(50), updated.assets().get("aa").get("aa"));
    var removed =
        (UplcAst.Const.ValueValue)
            Builtins.evaluateBuiltin(
                UplcAst.BuiltinFunction.INSERT_COIN, List.of(bs(0xaa), bs(0xaa), integer(0), v));
    assertTrue(removed.assets().isEmpty()); // zero removes → empty inner → policy dropped
  }

  @Test
  void unionValue_sumsAndDropsZeros() {
    var a = value("[(#aa, [(#aa, 100)])]");
    var b = value("[(#aa, [(#aa, -100)]), (#bb, [(#cc, 5)])]");
    var u =
        (UplcAst.Const.ValueValue)
            Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UNION_VALUE, List.of(a, b));
    assertNull(u.assets().get("aa")); // 100 + -100 = 0 → dropped
    assertEquals(BigInteger.valueOf(5), u.assets().get("bb").get("cc"));
  }

  @Test
  void valueContains_supersetCheck() {
    var big = value("[(#aa, [(#aa, 100)])]");
    var small = value("[(#aa, [(#aa, 40)])]");
    assertTrue(
        ((UplcAst.Const.BoolValue)
                Builtins.evaluateBuiltin(
                    UplcAst.BuiltinFunction.VALUE_CONTAINS, List.of(big, small)))
            .value());
    assertFalse(
        ((UplcAst.Const.BoolValue)
                Builtins.evaluateBuiltin(
                    UplcAst.BuiltinFunction.VALUE_CONTAINS, List.of(small, big)))
            .value());
  }

  @Test
  void valueContains_rejectsNegativeQuantity() {
    // CIP-153: containment requires positive amounts in both → negatives fail.
    var pos = value("[(#aa, [(#aa, 100)])]");
    var neg = value("[(#aa, [(#aa, -5)])]");
    assertThrows(
        CekMachine.CekException.class,
        () -> Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.VALUE_CONTAINS, List.of(neg, pos)));
    assertThrows(
        CekMachine.CekException.class,
        () -> Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.VALUE_CONTAINS, List.of(pos, neg)));
  }

  @Test
  void unionValue_overflowFails() {
    // CIP-153: a summed quantity exceeding 2^127-1 is an evaluation failure.
    var max =
        new UplcAst.Const.IntegerValue(BigInteger.ONE.shiftLeft(127).subtract(BigInteger.ONE));
    var a =
        (UplcAst.Const.ValueValue)
            Builtins.evaluateBuiltin(
                UplcAst.BuiltinFunction.INSERT_COIN, List.of(bs(0xaa), bs(0xaa), max, value("[]")));
    assertThrows(
        CekMachine.CekException.class,
        () ->
            Builtins.evaluateBuiltin(
                UplcAst.BuiltinFunction.UNION_VALUE, List.of(a, a))); // max + max overflows
  }

  @Test
  void scaleValue_multipliesAndZeroEmpties() {
    var v = value("[(#aa, [(#aa, 3)])]");
    var s =
        (UplcAst.Const.ValueValue)
            Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.SCALE_VALUE, List.of(integer(4), v));
    assertEquals(BigInteger.valueOf(12), s.assets().get("aa").get("aa"));
    var z =
        (UplcAst.Const.ValueValue)
            Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.SCALE_VALUE, List.of(integer(0), v));
    assertTrue(z.assets().isEmpty());
  }

  @Test
  void valueData_roundTrip() {
    var v = value("[(#aa, [(#aa, 100)]), (#bb, [(#cc, 5)])]");
    var d = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.VALUE_DATA, List.of(v));
    var back = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_VALUE_DATA, List.of(d));
    assertEquals(v, back);
  }

  @Test
  void insertCoin_rejectsHugeQuantityAndOversizeKey() {
    var v = value("[]");
    var huge = new UplcAst.Const.IntegerValue(BigInteger.ONE.shiftLeft(127)); // 2^127 > max
    assertThrows(
        CekMachine.CekException.class,
        () ->
            Builtins.evaluateBuiltin(
                UplcAst.BuiltinFunction.INSERT_COIN, List.of(bs(0xaa), bs(0xaa), huge, v)));
    var oversize = new UplcAst.Const.ByteStringValue(new byte[33]);
    assertThrows(
        CekMachine.CekException.class,
        () ->
            Builtins.evaluateBuiltin(
                UplcAst.BuiltinFunction.INSERT_COIN, List.of(oversize, bs(0xaa), integer(1), v)));
  }

  @Test
  void unValueData_rejectsNonCanonicalZero() {
    // A Data map with a zero quantity is not a canonical Value.
    var d =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.MAP_DATA,
            List.of(
                new UplcAst.Const.ProtoList(
                    List.of(
                        new UplcAst.Const.ProtoPair(
                            Builtins.evaluateBuiltin(
                                UplcAst.BuiltinFunction.B_DATA, List.of(bs(0xaa))),
                            Builtins.evaluateBuiltin(
                                UplcAst.BuiltinFunction.MAP_DATA,
                                List.of(
                                    new UplcAst.Const.ProtoList(
                                        List.of(
                                            new UplcAst.Const.ProtoPair(
                                                Builtins.evaluateBuiltin(
                                                    UplcAst.BuiltinFunction.B_DATA,
                                                    List.of(bs(0xaa))),
                                                Builtins.evaluateBuiltin(
                                                    UplcAst.BuiltinFunction.I_DATA,
                                                    List.of(integer(0)))))))))))));
    assertThrows(
        CekMachine.CekException.class,
        () -> Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.UN_VALUE_DATA, List.of(d)));
  }

  @Test
  void valueLiteral_rejectsOversizeKeyAndOutOfRangeQuantity() {
    assertThrows(
        RuntimeException.class,
        () ->
            UplcParser.parse( // 33-byte currency key
                "(program 1.0.0 (con value [(#" + "aa".repeat(33) + ", [(#, 1)])]))"));
    assertThrows(
        RuntimeException.class,
        () ->
            UplcParser.parse( // quantity 2^127 (> max)
                "(program 1.0.0 (con value [(#, [(#,"
                    + " 170141183460469231731687303715884105728)])]))"));
  }

  @Test
  void valueLiteral_mergesDuplicateKeys() {
    // CIP-153 value literal: duplicate token keys are summed (123 + 456 = 579).
    var v = value("[(#, [(#, 123), (#, 456)])]");
    assertEquals(BigInteger.valueOf(579), v.assets().get("").get(""));
  }

  private static UplcAst.Const bs(int... bytes) {
    byte[] b = new byte[bytes.length];
    for (int i = 0; i < bytes.length; i++) b[i] = (byte) bytes[i];
    return new UplcAst.Const.ByteStringValue(b);
  }

  private static UplcAst.Const integer(long n) {
    return new UplcAst.Const.IntegerValue(BigInteger.valueOf(n));
  }

  private static UplcAst.Const bool(boolean b) {
    return new UplcAst.Const.BoolValue(b);
  }
}
