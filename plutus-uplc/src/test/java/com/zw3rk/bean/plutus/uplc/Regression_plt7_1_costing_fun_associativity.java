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

import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * PLT7-1: {@code CostingFun} must parenthesize {@code Sat.add}/{@code Sat.mul} the way upstream
 * {@code PlutusCore.Evaluation.Machine.CostingFun.Core} does — saturating addition and
 * multiplication are not associative when signed polynomial coefficients are present, so the
 * grouping changes the charged budget. The four polynomial shapes are evaluated left-to-right and
 * {@code parse} knows {@code const_off_diagonal} and {@code quadratic_in_y_and_z}.
 *
 * <p>(-) cases fail before the fix (right-associated saturation, unknown shape) and pass after; (+)
 * cases hold on both.
 */
final class Regression_plt7_1_costing_fun_associativity {

  private static final long MAX = Long.MAX_VALUE;
  private static final long MIN = -Long.MAX_VALUE;

  private static CostingFun.Model parse(String type, Map<String, Object> arguments) {
    return CostingFun.parse(Map.of("type", type, "arguments", arguments));
  }

  /** (-) quadratic_in_x_and_y: mixed-sign saturation diverges by grouping. */
  @Test
  void quadraticXYLeftAssociates() {
    CostingFun.Model m =
        parse(
            "quadratic_in_x_and_y",
            Map.of(
                "minimum", 0L,
                "c00", 0L,
                "c10", 0L,
                "c01", 0L,
                "c20", 1L,
                "c11", MAX,
                "c02", MIN));
    // Left-to-right: ((((0+0)+0)+1)+MAX)+MIN = 0; right-nested: 0+(0+(0+(1+(MAX+MIN)))) = 1.
    assertEquals(0L, m.fn().cost(new long[] {1L, 1L}));
  }

  /** (-) with_interaction_in_x_and_y: upstream adds c00 last. */
  @Test
  void withInteractionLeftAssociates() {
    CostingFun.Model m =
        parse("with_interaction_in_x_and_y", Map.of("c00", 0L, "c10", 1L, "c01", MAX, "c11", MIN));
    // ((1+MAX)+MIN)+0 = 0; before: 0+(1+(MAX+MIN)) = 1.
    assertEquals(0L, m.fn().cost(new long[] {1L, 1L}));
  }

  /** (-) exp_mod_cost: upstream groups (c11*ee)*mm and ((c12*ee)*mm)*mm. */
  @Test
  void expModCostLeftAssociates() {
    CostingFun.Model m =
        parse(
            "exp_mod_cost",
            Map.of("coefficient00", 1L, "coefficient11", MAX, "coefficient12", MIN));
    // (1+MAX)+MIN = 0 with aa <= mm so no doubling; before: 1+(MAX+MIN) = 1.
    assertEquals(0L, m.fn().cost(new long[] {1L, 1L, 1L}));
  }

  /** (+) quadratic: the reordered grouping agrees on exact arithmetic. */
  @Test
  void quadraticExactArithmeticUnchanged() {
    CostingFun.Model m = parse("quadratic_in_x", Map.of("c0", 5L, "c1", 7L, "c2", 11L));
    // 5 + (11*3*3 + 7*3) = 125 either way.
    assertEquals(125L, m.fn().cost(new long[] {3L}));
  }

  /** (-) const_off_diagonal: unknown shape before the fix. */
  @Test
  void constOffDiagonalParses() {
    CostingFun.Model m =
        parse(
            "const_off_diagonal",
            Map.of(
                "constant",
                42L,
                "model",
                Map.of("type", "linear_in_x", "arguments", Map.of("intercept", 5L, "slope", 7L))));
    assertEquals(0b11, m.argMask());
    // On the diagonal the one-argument model runs: 5 + 7*3 = 26; off it the constant holds.
    assertEquals(26L, m.fn().cost(new long[] {3L, 3L}));
    assertEquals(42L, m.fn().cost(new long[] {3L, 4L}));
  }

  /** (-) quadratic_in_y_and_z: unknown shape before the fix; reads y and z only. */
  @Test
  void quadraticInYAndZParses() {
    CostingFun.Model m =
        parse(
            "quadratic_in_y_and_z",
            Map.of(
                "c00", 1L,
                "c10", 2L,
                "c01", 3L,
                "c20", 4L,
                "c11", 5L,
                "c02", 6L));
    assertEquals(0b110, m.argMask());
    // ((((1+2*2)+3*3)+(4*2)*2)+(5*2)*3)+(6*3)*3 = 114; x is ignored.
    assertEquals(114L, m.fn().cost(new long[] {9L, 2L, 3L}));
  }

  /** (+) quadratic_in_y_and_z honors an explicit minimum floor. */
  @Test
  void quadraticInYAndZMinimumFloor() {
    CostingFun.Model m =
        parse(
            "quadratic_in_y_and_z",
            Map.of(
                "minimum", 200L,
                "c00", 1L,
                "c10", 2L,
                "c01", 3L,
                "c20", 4L,
                "c11", 5L,
                "c02", 6L));
    assertEquals(200L, m.fn().cost(new long[] {9L, 2L, 3L}));
  }

  /** (-) exp_mod_cost penalty uses floor division (Haskell SatInt div) for negative odd cost0. */
  @Test
  void expModCostPenaltyUsesFloorDivisionOnNegativeOddCost0() {
    CostingFun.Model m =
        parse(
            "exp_mod_cost", Map.of("coefficient00", -3L, "coefficient11", 0L, "coefficient12", 0L));
    // aa > mm (2 > 1), cost0 = -3: cost0 + floorDiv(-3, 2) = -3 + (-2) = -5 (truncating / gave -4).
    assertEquals(-5L, m.fn().cost(new long[] {2L, 1L, 1L}));
  }
}
