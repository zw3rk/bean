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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * P-DATACOST — a builtin whose cost function never reads an argument's size must not compute that
 * size.
 *
 * <p><b>Reference.</b> Upstream's {@code memoryUsage} yields a <em>lazy</em> {@code CostRose} and
 * {@code runOneArgumentModel (ModelOneArgumentConstantCost c) = lazy $ \_ -> CostLast c}
 * ({@code PlutusCore/Evaluation/Machine/CostingFun/Core.hs} @ {@code 252301c}) — the size thunk is
 * discarded unforced, so a {@code constant_cost} builtin does <em>zero</em> size work. bean's
 * {@code BuiltinCostModel.argSizes} instead computed {@link ExMemory#memUsage} for <em>every</em>
 * argument unconditionally, and for a {@code Data} argument that measure is an O(bytes × depth)
 * re-decoding tree walk ({@link ExMemory#dataSize}). {@code unConstrData}, {@code unMapData},
 * {@code unListData}, {@code unIData}, {@code unBData}, {@code mkPairData}, {@code iData},
 * {@code bData}, {@code mapData}, {@code listData}, {@code constrData} and {@code chooseData} are
 * all {@code constant_cost} in both dimensions, so that walk was pure unbudgeted work: charged
 * nothing, performed on every call, on attacker-controlled input, on the mempool and follow paths.
 *
 * <p><b>This is a change to <em>when</em> the walk happens, never to the cost charged.</b> A size
 * that no cost function reads cannot influence the budget, so every charge stays byte-identical;
 * {@link Regression_p_datacost_read_mask_soundness} proves that over every builtin of every
 * vendored semantics variant.
 */
final class Regression_p_datacost_constant_cost_size_walk {

  /** An {@code n}-deep single-field Constr-0 Data: {@code (D8 79 81)^n} then integer 0. */
  private static byte[] deepConstrData(int n) {
    byte[] b = new byte[3 * n + 1];
    for (int i = 0; i < n; i++) {
      b[3 * i] = (byte) 0xD8;
      b[3 * i + 1] = (byte) 0x79; // tag 121 = Constr 0
      b[3 * i + 2] = (byte) 0x81; // array of 1 field
    }
    b[3 * n] = 0x00; // innermost field: integer 0
    return b;
  }

  /** Past {@code MAX_DATA_DEPTH}: any structural walk of this value fails closed. */
  private static final int OVER_CAP = BuiltinCbor.MAX_DATA_DEPTH + 1;

  private static UplcAst.Const.DataValue tinyData() {
    // Constr 0 [I 0]
    return new UplcAst.Const.DataValue(new byte[] {(byte) 0xD8, 0x79, (byte) 0x81, 0x00});
  }

  /**
   * The red case. {@code mkPairData} is {@code constant_cost} in both dimensions and its denotation
   * never decodes its arguments — it just pairs them. Upstream therefore never measures them and
   * the application succeeds whatever the arguments' shape. Before the fix bean measured both
   * arguments through {@link ExMemory#dataSize}, whose depth backstop turned a cost computation
   * into an evaluation failure — direct proof that the walk ran at all, since a value this deep
   * cannot be measured without walking it.
   *
   * <p>Runs on {@link DeepStack} so that the explicit depth cap, not the host {@code -Xss}, is what
   * the pre-fix walk hits.
   */
  @Test
  @Timeout(180)
  void constantCostBuiltinDoesNotMeasureItsDataArguments() {
    var deep = new UplcAst.Const.DataValue(deepConstrData(OVER_CAP));
    ExBudget budget =
        assertDoesNotThrow(
            () ->
                DeepStack.run(
                    "p-datacost-mkpairdata",
                    () ->
                        BuiltinCostModel.DEFAULT.cost(
                            UplcAst.BuiltinFunction.MK_PAIR_DATA, List.of(deep, deep))),
            "a constant-cost builtin must not measure (and so must not walk) its Data arguments");
    assertEquals(
        BuiltinCostModel.DEFAULT.cost(
            UplcAst.BuiltinFunction.MK_PAIR_DATA, List.of(tinyData(), tinyData())),
        budget,
        "mkPairData is constant_cost: the charge cannot depend on its arguments");
  }

  /** The same property for the single-argument {@code un*Data} family named in the finding. */
  @Test
  @Timeout(180)
  void unConstrDataDoesNotMeasureItsArgument() {
    var deep = new UplcAst.Const.DataValue(deepConstrData(OVER_CAP));
    ExBudget budget =
        assertDoesNotThrow(
            () ->
                DeepStack.run(
                    "p-datacost-unconstrdata",
                    () ->
                        BuiltinCostModel.DEFAULT.cost(
                            UplcAst.BuiltinFunction.UN_CONSTR_DATA, List.of(deep))),
            "unConstrData is constant_cost: costing it must not walk the Data");
    assertEquals(
        BuiltinCostModel.DEFAULT.cost(UplcAst.BuiltinFunction.UN_CONSTR_DATA, List.of(tinyData())),
        budget,
        "unConstrData is constant_cost: the charge cannot depend on its argument");
  }

  /**
   * A builtin whose cost function <em>does</em> read a {@code Data} size must still measure it — the
   * walk is legitimate there because it is paid for. A mask that wrongly dropped index 0 would show
   * up here as a size-independent charge.
   */
  @Test
  void sizeReadingDataBuiltinsStillMeasureAndCharge() {
    var d = tinyData(); // Constr 0 [I 0] -> dataSize = 4 (constr node) + 4 + memInteger(0)=1 -> 9
    assertEquals(9L, ExMemory.memUsage(d), "measure precondition");

    // Constr 0 [I 0, I 1] -> strictly larger.
    var bigger = new UplcAst.Const.DataValue(new byte[] {(byte) 0xD8, 0x79, (byte) 0x82, 0x00, 0x01});
    assertTrue(ExMemory.memUsage(bigger) > ExMemory.memUsage(d), "measure precondition");

    assertTrue(
        BuiltinCostModel.DEFAULT.cost(UplcAst.BuiltinFunction.SERIALISE_DATA, List.of(bigger)).cpu()
            > BuiltinCostModel.DEFAULT
                .cost(UplcAst.BuiltinFunction.SERIALISE_DATA, List.of(d))
                .cpu(),
        "serialiseData (linear_in_x) must still be charged by its Data size");
    assertTrue(
        BuiltinCostModel.DEFAULT
                .cost(UplcAst.BuiltinFunction.EQUALS_DATA, List.of(bigger, bigger))
                .cpu()
            > BuiltinCostModel.DEFAULT
                .cost(UplcAst.BuiltinFunction.EQUALS_DATA, List.of(d, d))
                .cpu(),
        "equalsData (min_size) must still be charged by its Data sizes");
  }
}
