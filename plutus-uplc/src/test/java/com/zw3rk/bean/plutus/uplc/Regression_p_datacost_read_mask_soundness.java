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

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * P-DATACOST — the soundness proof for the read-mask.
 *
 * <p>The P-DATACOST fix skips {@link ExMemory#memUsage} for argument indices no cost function
 * reads. That is safe <em>only</em> if the mask is never too narrow, because a skipped index is
 * left at {@code 0}: if some function did read it, the charge would silently change — and a
 * changed charge is a consensus divergence, not an optimisation. This pins the mask directly,
 * across every builtin of every vendored semantics variant.
 */
final class Regression_p_datacost_read_mask_soundness {

  /**
   * For every builtin of every variant, zeroing the sizes the mask excludes must not move the
   * cost — over a sweep chosen to break ties, diagonals and min/max branches.
   */
  @Test
  void maskedSizesNeverChangeAnyBuiltinCost() {
    long[][] sweep = {
      {0, 0, 0, 0, 0, 0},
      {1, 1, 1, 1, 1, 1},
      {1, 2, 3, 4, 5, 6},
      {6, 5, 4, 3, 2, 1},
      {0, 7, 0, 7, 0, 7},
      {7, 0, 7, 0, 7, 0},
      {1000, 3, 1000, 3, 1000, 3},
      {3, 1000, 3, 1000, 3, 1000},
      {1L << 20, 1L << 10, 1L << 20, 1L << 10, 1L << 20, 1L << 10},
      {1L << 10, 1L << 20, 1L << 10, 1L << 20, 1L << 10, 1L << 20},
    };
    List<String> failures = new ArrayList<>();
    int checked = 0;
    for (var template : CostModelFromFlat.CostModelTemplate.values()) {
      BuiltinCostModel model = BuiltinCostModel.load(template.builtinsResource());
      for (UplcAst.BuiltinFunction fn : UplcAst.BuiltinFunction.values()) {
        int mask = model.argMask(fn);
        if (mask < 0) {
          continue; // this variant has no entry for that builtin
        }
        checked++;
        for (long[] full : sweep) {
          long[] masked = full.clone();
          for (int i = 0; i < masked.length; i++) {
            if ((mask & (1 << i)) == 0) {
              masked[i] = 0;
            }
          }
          ExBudget a = model.costFromSizes(fn, full);
          ExBudget b = model.costFromSizes(fn, masked);
          if (!a.equals(b)) {
            failures.add(
                template
                    + "/"
                    + fn
                    + " mask=0b"
                    + Integer.toBinaryString(mask)
                    + " sizes="
                    + java.util.Arrays.toString(full)
                    + " full="
                    + a
                    + " masked="
                    + b);
          }
        }
      }
    }
    assertEquals(List.of(), failures, "a read-mask excluded an argument its cost function reads");
    assertTrue(checked > 400, "expected the sweep to cover every variant's builtins, got " + checked);
  }

  /** The constant-cost {@code Data} builtins the finding names must measure nothing at all. */
  @Test
  void theNamedConstantCostDataBuiltinsAreMaskedToNothing() {
    List<UplcAst.BuiltinFunction> constantCostDataBuiltins =
        List.of(
            UplcAst.BuiltinFunction.UN_CONSTR_DATA,
            UplcAst.BuiltinFunction.UN_MAP_DATA,
            UplcAst.BuiltinFunction.UN_LIST_DATA,
            UplcAst.BuiltinFunction.UN_I_DATA,
            UplcAst.BuiltinFunction.UN_B_DATA,
            UplcAst.BuiltinFunction.MK_PAIR_DATA,
            UplcAst.BuiltinFunction.I_DATA,
            UplcAst.BuiltinFunction.B_DATA,
            UplcAst.BuiltinFunction.MAP_DATA,
            UplcAst.BuiltinFunction.LIST_DATA,
            UplcAst.BuiltinFunction.CONSTR_DATA,
            UplcAst.BuiltinFunction.CHOOSE_DATA);
    for (UplcAst.BuiltinFunction fn : constantCostDataBuiltins) {
      assertEquals(
          0,
          BuiltinCostModel.DEFAULT.argMask(fn),
          fn + " is constant_cost in both dimensions: no argument size may be computed for it");
    }
  }

  /** …and the mask must not be trivially zero for the builtins that really are size-driven. */
  @Test
  void sizeDrivenBuiltinsKeepTheirMask() {
    assertEquals(0b1, BuiltinCostModel.DEFAULT.argMask(UplcAst.BuiltinFunction.SERIALISE_DATA));
    assertEquals(0b11, BuiltinCostModel.DEFAULT.argMask(UplcAst.BuiltinFunction.EQUALS_DATA));
    assertEquals(0b1, BuiltinCostModel.DEFAULT.argMask(UplcAst.BuiltinFunction.LIST_TO_ARRAY));
    assertEquals(0b111, BuiltinCostModel.DEFAULT.argMask(UplcAst.BuiltinFunction.EXP_MOD_INTEGER));
    assertEquals(0b1, BuiltinCostModel.DEFAULT.argMask(UplcAst.BuiltinFunction.UN_VALUE_DATA));
  }

  /** The per-builtin special measures must still run for the arguments their model reads. */
  @Test
  void perBuiltinSizeOverridesStillApply() {
    // integerToByteString arg1 (the width) is NumBytesCostedAsNumWords and its model reads index 1,
    // so the override must survive the mask: numBytesAsWords(64) = 8, memInteger(64) would be 1.
    assertEquals(8L, ExMemory.numBytesAsWords(BigInteger.valueOf(64)), "override precondition");
    assertTrue(
        (BuiltinCostModel.DEFAULT.argMask(UplcAst.BuiltinFunction.INTEGER_TO_BYTE_STRING) & 0b10)
            != 0,
        "integerToByteString must read index 1");
    ExBudget actual =
        BuiltinCostModel.DEFAULT.cost(
            UplcAst.BuiltinFunction.INTEGER_TO_BYTE_STRING,
            List.of(
                new UplcAst.Const.BoolValue(true),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(64)),
                new UplcAst.Const.IntegerValue(BigInteger.valueOf(7))));
    assertEquals(
        BuiltinCostModel.DEFAULT.costFromSizes(
            UplcAst.BuiltinFunction.INTEGER_TO_BYTE_STRING, new long[] {1, 8, 1}),
        actual,
        "the integerToByteString width override must survive the read-mask");

    // unValueData arg0 is DataNodeCount, and its model reads index 0.
    var d = new UplcAst.Const.DataValue(new byte[] {(byte) 0xD8, 0x79, (byte) 0x81, 0x00});
    assertEquals(2L, ExMemory.dataNodeCount(d.cbor()), "override precondition");
    assertEquals(
        BuiltinCostModel.DEFAULT.costFromSizes(
            UplcAst.BuiltinFunction.UN_VALUE_DATA, new long[] {2}),
        BuiltinCostModel.DEFAULT.cost(UplcAst.BuiltinFunction.UN_VALUE_DATA, List.of(d)),
        "the unValueData node-count override must survive the read-mask");
  }
}
