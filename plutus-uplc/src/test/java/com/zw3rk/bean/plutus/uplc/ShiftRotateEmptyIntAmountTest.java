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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * X58: under the variants that take the shift or rotation amount as an {@code Int} (D to G), an
 * amount outside a signed 64-bit integer fails also when the bytestring is empty.
 *
 * <p><b>The rule.</b> plutus 1.68.0.0 ({@code 0768946c}, the plutus of cardano-ledger {@code
 * a8202cd7f3}) {@code plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs:2234-2263}: under
 * {@code ensurable} (D and E, {@code :2767-2772}) {@code shiftByteStringD} and {@code
 * rotateByteStringD} take the amount as {@code Int}, otherwise as {@code IntegerCostedLiterally};
 * the relays' plutus 1.63.0.0 ({@code f92b7d7d}) {@code :2229-2258}, {@code :2725-2730}, the same;
 * plutus 1.71.0.0 keys the {@code Int} arm on {@code ensurableByteString} (D to G, {@code
 * :2255-2284}, {@code :2813-2819}). The amount is unlifted before the denotation runs, and an
 * {@code Int} outside {@code [minBound, maxBound]} fails ({@code
 * PlutusCore/Default/Universe.hs:553-574}); only then does {@code Bitwise.shiftByteString} / {@code
 * rotateByteString} return an empty bytestring unchanged ({@code PlutusCore/Bitwise.hs:596-608},
 * {@code :619-631}).
 *
 * <p><b>The defect.</b> bean returned the empty bytestring before it checked the amount, so an
 * empty bytestring shifted or rotated by 2^63 evaluated where plutus fails.
 */
final class ShiftRotateEmptyIntAmountTest {

  private static final BigInteger LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE);
  private static final BigInteger LONG_MIN = BigInteger.valueOf(Long.MIN_VALUE);
  private static final List<BigInteger> OUTSIDE =
      List.of(
          LONG_MAX.add(BigInteger.ONE),
          LONG_MIN.subtract(BigInteger.ONE),
          BigInteger.TWO.pow(64),
          BigInteger.TWO.pow(64).negate());

  private static final List<CostModelTemplate> INT_AMOUNT =
      List.of(
          CostModelTemplate.VARIANT_D,
          CostModelTemplate.VARIANT_E,
          CostModelTemplate.VARIANT_F,
          CostModelTemplate.VARIANT_G);

  private static final List<CostModelTemplate> INTEGER_AMOUNT =
      List.of(
          CostModelTemplate.VARIANT_A, CostModelTemplate.VARIANT_B, CostModelTemplate.VARIANT_C);

  /** Under D to G an empty bytestring with an amount outside 64 bits fails, for both builtins. */
  @Test
  void anEmptyBytestringByAnAmountOutside64BitsFailsUnderAnIntAmount() {
    for (CostModelTemplate variant : INT_AMOUNT) {
      for (BigInteger amount : OUTSIDE) {
        for (UplcAst.BuiltinFunction f : builtins()) {
          CekMachine.CekException e =
              assertThrows(
                  CekMachine.CekException.class,
                  () -> apply(f, new byte[0], amount, variant),
                  variant + " " + f + " by " + amount);
          assertTrue(e.getMessage().contains("64-bit"), e.getMessage());
        }
      }
    }
  }

  /** (+) Under D to G the ends of the range leave an empty bytestring empty. */
  @Test
  void anEmptyBytestringByTheEndsOfTheRangeStaysEmpty() {
    for (CostModelTemplate variant : INT_AMOUNT) {
      for (BigInteger amount : List.of(LONG_MAX, LONG_MIN, BigInteger.ZERO)) {
        for (UplcAst.BuiltinFunction f : builtins()) {
          assertArrayEquals(
              new byte[0],
              apply(f, new byte[0], amount, variant),
              variant + " " + f + " by " + amount);
        }
      }
    }
  }

  /** (+) Under A to C the amount is an unbounded integer: an empty bytestring stays empty. */
  @Test
  void anEmptyBytestringByAnyAmountStaysEmptyUnderAnIntegerAmount() {
    for (CostModelTemplate variant : INTEGER_AMOUNT) {
      for (BigInteger amount : OUTSIDE) {
        for (UplcAst.BuiltinFunction f : builtins()) {
          assertArrayEquals(
              new byte[0],
              apply(f, new byte[0], amount, variant),
              variant + " " + f + " by " + amount);
        }
      }
    }
  }

  /** The machine fails a V2 (D) or V3 (E) script shifting or rotating #"" by 2^63. */
  @Test
  void theMachineFailsUnderDAndE() {
    for (var lv :
        List.of(
            new LanguageVariant(PlutusLanguage.PLUTUS_V2, CostModelTemplate.VARIANT_D),
            new LanguageVariant(PlutusLanguage.PLUTUS_V3, CostModelTemplate.VARIANT_E))) {
      for (String name : List.of("shiftByteString", "rotateByteString")) {
        assertThrows(
            CekMachine.CekException.class,
            () ->
                evaluate(program(name, LONG_MAX.add(BigInteger.ONE)), lv.language(), lv.variant()),
            lv + " " + name);
      }
    }
  }

  /** (+) Under C (V3 before protocol version 11) the same script evaluates to #"". */
  @Test
  void theMachineEvaluatesUnderC() {
    for (String name : List.of("shiftByteString", "rotateByteString")) {
      CekMachine.EvalResult r =
          evaluate(
              program(name, LONG_MAX.add(BigInteger.ONE)),
              PlutusLanguage.PLUTUS_V3,
              CostModelTemplate.VARIANT_C);
      assertTrue(
          r.value() instanceof CekMachine.CekValue.Con(UplcAst.Const.ByteStringValue(var b))
              && b.length == 0,
          name + ": " + r.value());
    }
  }

  // ── helpers ─────────────────────────────────────────────────────────────

  record LanguageVariant(PlutusLanguage language, CostModelTemplate variant) {}

  private static List<UplcAst.BuiltinFunction> builtins() {
    return List.of(
        UplcAst.BuiltinFunction.SHIFT_BYTE_STRING, UplcAst.BuiltinFunction.ROTATE_BYTE_STRING);
  }

  private static byte[] apply(
      UplcAst.BuiltinFunction f, byte[] bytes, BigInteger amount, CostModelTemplate variant) {
    UplcAst.Const r =
        Builtins.evaluateBuiltin(
            f,
            List.of(
                new UplcAst.Const.ByteStringValue(bytes), new UplcAst.Const.IntegerValue(amount)),
            variant);
    return ((UplcAst.Const.ByteStringValue) r).bytes();
  }

  private static String program(String builtin, BigInteger amount) {
    return "(program 1.0.0 [(builtin "
        + builtin
        + ") (con bytestring #) (con integer "
        + amount
        + ")])";
  }

  private static CekMachine.EvalResult evaluate(
      String source, PlutusLanguage language, CostModelTemplate variant) {
    UplcAst.Program program = UplcParser.toDeBruijn(UplcParser.parse(source));
    return CekMachine.evaluateWithinBudget(
        program.term(),
        new CostModel(
            CostModel.fromFlatList(language, CostModelFromFlat.flatten(language, variant), variant),
            null,
            variant));
  }
}
