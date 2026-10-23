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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression PLT5-2: string builtins ({@code appendString}, {@code equalsString}, {@code
 * encodeUtf8}) must be costed by character count under {@code VARIANT_A..VARIANT_C} (upstream
 * {@code ExMemoryUsage Text}) and by {@code TextCostedByByteLength} (plain truncating {@code
 * utf8ByteLength `quot` 4}) only from {@code VARIANT_D} on ({@code
 * PlutusCore/Default/Builtins.hs:1519-1605}).
 *
 * <p>Bean previously measured every string by {@code utf8 / 4} regardless of variant,
 * under-charging ASCII strings ~4x on pre-vanRossem scripts (a Phase-2 consensus split).
 */
class Regression_plt5_2_variant_string_cost {

  private static final UplcAst.Const STR8 = new UplcAst.Const.StringValue("abcdefgh");

  /** Pre-vanRossem variants measure the 8-ASCII-char string as 8, not {@code 8 / 4 = 2}. */
  @Test
  void preVanRossemVariantsUseCharacterCount() {
    assertEquals(
        8L,
        ExMemory.memUsage(STR8, CostModelTemplate.VARIANT_A),
        "VARIANT_A must cost strings by character count");
    assertEquals(
        8L,
        ExMemory.memUsage(STR8, CostModelTemplate.VARIANT_B),
        "VARIANT_B must cost strings by character count");
    assertEquals(
        8L,
        ExMemory.memUsage(STR8, CostModelTemplate.VARIANT_C),
        "VARIANT_C must cost strings by character count");
  }

  /** A multi-byte string separates the two measures: 7 chars, 8 UTF-8 bytes. */
  @Test
  void multibyteStringSeparatesMeasures() {
    UplcAst.Const s = new UplcAst.Const.StringValue("éclair!");
    assertEquals(7L, ExMemory.memUsage(s, CostModelTemplate.VARIANT_B));
    assertEquals(2L, ExMemory.memUsage(s, CostModelTemplate.VARIANT_D));
  }

  /** Post-vanRossem variants keep the byte-length measure (control: unchanged behaviour). */
  @Test
  void vanRossemVariantsKeepByteLengthMeasure() {
    assertEquals(2L, ExMemory.memUsage(STR8, CostModelTemplate.VARIANT_D));
    assertEquals(2L, ExMemory.memUsage(STR8, CostModelTemplate.VARIANT_E));
    assertEquals(2L, ExMemory.memUsage(STR8), "variant-less measure defaults to VARIANT_D");
    // Plain truncating division, pinned by the upstream 1.71 conformance goldens
    // (encodeUtf8("Ola") is costed 0 at variant G): no minimum of 1.
    UplcAst.Const ola = new UplcAst.Const.StringValue("Ola");
    assertEquals(0L, ExMemory.memUsage(ola, CostModelTemplate.VARIANT_D));
    assertEquals(3L, ExMemory.memUsage(ola, CostModelTemplate.VARIANT_B));
  }

  /** The 2-arg cost entry point delegates to {@code VARIANT_D} (control). */
  @Test
  void twoArgCostDelegatesToVariantD() {
    List<UplcAst.Const> args = List.of(STR8, STR8);
    assertEquals(
        BuiltinCostModel.DEFAULT.cost(UplcAst.BuiltinFunction.APPEND_STRING, args),
        BuiltinCostModel.DEFAULT.cost(
            UplcAst.BuiltinFunction.APPEND_STRING, args, CostModelTemplate.VARIANT_D));
  }

  /**
   * End to end through {@link CostModel#addBuiltinCost}: a VARIANT_B model charges more memory than
   * a VARIANT_D model for the same ASCII string application.
   */
  @Test
  void costModelThreadsVariantIntoBuiltinCost() {
    List<UplcAst.Const> args = List.of(STR8, STR8);
    CostModel modelB =
        new CostModel(
            CostModel.fromFlatList(
                PlutusLanguage.PLUTUS_V1,
                CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V1, CostModelTemplate.VARIANT_B),
                CostModelTemplate.VARIANT_B),
            null,
            CostModelTemplate.VARIANT_B);
    CostModel modelD =
        new CostModel(
            CostModel.fromFlatList(
                PlutusLanguage.PLUTUS_V1,
                CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V1, CostModelTemplate.VARIANT_D),
                CostModelTemplate.VARIANT_D),
            null,
            CostModelTemplate.VARIANT_D);
    modelB.addBuiltinCost(UplcAst.BuiltinFunction.APPEND_STRING, args);
    modelD.addBuiltinCost(UplcAst.BuiltinFunction.APPEND_STRING, args);
    assertTrue(
        modelB.total().memory() > modelD.total().memory(),
        () ->
            "VARIANT_B memory "
                + modelB.total().memory()
                + " must exceed VARIANT_D memory "
                + modelD.total().memory());
  }
}
