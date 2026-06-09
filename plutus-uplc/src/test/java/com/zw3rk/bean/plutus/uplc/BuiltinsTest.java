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

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.util.List;

/**
 * Unit tests for {@link Builtins}.
 */
class BuiltinsTest {

  // ===========================================================================
  // Integer builtins
  // ===========================================================================

  @Test
  void addInteger() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.ADD_INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(5)), result);
  }

  @Test
  void addIntegerLarge() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.ADD_INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(new BigInteger("1000000000000000000000000")),
            new UplcAst.Const.IntegerValue(new BigInteger("2000000000000000000000000"))));
    assertEquals(
        new UplcAst.Const.IntegerValue(new BigInteger("3000000000000000000000000")),
        result);
  }

  @Test
  void addIntegerNegative() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.ADD_INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(-5)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(-2)), result);
  }

  @Test
  void subtractInteger() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.SUBTRACT_INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(10)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(7)), result);
  }

  @Test
  void multiplyInteger() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.MULTIPLY_INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(4)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(5))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(20)), result);
  }

  @Test
  void divideIntegerCeiling() {
    // 10 / 3 = 4 (ceiling)
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.DIVIDE_INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(10)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(4)), result);
  }

  @Test
  void divideIntegerNegativeCeiling() {
    // -10 / 3 = -3 (ceiling: -3.33... → -3)
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.DIVIDE_INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(-10)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(-3)), result);
  }

  @Test
  void divideIntegerNegativeByNegative() {
    // -10 / -3 = 4 (ceiling: 3.33... → 4)
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.DIVIDE_INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(-10)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(-3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(4)), result);
  }

  @Test
  void divideIntegerExact() {
    // 9 / 3 = 3
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.DIVIDE_INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(9)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(3)), result);
  }

  @Test
  void divideByZero() {
    assertThrows(ArithmeticException.class, () -> {
      Builtins.evaluateBuiltin(
          UplcAst.BuiltinFunction.DIVIDE_INTEGER,
          List.of(
              new UplcAst.Const.IntegerValue(BigInteger.valueOf(10)),
              new UplcAst.Const.IntegerValue(BigInteger.valueOf(0))));
    });
  }

  @Test
  void quotientByZero() {
    assertThrows(ArithmeticException.class, () -> {
      Builtins.evaluateBuiltin(
          UplcAst.BuiltinFunction.QUOTIENT_INTEGER,
          List.of(
              new UplcAst.Const.IntegerValue(BigInteger.valueOf(10)),
              new UplcAst.Const.IntegerValue(BigInteger.valueOf(0))));
    });
  }

  @Test
  void quotientInteger() {
    // 10 / 3 = 3 (truncating)
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.QUOTIENT_INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(10)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(3)), result);
  }

  @Test
  void quotientIntegerNegative() {
    // -10 / 3 = -3 (truncating toward zero)
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.QUOTIENT_INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(-10)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(-3)), result);
  }

  @Test
  void remainderInteger() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.REMAINDER_INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(10)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)), result);
  }

  @Test
  void remainderIntegerNegative() {
    // -10 remainder 3 = -1
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.REMAINDER_INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(-10)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(-1)), result);
  }

  @Test
  void modInteger() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.MOD_INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(10)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)), result);
  }

  @Test
  void modIntegerNegative() {
    // -10 mod 3 = 2
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.MOD_INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(-10)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)), result);
  }

  @Test
  void modIntegerNegativeByNegative() {
    // -10 mod -3 = 2 (non-negative result)
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.MOD_INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(-10)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(-3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)), result);
  }

  @Test
  void equalsIntegerTrue() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.EQUALS_INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(42)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(42))));
    assertEquals(new UplcAst.Const.BoolValue(true), result);
  }

  @Test
  void equalsIntegerFalse() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.EQUALS_INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(42)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(99))));
    assertEquals(new UplcAst.Const.BoolValue(false), result);
  }

  @Test
  void lessThanInteger() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.LESS_THAN_INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(3)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(5))));
    assertEquals(new UplcAst.Const.BoolValue(true), result);
  }

  @Test
  void lessThanIntegerFalse() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.LESS_THAN_INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(5)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.BoolValue(false), result);
  }

  @Test
  void lessThanEqualsInteger() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.LESS_THAN_EQUALS_INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(3)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.BoolValue(true), result);
  }

  @Test
  void lessThanEqualsIntegerStrictlyLess() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.LESS_THAN_EQUALS_INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.BoolValue(true), result);
  }

  @Test
  void lessThanEqualsIntegerFalse() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.LESS_THAN_EQUALS_INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(5)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.BoolValue(false), result);
  }

  // ===========================================================================
  // Bytestring builtins
  // ===========================================================================

  @Test
  void appendByteString() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.APPEND_BYTESTRING,
        List.of(
            new UplcAst.Const.ByteStringValue(new byte[]{0x01}),
            new UplcAst.Const.ByteStringValue(new byte[]{0x02})));
    assertArrayEquals(new byte[]{0x01, 0x02},
        ((UplcAst.Const.ByteStringValue) result).bytes());
  }

  @Test
  void appendByteStringEmpty() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.APPEND_BYTESTRING,
        List.of(
            new UplcAst.Const.ByteStringValue(new byte[]{}),
            new UplcAst.Const.ByteStringValue(new byte[]{0x01, 0x02})));
    assertArrayEquals(new byte[]{0x01, 0x02},
        ((UplcAst.Const.ByteStringValue) result).bytes());
  }

  @Test
  void consByteString() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.CONS_BYTESTRING,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(0x42)),
            new UplcAst.Const.ByteStringValue(new byte[]{0x01, 0x02})));
    assertArrayEquals(new byte[]{0x42, 0x01, 0x02},
        ((UplcAst.Const.ByteStringValue) result).bytes());
  }

  @Test
  void consByteStringByteOutOfRange() {
    assertThrows(IllegalArgumentException.class, () -> {
      Builtins.evaluateBuiltin(
          UplcAst.BuiltinFunction.CONS_BYTESTRING,
          List.of(
              new UplcAst.Const.IntegerValue(BigInteger.valueOf(256)),
              new UplcAst.Const.ByteStringValue(new byte[]{0x01})));
    });
  }

  @Test
  void sliceByteString() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.SLICE_BYTESTRING,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)),
            new UplcAst.Const.ByteStringValue(new byte[]{0x01, 0x02, 0x03, 0x04})));
    assertArrayEquals(new byte[]{0x02, 0x03},
        ((UplcAst.Const.ByteStringValue) result).bytes());
  }

  @Test
  void sliceByteStringNegativeStart() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.SLICE_BYTESTRING,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(-1)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)),
            new UplcAst.Const.ByteStringValue(new byte[]{0x01, 0x02, 0x03})));
    assertArrayEquals(new byte[]{0x01, 0x02},
        ((UplcAst.Const.ByteStringValue) result).bytes());
  }

  @Test
  void sliceByteStringPastEnd() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.SLICE_BYTESTRING,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(100)),
            new UplcAst.Const.ByteStringValue(new byte[]{0x01, 0x02, 0x03})));
    assertArrayEquals(new byte[]{0x02, 0x03},
        ((UplcAst.Const.ByteStringValue) result).bytes());
  }

  @Test
  void lengthOfByteString() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.LENGTH_OF_BYTESTRING,
        List.of(new UplcAst.Const.ByteStringValue(new byte[]{0x01, 0x02, 0x03})));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(3)), result);
  }

  @Test
  void indexByteString() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.INDEX_BYTESTRING,
        List.of(
            new UplcAst.Const.ByteStringValue(new byte[]{0x10, 0x20, 0x30}),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(1))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(0x20)), result);
  }

  @Test
  void indexByteStringOutOfBounds() {
    assertThrows(IndexOutOfBoundsException.class, () -> {
      Builtins.evaluateBuiltin(
          UplcAst.BuiltinFunction.INDEX_BYTESTRING,
          List.of(
              new UplcAst.Const.ByteStringValue(new byte[]{0x01}),
              new UplcAst.Const.IntegerValue(BigInteger.valueOf(5))));
    });
  }

  @Test
  void equalsByteStringTrue() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.EQUALS_BYTESTRING,
        List.of(
            new UplcAst.Const.ByteStringValue(new byte[]{0x01, 0x02}),
            new UplcAst.Const.ByteStringValue(new byte[]{0x01, 0x02})));
    assertEquals(new UplcAst.Const.BoolValue(true), result);
  }

  @Test
  void equalsByteStringFalse() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.EQUALS_BYTESTRING,
        List.of(
            new UplcAst.Const.ByteStringValue(new byte[]{0x01, 0x02}),
            new UplcAst.Const.ByteStringValue(new byte[]{0x01, 0x03})));
    assertEquals(new UplcAst.Const.BoolValue(false), result);
  }

  // ===========================================================================
  // Bool / Unit builtins
  // ===========================================================================

  @Test
  void ifThenElseTrue() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.IF_THEN_ELSE,
        List.of(
            new UplcAst.Const.BoolValue(true),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(2))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)), result);
  }

  @Test
  void ifThenElseFalse() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.IF_THEN_ELSE,
        List.of(
            new UplcAst.Const.BoolValue(false),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(2))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)), result);
  }

  @Test
  void chooseUnit() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.CHOOSE_UNIT,
        List.of(
            new UplcAst.Const.UnitValue(),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(42))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(42)), result);
  }

  // ===========================================================================
  // Pair / List builtins
  // ===========================================================================

  @Test
  void fstPair() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.FST_PAIR,
        List.of(new UplcAst.Const.ProtoPair(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(10)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(20)))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(10)), result);
  }

  @Test
  void sndPair() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.SND_PAIR,
        List.of(new UplcAst.Const.ProtoPair(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(10)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(20)))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(20)), result);
  }

  @Test
  void chooseListEmpty() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.CHOOSE_LIST,
        List.of(
            new UplcAst.Const.ProtoList(List.of()),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)),  // nil case
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)))); // cons case
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)), result);
  }

  @Test
  void chooseListNonEmpty() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.CHOOSE_LIST,
        List.of(
            new UplcAst.Const.ProtoList(List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(42)))),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(2))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)), result);
  }

  @Test
  void mkCons() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.MK_CONS,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)),
            new UplcAst.Const.ProtoList(List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))))));
    var list = (UplcAst.Const.ProtoList) result;
    assertEquals(3, list.elements().size());
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)), list.elements().get(0));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)), list.elements().get(1));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(3)), list.elements().get(2));
  }

  @Test
  void headList() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.HEAD_LIST,
        List.of(new UplcAst.Const.ProtoList(List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(10)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(20))))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(10)), result);
  }

  @Test
  void headListEmpty() {
    assertThrows(IllegalArgumentException.class, () -> {
      Builtins.evaluateBuiltin(
          UplcAst.BuiltinFunction.HEAD_LIST,
          List.of(new UplcAst.Const.ProtoList(List.of())));
    });
  }

  @Test
  void tailList() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.TAIL_LIST,
        List.of(new UplcAst.Const.ProtoList(List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(10)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(20)),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(30))))));
    var list = (UplcAst.Const.ProtoList) result;
    assertEquals(2, list.elements().size());
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(20)), list.elements().get(0));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(30)), list.elements().get(1));
  }

  @Test
  void nullListTrue() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.NULL_LIST,
        List.of(new UplcAst.Const.ProtoList(List.of())));
    assertEquals(new UplcAst.Const.BoolValue(true), result);
  }

  @Test
  void nullListFalse() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.NULL_LIST,
        List.of(new UplcAst.Const.ProtoList(List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(1))))));
    assertEquals(new UplcAst.Const.BoolValue(false), result);
  }

  // ===========================================================================
  // Data builtins
  // ===========================================================================

  @Test
  void iDataEncodeDecode() {
    // Encode
    var iDataResult = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(42))));
    assertTrue(iDataResult instanceof UplcAst.Const.DataValue);

    // Decode
    var unIDataResult = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.UN_I_DATA,
        List.of(iDataResult));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(42)), unIDataResult);
  }

  @Test
  void iDataEncodeDecodeNegative() {
    var iDataResult = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(-5))));
    var unIDataResult = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.UN_I_DATA,
        List.of(iDataResult));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(-5)), unIDataResult);
  }

  @Test
  void iDataEncodeDecodeLarge() {
    var big = new BigInteger("12345678901234567890");
    var iDataResult = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(big)));
    var unIDataResult = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.UN_I_DATA,
        List.of(iDataResult));
    assertEquals(new UplcAst.Const.IntegerValue(big), unIDataResult);
  }

  @Test
  void bDataEncodeDecode() {
    var bDataResult = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.B_DATA,
        List.of(new UplcAst.Const.ByteStringValue(new byte[]{0x01, 0x02, 0x03})));
    assertTrue(bDataResult instanceof UplcAst.Const.DataValue);

    var unBDataResult = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.UN_B_DATA,
        List.of(bDataResult));
    assertArrayEquals(new byte[]{0x01, 0x02, 0x03},
        ((UplcAst.Const.ByteStringValue) unBDataResult).bytes());
  }

  @Test
  void constrDataEncodeDecode() {
    // Build a Const data with tag 0 and two args
    var argList = new UplcAst.Const.ProtoList(List.of(
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
            List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(100)))),
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
            List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(200))))));

    var constrResult = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.CONSTR_DATA,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(0)),
            argList));
    assertTrue(constrResult instanceof UplcAst.Const.DataValue);

    // Decode
    var unConstrResult = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.UN_CONSTR_DATA,
        List.of(constrResult));
    assertTrue(unConstrResult instanceof UplcAst.Const.ProtoPair);
    var pair = (UplcAst.Const.ProtoPair) unConstrResult;
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(0)), pair.fst());

    var decodedArgs = (UplcAst.Const.ProtoList) pair.snd();
    assertEquals(2, decodedArgs.elements().size());
  }

  @Test
  void mapDataEncodeDecode() {
    // Build a list of pairs
    var key1 = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(1))));
    var val1 = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.B_DATA,
        List.of(new UplcAst.Const.ByteStringValue(new byte[]{0x41})));

    var pairList = new UplcAst.Const.ProtoList(List.<UplcAst.Const>of(
        new UplcAst.Const.ProtoPair((UplcAst.Const.DataValue) key1, (UplcAst.Const.DataValue) val1)));

    var mapResult = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.MAP_DATA,
        List.of(pairList));
    assertTrue(mapResult instanceof UplcAst.Const.DataValue);

    // Decode
    var unMapResult = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.UN_MAP_DATA,
        List.of(mapResult));
    assertTrue(unMapResult instanceof UplcAst.Const.ProtoList);
    var decodedList = (UplcAst.Const.ProtoList) unMapResult;
    assertEquals(1, decodedList.elements().size());
  }

  @Test
  void listDataEncodeDecode() {
    var item1 = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(1))));
    var item2 = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(2))));

    var dataList = new UplcAst.Const.ProtoList(List.<UplcAst.Const>of(
        (UplcAst.Const.DataValue) item1, (UplcAst.Const.DataValue) item2));

    var listResult = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.LIST_DATA,
        List.of(dataList));
    assertTrue(listResult instanceof UplcAst.Const.DataValue);

    // Decode
    var unListResult = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.UN_LIST_DATA,
        List.of(listResult));
    assertTrue(unListResult instanceof UplcAst.Const.ProtoList);
    var decodedList = (UplcAst.Const.ProtoList) unListResult;
    assertEquals(2, decodedList.elements().size());
  }

  @Test
  void equalsDataTrue() {
    var d1 = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(42))));
    var d2 = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(42))));

    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.EQUALS_DATA,
        List.of(d1, d2));
    assertEquals(new UplcAst.Const.BoolValue(true), result);
  }

  @Test
  void equalsDataFalse() {
    var d1 = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(42))));
    var d2 = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(99))));

    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.EQUALS_DATA,
        List.of(d1, d2));
    assertEquals(new UplcAst.Const.BoolValue(false), result);
  }

  @Test
  void serialiseDataRoundtrip() {
    var data = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(123))));
    var serialised = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.SERIALISE_DATA,
        List.of(data));
    assertTrue(serialised instanceof UplcAst.Const.ByteStringValue);
  }

  @Test
  void mkPairData() {
    var d1 = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(1))));
    var d2 = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.B_DATA,
        List.of(new UplcAst.Const.ByteStringValue(new byte[]{0x42})));

    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.MK_PAIR_DATA,
        List.of(d1, d2));
    assertTrue(result instanceof UplcAst.Const.ProtoPair);
    var pair = (UplcAst.Const.ProtoPair) result;
    assertTrue(pair.fst() instanceof UplcAst.Const.DataValue);
    assertTrue(pair.snd() instanceof UplcAst.Const.DataValue);
  }

  @Test
  void mkNilData() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.MK_NIL_DATA,
        List.of(new UplcAst.Const.UnitValue()));
    assertTrue(result instanceof UplcAst.Const.ProtoList);
    var list = (UplcAst.Const.ProtoList) result;
    assertTrue(list.elements().isEmpty());
  }

  @Test
  void mkNilPairData() {
    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.MK_NIL_PAIR_DATA,
        List.of(new UplcAst.Const.UnitValue()));
    assertTrue(result instanceof UplcAst.Const.ProtoList);
    var list = (UplcAst.Const.ProtoList) result;
    assertTrue(list.elements().isEmpty());
  }

  // ===========================================================================
  // chooseData tests
  // ===========================================================================

  @Test
  void chooseDataIntegerBranch() {
    var data = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(5))));

    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.CHOOSE_DATA,
        List.of(
            data,
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)), // constr
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)), // map
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(3)), // list
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(4)), // int
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(5))  // byte
        ));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(4)), result);
  }

  @Test
  void chooseDataBytestringBranch() {
    var data = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.B_DATA,
        List.of(new UplcAst.Const.ByteStringValue(new byte[]{0x01})));

    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.CHOOSE_DATA,
        List.of(
            data,
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)), // constr
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)), // map
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(3)), // list
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(4)), // int
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(5))  // byte
        ));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(5)), result);
  }

  @Test
  void chooseDataListBranch() {
    var item = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.I_DATA,
        List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(1))));
    List<UplcAst.Const> items = List.of(item);
    var data = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.LIST_DATA,
        List.of(new UplcAst.Const.ProtoList(items)));

    var result = Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.CHOOSE_DATA,
        List.of(
            data,
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)), // constr
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)), // map
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(3)), // list
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(4)), // int
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(5))  // byte
        ));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(3)), result);
  }

  // ===========================================================================
  // Type checking errors
  // ===========================================================================

  @Test
  void addIntegerWrongType() {
    assertThrows(IllegalArgumentException.class, () -> {
      Builtins.evaluateBuiltin(
          UplcAst.BuiltinFunction.ADD_INTEGER,
          List.of(
              new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)),
              new UplcAst.Const.BoolValue(true)));
    });
  }

  @Test
  void equalsByteStringWrongType() {
    assertThrows(IllegalArgumentException.class, () -> {
      Builtins.evaluateBuiltin(
          UplcAst.BuiltinFunction.EQUALS_BYTESTRING,
          List.of(
              new UplcAst.Const.ByteStringValue(new byte[]{0x01}),
              new UplcAst.Const.IntegerValue(BigInteger.valueOf(1))));
    });
  }

  @Test
  void ifThenElseWrongType() {
    assertThrows(IllegalArgumentException.class, () -> {
      Builtins.evaluateBuiltin(
          UplcAst.BuiltinFunction.IF_THEN_ELSE,
          List.of(
              new UplcAst.Const.IntegerValue(BigInteger.valueOf(0)),
              new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)),
              new UplcAst.Const.IntegerValue(BigInteger.valueOf(2))));
    });
  }

  // ===========================================================================
  // Unimplemented builtins
  // ===========================================================================

  @Test
  void unimplementedBuiltin() {
    assertThrows(UnsupportedOperationException.class, () -> {
      Builtins.evaluateBuiltin(
          UplcAst.BuiltinFunction.SHA2_256,
          List.of(new UplcAst.Const.ByteStringValue(new byte[]{0x01})));
    });
  }

  @Test
  void unimplementedBLSBuiltin() {
    assertThrows(UnsupportedOperationException.class, () -> {
      Builtins.evaluateBuiltin(
          UplcAst.BuiltinFunction.BLS12_381_G1_ADD,
          List.of());
    });
  }
}
