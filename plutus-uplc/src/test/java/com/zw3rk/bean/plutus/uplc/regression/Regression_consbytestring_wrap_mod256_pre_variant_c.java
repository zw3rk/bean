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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.plutus.uplc.Builtins;
import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.CostModel;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.ExBudget;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for the from-genesis phase-2 soak's 422 pre-Conway V2-SPEND {@code CONS_BYTESTRING}
 * safe-direction false-rejects (bean reported phase-2 INVALID but the chain accepted the tx with
 * {@code is_valid=true}).
 *
 * <p><b>Root cause.</b> {@code consByteString(i, bs)} prepends a byte derived from integer {@code
 * i} to {@code bs}. Upstream ({@code IntersectMBO/plutus} {@code PlutusCore.Default.Builtins} —
 * {@code toBuiltinMeaning … ConsByteString}) selects the denotation by builtin-semantics variant:
 *
 * <pre>
 *   DefaultFunSemanticsVariantA -> consByteStringMeaning_V1   -- BS.cons . fromIntegral (mod 256)
 *   DefaultFunSemanticsVariantB -> consByteStringMeaning_V1   -- (wrap)
 *   DefaultFunSemanticsVariantC -> consByteStringMeaning_V2   -- Word8 input, must be in [0,255]
 *   DefaultFunSemanticsVariantD -> consByteStringMeaning_V1   -- (wrap)
 *   DefaultFunSemanticsVariantE -> consByteStringMeaning_V2   -- (strict)
 * </pre>
 *
 * So <b>V1/V2 wrap mod 256 at every protocol version</b> (variants A/B/D — see {@code
 * PlutusLedgerApi.V{1,2}.EvaluationContext.toSemVar}: {@code <changPV → A}, {@code <vanRossemPV →
 * B}, {@code otherwise → D}), while <b>V3 is strict</b> (variants C/E). bean enforced the strict
 * [0,255] check unconditionally, so every V1/V2 script passing {@code i > 255} (or {@code i < 0})
 * that the chain accepted under the wrapping denotation was false-rejected. The integer is reduced
 * modulo 256 (Haskell {@code fromIntegral :: Integer -> Word8} = low 8 bits, two's-complement for
 * negatives), so the prepended byte is the Euclidean {@code i mod 256}.
 *
 * <p>The fix threads the semantics variant (already PV-keyed for the cost-model template selection
 * via {@link CostModelTemplate#forLanguageAndProtocol}) into {@code consByteString}'s denotation:
 * wrap mod 256 under the V1-meaning variants (A/B/D), strict [0,255] under the V2-meaning variants
 * (C/E). The variant-less {@link Builtins#evaluateBuiltin(UplcAst.BuiltinFunction, List)} entry —
 * the conformance / default path — stays <b>strict</b> (variant E), so UPLC conformance 999/999 is
 * unchanged.
 */
final class Regression_consbytestring_wrap_mod256_pre_variant_c {

  // The concrete i values are taken from the soak log's failing calls (e.g. "got 1536", "got
  // 19072",
  // "got 2997000") plus the 311 "BigInteger out of int range" cases (i ≥ 2^31). Each wraps to a
  // well-defined byte under mod 256.
  private static final BigInteger I_1536 = BigInteger.valueOf(1536); // 1536 mod 256 = 0
  private static final BigInteger I_19072 = BigInteger.valueOf(19072); // 19072 mod 256 = 128
  private static final BigInteger I_2997000 = BigInteger.valueOf(2_997_000); // mod 256 = 8
  private static final BigInteger I_HUGE =
      BigInteger.TWO.pow(64).add(BigInteger.valueOf(0x42)); // > int range

  @Test
  void wrappingVariantsAcceptOutOfRangeByteWrappedMod256() {
    // V1-meaning variants (A/B/D): i is reduced mod 256, never throws — matching the chain.
    for (CostModelTemplate v :
        List.of(
            CostModelTemplate.VARIANT_A,
            CostModelTemplate.VARIANT_B,
            CostModelTemplate.VARIANT_D)) {
      assertArrayEquals(
          new byte[] {0x00, 0x09}, cons(I_1536, v), () -> v + ": 1536 must wrap to byte 0x00");
      assertArrayEquals(
          new byte[] {(byte) 0x80, 0x09},
          cons(I_19072, v),
          () -> v + ": 19072 must wrap to byte 0x80");
      assertArrayEquals(
          new byte[] {0x08, 0x09},
          cons(I_2997000, v),
          () -> v + ": 2997000 must wrap to byte 0x08");
      // The 311 "BigInteger out of int range" failures: i ≥ 2^31 must NOT throw under wrapping.
      assertArrayEquals(
          new byte[] {0x42, 0x09},
          cons(I_HUGE, v),
          () -> v + ": 2^64+0x42 must wrap to byte 0x42 (no int-range throw)");
    }
  }

  @Test
  void wrappingVariantsHandleNegativeBytesMod256() {
    // fromIntegral :: Integer -> Word8 wraps negatives too: (-1) mod 256 = 255.
    assertArrayEquals(
        new byte[] {(byte) 0xFF, 0x09},
        cons(BigInteger.valueOf(-1), CostModelTemplate.VARIANT_A),
        "-1 must wrap to byte 0xFF under variant A");
  }

  @Test
  void strictVariantsStillRejectOutOfRangeByte() {
    // V2-meaning variants (C/E) keep the strict [0,255] check — unchanged behaviour.
    for (CostModelTemplate v : List.of(CostModelTemplate.VARIANT_C, CostModelTemplate.VARIANT_E)) {
      assertThrows(
          RuntimeException.class,
          () -> cons(I_1536, v),
          () -> v + ": strict variant must reject 1536");
      assertThrows(
          RuntimeException.class,
          () -> cons(I_HUGE, v),
          () -> v + ": strict variant must reject 2^64+0x42");
    }
  }

  @Test
  void inRangeByteIsIdenticalAcrossAllVariants() {
    for (CostModelTemplate v : CostModelTemplate.values()) {
      assertArrayEquals(
          new byte[] {0x42, 0x09},
          cons(BigInteger.valueOf(0x42), v),
          () -> v + ": an in-range byte cons is variant-independent");
    }
  }

  /**
   * End-to-end through the <b>production CEK + cost model</b> (the path {@code Phase2Validator}
   * uses) — a saturated {@code consByteString 1536 #09} program. Under a V2 (PlutusV2) pre-Conway
   * cost model (variant A) the chain accepted it; bean must now too. The default conformance path
   * (variant E) keeps throwing.
   */
  @Test
  void cekProductionPathWrapsUnderV1V2CostModel() {
    String prog =
        "(program 1.0.0 [ [ (builtin consByteString) (con integer 1536) ]"
            + " (con bytestring #09) ])";
    UplcAst.Program program = UplcParser.parse(prog);

    // Variant A (pre-Chang V1/V2): wraps → succeeds with byte 0x00 prepended.
    CekMachine.EvalResult ok =
        CekMachine.evaluateWithinBudget(
            program.term(), costFor(PlutusLanguage.PLUTUS_V2, CostModelTemplate.VARIANT_A));
    UplcAst.Const result = ((CekMachine.CekValue.Con) ok.value()).value();
    assertArrayEquals(
        new byte[] {0x00, 0x09},
        ((UplcAst.Const.ByteStringValue) result).bytes(),
        "the production CEK under a V1/V2 (variant A) cost model must wrap 1536 → 0x00");

    // Variant E (the conformance / default tip): strict — the builtin throws (script fails).
    assertThrows(
        RuntimeException.class,
        () ->
            CekMachine.evaluateWithinBudget(
                program.term(), costFor(PlutusLanguage.PLUTUS_V2, CostModelTemplate.VARIANT_E)),
        "a strict (variant E) cost model must still reject 1536");
  }

  private static byte[] cons(BigInteger i, CostModelTemplate variant) {
    UplcAst.Const r =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.CONS_BYTESTRING,
            List.of(
                new UplcAst.Const.IntegerValue(i),
                new UplcAst.Const.ByteStringValue(new byte[] {0x09})),
            variant);
    return ((UplcAst.Const.ByteStringValue) r).bytes();
  }

  private static CostModel costFor(PlutusLanguage lang, CostModelTemplate template) {
    long[] vec = CostModelFromFlat.flatten(lang, template);
    return new CostModel(
        CostModel.fromFlatList(lang, vec, template),
        new ExBudget(Long.MAX_VALUE, Long.MAX_VALUE),
        template);
  }
}
