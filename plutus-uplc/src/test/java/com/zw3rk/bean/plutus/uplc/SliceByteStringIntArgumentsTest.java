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
 * X59: {@code sliceByteString} takes its start and its count as {@code Int} under every semantics
 * variant, so an argument outside a signed 64-bit integer fails the evaluation.
 *
 * <p><b>The rule.</b> plutus 1.68.0.0 ({@code 0768946c}, the plutus of cardano-ledger {@code
 * a8202cd7f3}) {@code plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs:1306-1320}: both
 * arms ({@code ensurable} and otherwise) are {@code sliceByteStringD :: Int -> Int -> … ; start n
 * xs = BS.take n (BS.drop start xs)}; the relays' plutus 1.63.0.0 ({@code f92b7d7d}) {@code
 * :1301-1315}, the same. Unlifting an {@code Int} fails outside {@code [minBound, maxBound]}
 * ({@code PlutusCore/Default/Universe.hs:553-574} {@code readKnownAsInteger}, the same at both).
 * Inside the range {@code BS.drop} of a negative start drops nothing and {@code BS.take} of a
 * negative count takes nothing.
 *
 * <p><b>The defect.</b> bean clamped unbounded integers, so {@code sliceByteString 2^64 …} returned
 * a bytestring where plutus fails.
 */
final class SliceByteStringIntArgumentsTest {

  private static final BigInteger LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE);
  private static final BigInteger LONG_MIN = BigInteger.valueOf(Long.MIN_VALUE);
  private static final byte[] BYTES = {0x01, 0x02, 0x03};

  /** A start or a count just outside a signed 64-bit integer fails, under every variant. */
  @Test
  void anArgumentOutsideASigned64BitIntegerFails() {
    for (CostModelTemplate variant : CostModelTemplate.values()) {
      for (BigInteger outside :
          List.of(LONG_MAX.add(BigInteger.ONE), LONG_MIN.subtract(BigInteger.ONE))) {
        CekMachine.CekException start =
            assertThrows(
                CekMachine.CekException.class,
                () -> slice(outside, BigInteger.ONE, variant),
                variant + " start " + outside);
        assertTrue(start.getMessage().contains("64-bit"), start.getMessage());
        CekMachine.CekException count =
            assertThrows(
                CekMachine.CekException.class,
                () -> slice(BigInteger.ZERO, outside, variant),
                variant + " count " + outside);
        assertTrue(count.getMessage().contains("64-bit"), count.getMessage());
      }
      assertThrows(
          CekMachine.CekException.class,
          () -> slice(BigInteger.TWO.pow(64), BigInteger.valueOf(5), variant),
          variant + " start 2^64");
    }
  }

  /** (+) The ends of the range still slice as {@code BS.take n (BS.drop start xs)}. */
  @Test
  void theEndsOfTheRangeStillSlice() {
    for (CostModelTemplate variant : CostModelTemplate.values()) {
      assertArrayEquals(
          new byte[0], slice(LONG_MAX, BigInteger.ONE, variant), variant + " start max");
      assertArrayEquals(BYTES, slice(LONG_MIN, LONG_MAX, variant), variant + " start min");
      assertArrayEquals(
          new byte[] {0x02, 0x03},
          slice(BigInteger.ONE, LONG_MAX, variant),
          variant + " count max");
      assertArrayEquals(
          new byte[0], slice(BigInteger.ZERO, LONG_MIN, variant), variant + " count min");
    }
  }

  /** The machine fails a script that slices from 2^63, in every language's variants. */
  @Test
  void theMachineFailsAScriptSlicingOutsideTheRange() {
    for (var lv : machineVariants()) {
      assertThrows(
          CekMachine.CekException.class,
          () -> evaluate(sliceProgram(LONG_MAX.add(BigInteger.ONE)), lv.language(), lv.variant()),
          lv.toString());
    }
  }

  /** (+) The same script from 2^63 - 1 evaluates to the empty bytestring. */
  @Test
  void theMachineEvaluatesAScriptSlicingAtTheEndOfTheRange() {
    for (var lv : machineVariants()) {
      CekMachine.EvalResult r = evaluate(sliceProgram(LONG_MAX), lv.language(), lv.variant());
      assertTrue(
          r.value() instanceof CekMachine.CekValue.Con(UplcAst.Const.ByteStringValue(var b))
              && b.length == 0,
          lv + ": " + r.value());
    }
  }

  // ── helpers ─────────────────────────────────────────────────────────────

  record LanguageVariant(PlutusLanguage language, CostModelTemplate variant) {}

  /** The variants each language is evaluated under on the live networks (A to E). */
  private static List<LanguageVariant> machineVariants() {
    return List.of(
        new LanguageVariant(PlutusLanguage.PLUTUS_V1, CostModelTemplate.VARIANT_A),
        new LanguageVariant(PlutusLanguage.PLUTUS_V1, CostModelTemplate.VARIANT_B),
        new LanguageVariant(PlutusLanguage.PLUTUS_V2, CostModelTemplate.VARIANT_D),
        new LanguageVariant(PlutusLanguage.PLUTUS_V3, CostModelTemplate.VARIANT_C),
        new LanguageVariant(PlutusLanguage.PLUTUS_V3, CostModelTemplate.VARIANT_E));
  }

  private static byte[] slice(BigInteger start, BigInteger count, CostModelTemplate variant) {
    UplcAst.Const r =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.SLICE_BYTESTRING,
            List.of(
                new UplcAst.Const.IntegerValue(start),
                new UplcAst.Const.IntegerValue(count),
                new UplcAst.Const.ByteStringValue(BYTES)),
            variant);
    return ((UplcAst.Const.ByteStringValue) r).bytes();
  }

  private static String sliceProgram(BigInteger start) {
    return "(program 1.0.0 [(builtin sliceByteString) (con integer "
        + start
        + ") (con integer 1) (con bytestring #010203)])";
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
