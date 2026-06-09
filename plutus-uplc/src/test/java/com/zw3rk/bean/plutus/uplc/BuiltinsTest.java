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
  }
}
