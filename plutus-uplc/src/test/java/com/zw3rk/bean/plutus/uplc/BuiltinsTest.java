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

import com.zw3rk.bean.crypto.Ed25519;
import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link Builtins}. */
class BuiltinsTest {

  // ===========================================================================
  // Integer builtins
  // ===========================================================================

  @Test
  void addInteger() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.ADD_INTEGER,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(5)), result);
  }

  @Test
  void addIntegerLarge() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.ADD_INTEGER,
            List.of(
                new UplcAst.Const.IntegerValue(new BigInteger("1000000000000000000000000")),
                new UplcAst.Const.IntegerValue(new BigInteger("2000000000000000000000000"))));
    assertEquals(
        new UplcAst.Const.IntegerValue(new BigInteger("3000000000000000000000000")), result);
  }

  @Test
  void addIntegerNegative() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.ADD_INTEGER,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(-5)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(-2)), result);
  }

  @Test
  void subtractInteger() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.SUBTRACT_INTEGER,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(10)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(7)), result);
  }

  @Test
  void multiplyInteger() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.MULTIPLY_INTEGER,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(4)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(5))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(20)), result);
  }

  @Test
  void divideIntegerFloor() {
    // 10 / 3 = 3 (floor division: 3.33... → 3)
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.DIVIDE_INTEGER,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(10)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(3)), result);
  }

  @Test
  void divideIntegerNegativeFloor() {
    // -10 / 3 = -4 (floor: -3.33... → -4)
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.DIVIDE_INTEGER,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(-10)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(-4)), result);
  }

  @Test
  void divideIntegerNegativeByNegative() {
    // -10 / -3 = 3 (floor: 3.33... → 3)
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.DIVIDE_INTEGER,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(-10)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(-3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(3)), result);
  }

  @Test
  void divideIntegerExact() {
    // 9 / 3 = 3
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.DIVIDE_INTEGER,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(9)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(3)), result);
  }

  @Test
  void divideByZero() {
    assertThrows(
        ArithmeticException.class,
        () -> {
          Builtins.evaluateBuiltin(
              UplcAst.BuiltinFunction.DIVIDE_INTEGER,
              List.of(
                  new UplcAst.Const.IntegerValue(BigInteger.valueOf(10)),
                  new UplcAst.Const.IntegerValue(BigInteger.valueOf(0))));
        });
  }

  @Test
  void quotientByZero() {
    assertThrows(
        ArithmeticException.class,
        () -> {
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
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.QUOTIENT_INTEGER,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(10)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(3)), result);
  }

  @Test
  void quotientIntegerNegative() {
    // -10 / 3 = -3 (truncating toward zero)
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.QUOTIENT_INTEGER,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(-10)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(-3)), result);
  }

  @Test
  void remainderInteger() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.REMAINDER_INTEGER,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(10)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)), result);
  }

  @Test
  void remainderIntegerNegative() {
    // -10 remainder 3 = -1
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.REMAINDER_INTEGER,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(-10)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(-1)), result);
  }

  @Test
  void modInteger() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.MOD_INTEGER,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(10)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)), result);
  }

  @Test
  void modIntegerNegative() {
    // -10 mod 3 = 2
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.MOD_INTEGER,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(-10)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)), result);
  }

  @Test
  void modIntegerNegativeByNegative() {
    // -10 mod -3 = -1 (floor-compatible mod: same sign as divisor)
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.MOD_INTEGER,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(-10)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(-3))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(-1)), result);
  }

  @Test
  void equalsIntegerTrue() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.EQUALS_INTEGER,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(42)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(42))));
    assertEquals(new UplcAst.Const.BoolValue(true), result);
  }

  @Test
  void equalsIntegerFalse() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.EQUALS_INTEGER,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(42)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(99))));
    assertEquals(new UplcAst.Const.BoolValue(false), result);
  }

  @Test
  void lessThanInteger() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.LESS_THAN_INTEGER,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(3)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(5))));
    assertEquals(new UplcAst.Const.BoolValue(true), result);
  }

  @Test
  void lessThanIntegerFalse() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.LESS_THAN_INTEGER,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(5)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.BoolValue(false), result);
  }

  @Test
  void lessThanEqualsInteger() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.LESS_THAN_EQUALS_INTEGER,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(3)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.BoolValue(true), result);
  }

  @Test
  void lessThanEqualsIntegerStrictlyLess() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.LESS_THAN_EQUALS_INTEGER,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
    assertEquals(new UplcAst.Const.BoolValue(true), result);
  }

  @Test
  void lessThanEqualsIntegerFalse() {
    var result =
        Builtins.evaluateBuiltin(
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
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.APPEND_BYTESTRING,
            List.of(
                new UplcAst.Const.ByteStringValue(new byte[] {0x01}),
                new UplcAst.Const.ByteStringValue(new byte[] {0x02})));
    assertArrayEquals(new byte[] {0x01, 0x02}, ((UplcAst.Const.ByteStringValue) result).bytes());
  }

  @Test
  void appendByteStringEmpty() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.APPEND_BYTESTRING,
            List.of(
                new UplcAst.Const.ByteStringValue(new byte[] {}),
                new UplcAst.Const.ByteStringValue(new byte[] {0x01, 0x02})));
    assertArrayEquals(new byte[] {0x01, 0x02}, ((UplcAst.Const.ByteStringValue) result).bytes());
  }

  @Test
  void consByteString() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.CONS_BYTESTRING,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(0x42)),
                new UplcAst.Const.ByteStringValue(new byte[] {0x01, 0x02})));
    assertArrayEquals(
        new byte[] {0x42, 0x01, 0x02}, ((UplcAst.Const.ByteStringValue) result).bytes());
  }

  @Test
  void consByteStringByteOutOfRange() {
    assertThrows(
        RuntimeException.class,
        () -> { // accepts both IllegalArgumentException and UnsupportedOperationException
          Builtins.evaluateBuiltin(
              UplcAst.BuiltinFunction.CONS_BYTESTRING,
              List.of(
                  new UplcAst.Const.IntegerValue(BigInteger.valueOf(256)),
                  new UplcAst.Const.ByteStringValue(new byte[] {0x01})));
        });
  }

  @Test
  void sliceByteString() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.SLICE_BYTESTRING,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)),
                new UplcAst.Const.ByteStringValue(new byte[] {0x01, 0x02, 0x03, 0x04})));
    assertArrayEquals(new byte[] {0x02, 0x03}, ((UplcAst.Const.ByteStringValue) result).bytes());
  }

  @Test
  void sliceByteStringNegativeStart() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.SLICE_BYTESTRING,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(-1)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)),
                new UplcAst.Const.ByteStringValue(new byte[] {0x01, 0x02, 0x03})));
    assertArrayEquals(new byte[] {0x01, 0x02}, ((UplcAst.Const.ByteStringValue) result).bytes());
  }

  @Test
  void sliceByteStringPastEnd() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.SLICE_BYTESTRING,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(100)),
                new UplcAst.Const.ByteStringValue(new byte[] {0x01, 0x02, 0x03})));
    assertArrayEquals(new byte[] {0x02, 0x03}, ((UplcAst.Const.ByteStringValue) result).bytes());
  }

  /**
   * The largest count that fits a signed 64-bit integer must clamp to the remaining bytes, exactly
   * as {@link #sliceByteStringPastEnd()} does for a small over-long count.
   *
   * <p>Narrowing the index arguments with {@code BigInteger.longValue()} kept only the low 64 bits,
   * and the {@code start + count > bs.length} guard then overflowed: {@code 1 + (2^63-1)} wraps to
   * {@code Long.MIN_VALUE}, which is not greater than the length, so the clamp did not fire and
   * {@code new byte[(int) Long.MAX_VALUE]} became {@code new byte[-1]}. The resulting
   * NegativeArraySizeException fails the redeemer, while the reference evaluator takes the count as
   * an {@code Int} and runs {@code BS.take}, and the script succeeds — an accept/reject divergence
   * from one builtin call.
   */
  @Test
  void sliceByteStringCountAboveSignedLongClampsInsteadOfCrashing() {
    byte[] bs = new byte[13];
    for (int i = 0; i < bs.length; i++) {
      bs[i] = (byte) (i + 1);
    }
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.SLICE_BYTESTRING,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.ONE),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(Long.MAX_VALUE)),
                new UplcAst.Const.ByteStringValue(bs)));
    byte[] expected = new byte[12];
    System.arraycopy(bs, 1, expected, 0, 12);
    assertArrayEquals(expected, ((UplcAst.Const.ByteStringValue) result).bytes());
  }

  /**
   * A count at 2^64 fails: plutus takes the count as an {@code Int} under every variant (plutus
   * 1.68.0.0 {@code PlutusCore/Default/Builtins.hs:1306-1320}), and unlifting an {@code Int}
   * outside a signed 64-bit integer fails ({@code PlutusCore/Default/Universe.hs:553-574}). X59;
   * the truncating narrow once made it wrap to 0.
   */
  @Test
  void sliceByteStringCountAtTwoToTheSixtyFourFails() {
    assertThrows(
        CekMachine.CekException.class,
        () ->
            Builtins.evaluateBuiltin(
                UplcAst.BuiltinFunction.SLICE_BYTESTRING,
                List.of(
                    new UplcAst.Const.IntegerValue(BigInteger.ONE),
                    new UplcAst.Const.IntegerValue(BigInteger.TWO.pow(64)),
                    new UplcAst.Const.ByteStringValue(new byte[] {0x01, 0x02, 0x03}))));
  }

  /**
   * A start at 2^64 fails, as the count does (X59). At 2^64 the truncating narrow once gave {@code
   * longValue() == 0}, so the slice ran from offset 0 and returned the whole tail.
   */
  @Test
  void sliceByteStringStartAtTwoToTheSixtyFourFails() {
    assertThrows(
        CekMachine.CekException.class,
        () ->
            Builtins.evaluateBuiltin(
                UplcAst.BuiltinFunction.SLICE_BYTESTRING,
                List.of(
                    new UplcAst.Const.IntegerValue(BigInteger.TWO.pow(64)),
                    new UplcAst.Const.IntegerValue(BigInteger.valueOf(5)),
                    new UplcAst.Const.ByteStringValue(new byte[] {0x01, 0x02, 0x03}))));
  }

  /** A negative count below -2^63 fails rather than wrapping positive (X59). */
  @Test
  void sliceByteStringCountBelowSignedLongFails() {
    assertThrows(
        CekMachine.CekException.class,
        () ->
            Builtins.evaluateBuiltin(
                UplcAst.BuiltinFunction.SLICE_BYTESTRING,
                List.of(
                    new UplcAst.Const.IntegerValue(BigInteger.ZERO),
                    new UplcAst.Const.IntegerValue(BigInteger.TWO.pow(64).negate()),
                    new UplcAst.Const.ByteStringValue(new byte[] {0x01, 0x02, 0x03}))));
  }

  @Test
  void lengthOfByteString() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.LENGTH_OF_BYTESTRING,
            List.of(new UplcAst.Const.ByteStringValue(new byte[] {0x01, 0x02, 0x03})));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(3)), result);
  }

  @Test
  void indexByteString() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.INDEX_BYTESTRING,
            List.of(
                new UplcAst.Const.ByteStringValue(new byte[] {0x10, 0x20, 0x30}),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(1))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(0x20)), result);
  }

  @Test
  void indexByteStringOutOfBounds() {
    assertThrows(
        IndexOutOfBoundsException.class,
        () -> {
          Builtins.evaluateBuiltin(
              UplcAst.BuiltinFunction.INDEX_BYTESTRING,
              List.of(
                  new UplcAst.Const.ByteStringValue(new byte[] {0x01}),
                  new UplcAst.Const.IntegerValue(BigInteger.valueOf(5))));
        });
  }

  @Test
  void equalsByteStringTrue() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.EQUALS_BYTESTRING,
            List.of(
                new UplcAst.Const.ByteStringValue(new byte[] {0x01, 0x02}),
                new UplcAst.Const.ByteStringValue(new byte[] {0x01, 0x02})));
    assertEquals(new UplcAst.Const.BoolValue(true), result);
  }

  @Test
  void equalsByteStringFalse() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.EQUALS_BYTESTRING,
            List.of(
                new UplcAst.Const.ByteStringValue(new byte[] {0x01, 0x02}),
                new UplcAst.Const.ByteStringValue(new byte[] {0x01, 0x03})));
    assertEquals(new UplcAst.Const.BoolValue(false), result);
  }

  // ===========================================================================
  // Bool / Unit builtins
  // ===========================================================================

  @Test
  void ifThenElseTrue() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.IF_THEN_ELSE,
            List.of(
                new UplcAst.Const.BoolValue(true),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(2))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)), result);
  }

  @Test
  void ifThenElseFalse() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.IF_THEN_ELSE,
            List.of(
                new UplcAst.Const.BoolValue(false),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(2))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)), result);
  }

  @Test
  void chooseUnit() {
    var result =
        Builtins.evaluateBuiltin(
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
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.FST_PAIR,
            List.of(
                new UplcAst.Const.ProtoPair(
                    new UplcAst.Const.IntegerValue(BigInteger.valueOf(10)),
                    new UplcAst.Const.IntegerValue(BigInteger.valueOf(20)))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(10)), result);
  }

  @Test
  void sndPair() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.SND_PAIR,
            List.of(
                new UplcAst.Const.ProtoPair(
                    new UplcAst.Const.IntegerValue(BigInteger.valueOf(10)),
                    new UplcAst.Const.IntegerValue(BigInteger.valueOf(20)))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(20)), result);
  }

  @Test
  void chooseListEmpty() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.CHOOSE_LIST,
            List.of(
                new UplcAst.Const.ProtoList(List.of()),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)), // nil case
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)))); // cons case
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)), result);
  }

  @Test
  void chooseListNonEmpty() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.CHOOSE_LIST,
            List.of(
                new UplcAst.Const.ProtoList(
                    List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(42)))),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(2))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)), result);
  }

  @Test
  void mkCons() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.MK_CONS,
            List.of(
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(1)),
                new UplcAst.Const.ProtoList(
                    List.of(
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
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.HEAD_LIST,
            List.of(
                new UplcAst.Const.ProtoList(
                    List.of(
                        new UplcAst.Const.IntegerValue(BigInteger.valueOf(10)),
                        new UplcAst.Const.IntegerValue(BigInteger.valueOf(20))))));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(10)), result);
  }

  @Test
  void headListEmpty() {
    assertThrows(
        RuntimeException.class,
        () -> { // accepts both IllegalArgumentException and UnsupportedOperationException
          Builtins.evaluateBuiltin(
              UplcAst.BuiltinFunction.HEAD_LIST, List.of(new UplcAst.Const.ProtoList(List.of())));
        });
  }

  @Test
  void tailList() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.TAIL_LIST,
            List.of(
                new UplcAst.Const.ProtoList(
                    List.of(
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
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.NULL_LIST, List.of(new UplcAst.Const.ProtoList(List.of())));
    assertEquals(new UplcAst.Const.BoolValue(true), result);
  }

  @Test
  void nullListFalse() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.NULL_LIST,
            List.of(
                new UplcAst.Const.ProtoList(
                    List.of(new UplcAst.Const.IntegerValue(BigInteger.valueOf(1))))));
    assertEquals(new UplcAst.Const.BoolValue(false), result);
  }

  // ===========================================================================
  // Cryptography / hashing builtins
  // ===========================================================================

  @Test
  void sha2_256() {
    // SHA-256 of "abc" = ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad
    byte[] data = new byte[] {0x61, 0x62, 0x63}; // "abc"
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.SHA2_256, List.of(new UplcAst.Const.ByteStringValue(data)));
    byte[] expected =
        hexToBytes("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    assertArrayEquals(expected, ((UplcAst.Const.ByteStringValue) result).bytes());
  }

  @Test
  void sha2_256Empty() {
    // SHA-256 of empty = e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855
    byte[] data = new byte[0];
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.SHA2_256, List.of(new UplcAst.Const.ByteStringValue(data)));
    byte[] expected =
        hexToBytes("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
    assertArrayEquals(expected, ((UplcAst.Const.ByteStringValue) result).bytes());
  }

  @Test
  void sha3_256() {
    // SHA3-256 of "abc" = 3a985da74fe225b2045c172d6bd390bd855f086e3e9d525b46bfe24511431532
    byte[] data = new byte[] {0x61, 0x62, 0x63}; // "abc"
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.SHA3_256, List.of(new UplcAst.Const.ByteStringValue(data)));
    byte[] expected =
        hexToBytes("3a985da74fe225b2045c172d6bd390bd855f086e3e9d525b46bfe24511431532");
    assertArrayEquals(expected, ((UplcAst.Const.ByteStringValue) result).bytes());
  }

  @Test
  void blake2b_256() {
    // Blake2b-256 of empty = 0e5751c026e543b2e8ab2eb06099daa1d1e5df47778f7787faab45cdf12fe3a8
    byte[] data = new byte[0];
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.BLAKE2B_256, List.of(new UplcAst.Const.ByteStringValue(data)));
    byte[] expected =
        hexToBytes("0e5751c026e543b2e8ab2eb06099daa1d1e5df47778f7787faab45cdf12fe3a8");
    assertArrayEquals(expected, ((UplcAst.Const.ByteStringValue) result).bytes());
  }

  @Test
  void blake2b_224() {
    // Blake2b-224 produces 28-byte output
    byte[] data = new byte[0];
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.BLAKE2B_224, List.of(new UplcAst.Const.ByteStringValue(data)));
    byte[] hash = ((UplcAst.Const.ByteStringValue) result).bytes();
    assertEquals(28, hash.length, "Blake2b-224 must produce 28 bytes");
    // Verify consistency: same input → same output
    var result2 =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.BLAKE2B_224, List.of(new UplcAst.Const.ByteStringValue(data)));
    assertArrayEquals(hash, ((UplcAst.Const.ByteStringValue) result2).bytes());
  }

  @Test
  void keccak_256() {
    // Keccak-256 of empty = c5d2460186f7233c927e7db2dcc703c0e500b653ca82273b7bfad8045d85a470
    byte[] data = new byte[0];
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.KECCAK_256, List.of(new UplcAst.Const.ByteStringValue(data)));
    byte[] expected =
        hexToBytes("c5d2460186f7233c927e7db2dcc703c0e500b653ca82273b7bfad8045d85a470");
    assertArrayEquals(expected, ((UplcAst.Const.ByteStringValue) result).bytes());
  }

  // ===========================================================================
  // Ed25519 signature verification (RFC 8032 test vectors)
  // ===========================================================================

  /** Test vector from RFC 8032, section 7.1 (TEST 3). */
  @Test
  void verifyEd25519Valid() {
    // RFC 8032 Test 3 private key (sk):
    byte[] sk = hexToBytes("c5aa8df43f9f837bedb7442f31dcb7b166d38535076f094b85ce3a2e0b4458f7");
    // Derive public key
    byte[] pk = Ed25519.derivePublicKey(sk);
    // Message
    byte[] msg = new byte[] {(byte) 0xaf, 0x00};
    // Sign
    byte[] sig = Ed25519.sign(sk, msg);

    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.VERIFY_ED25519_SIGNATURE,
            List.of(
                new UplcAst.Const.ByteStringValue(pk),
                new UplcAst.Const.ByteStringValue(msg),
                new UplcAst.Const.ByteStringValue(sig)));
    assertEquals(new UplcAst.Const.BoolValue(true), result);
  }

  @Test
  void verifyEd25519Invalid() {
    // Short public key throws (PluC compliance: malformed inputs cause evaluation failure)
    assertThrows(
        IllegalArgumentException.class,
        () ->
            Builtins.evaluateBuiltin(
                UplcAst.BuiltinFunction.VERIFY_ED25519_SIGNATURE,
                List.of(
                    new UplcAst.Const.ByteStringValue(new byte[16]), // too short
                    new UplcAst.Const.ByteStringValue(new byte[] {0x01, 0x02}),
                    new UplcAst.Const.ByteStringValue(new byte[64]))));
  }

  // ===========================================================================
  // String encoding builtins
  // ===========================================================================

  @Test
  void encodeUtf8() {
    // encodeUtf8 : string -> bytestring (Plutus types)
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.ENCODE_UTF8, List.of(new UplcAst.Const.StringValue("hello")));
    assertArrayEquals(
        new byte[] {0x68, 0x65, 0x6c, 0x6c, 0x6f},
        ((UplcAst.Const.ByteStringValue) result).bytes());
  }

  @Test
  void decodeUtf8() {
    // decodeUtf8 : bytestring -> string (Plutus types)
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.DECODE_UTF8,
            List.of(new UplcAst.Const.ByteStringValue(new byte[] {0x68, 0x65, 0x6c, 0x6c, 0x6f})));
    assertEquals("hello", ((UplcAst.Const.StringValue) result).value());
  }

  // ===========================================================================
  // Integer-byte string conversions
  // ===========================================================================

  @Test
  void byteStringToIntegerBigEndian() {
    // 0x0102 = 258 (big-endian)
    byte[] data = new byte[] {0x01, 0x02};
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.BYTE_STRING_TO_INTEGER,
            List.of(
                new UplcAst.Const.BoolValue(true),
                new UplcAst.Const.ByteStringValue(data))); // big-endian
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(258)), result);
  }

  @Test
  void byteStringToIntegerLittleEndian() {
    // 0x0102 = 513 (little-endian: LSB first => 0x0201 = 513)
    byte[] data = new byte[] {0x01, 0x02};
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.BYTE_STRING_TO_INTEGER,
            List.of(
                new UplcAst.Const.BoolValue(false),
                new UplcAst.Const.ByteStringValue(data))); // little-endian
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(513)), result);
  }

  @Test
  void byteStringToIntegerEmpty() {
    byte[] data = new byte[0];
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.BYTE_STRING_TO_INTEGER,
            List.of(new UplcAst.Const.BoolValue(true), new UplcAst.Const.ByteStringValue(data)));
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.ZERO), result);
  }

  @Test
  void integerToByteStringPositive() {
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.INTEGER_TO_BYTE_STRING,
            List.of(
                new UplcAst.Const.BoolValue(true),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(2)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(258))));
    assertArrayEquals(new byte[] {0x01, 0x02}, ((UplcAst.Const.ByteStringValue) result).bytes());
  }

  @Test
  void integerToByteStringPadding() {
    // 255 in 4 bytes => 0x000000ff
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.INTEGER_TO_BYTE_STRING,
            List.of(
                new UplcAst.Const.BoolValue(true),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(4)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(255))));
    assertArrayEquals(
        new byte[] {0x00, 0x00, 0x00, (byte) 0xff},
        ((UplcAst.Const.ByteStringValue) result).bytes());
  }

  @Test
  void integerToByteStringNegative() {
    // Negative inputs are rejected (PluC semantics)
    assertThrows(
        CekMachine.CekException.class,
        () -> {
          Builtins.evaluateBuiltin(
              UplcAst.BuiltinFunction.INTEGER_TO_BYTE_STRING,
              List.of(
                  new UplcAst.Const.BoolValue(true),
                  new UplcAst.Const.IntegerValue(BigInteger.valueOf(4)),
                  new UplcAst.Const.IntegerValue(BigInteger.valueOf(-1))));
        });
  }

  // ===========================================================================
  // BLS12-381 builtins (all throw UnsupportedOperationException)
  // ===========================================================================

  @Test
  void bls12_passes() {
    // Miller loop now implemented — returns MlResult
    var result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.BLS12_381_MILLER_LOOP,
            List.<UplcAst.Const>of(
                new UplcAst.Const.Bls12_381_G1_Element(
                    com.zw3rk.bean.crypto.sodium.Bls12381.g1HashToGroup(new byte[] {1})),
                new UplcAst.Const.Bls12_381_G2_Element(
                    com.zw3rk.bean.crypto.sodium.Bls12381.g2Generator())));
    assertInstanceOf(UplcAst.Const.Bls12_381_MlResult.class, result);
  }

  // ===========================================================================
  // Helper: convert hex string to byte array
  // ===========================================================================

  private static byte[] hexToBytes(String hex) {
    byte[] result = new byte[hex.length() / 2];
    for (int i = 0; i < hex.length(); i += 2) {
      result[i / 2] = (byte) Integer.parseInt(hex.substring(i, i + 2), 16);
    }
    return result;
  }
}
