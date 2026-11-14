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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Regression HC9: upstream's {@code listData}/{@code constrData}/{@code mapData} are plain {@code
 * Data} constructors that share their arguments ({@code Default/Builtins.hs}, plutus
 * d42f3e6897:1506-1527) and are constant-cost, so a script that doubles a {@code Data} value 200
 * times ({@code d' = listData [d, d]}) is budget-legal and runs in O(1) memory per step. Bean
 * encoded every container eagerly, so the encoding doubled per step and the 2 MiB construction cap
 * failed the script at the 21st doubling. With structure-sharing nodes the script succeeds, nothing
 * is encoded, the memory usage saturates exactly as upstream's {@code SatInt} sum does, and every
 * size-charged consumer of the value fails on the budget, never on the heap.
 *
 * <p>(-) fails before HC9 (CekException "listData: encoded Data exceeds"); (+) cases follow.
 */
final class Regression_hc9_data_doubling_is_constant_memory {

  /** Mainnet {@code maxTxExUnits}. */
  private static final ExBudget MAINNET_TX = new ExBudget(10_000_000_000L, 14_000_000L);

  /** {@code doubled(k)}: {@code k} nested {@code d' = listData [d, d]} from {@code iData 1}. */
  private static String doubled(int k) {
    String term = "[(builtin iData) (con integer 1)]";
    for (int i = 0; i < k; i++) {
      term =
          "[(lam d [(builtin listData) [(force (builtin mkCons)) d [(force (builtin mkCons)) d"
              + " [(builtin mkNilData) (con unit ())]]]]) "
              + term
              + "]";
    }
    return term;
  }

  private static UplcAst.Term program(String body) {
    return UplcParser.toDeBruijn(UplcParser.parse("(program 1.1.0 " + body + ")")).term();
  }

  private static CekMachine.EvalResult run(String body) {
    return CekMachine.evaluateWithinBudget(program(body), new CostModel(MAINNET_TX));
  }

  private static UplcAst.Const.DataValue value(CekMachine.EvalResult r) {
    var con = assertInstanceOf(CekMachine.CekValue.Con.class, r.value());
    return assertInstanceOf(UplcAst.Const.DataValue.class, con.value());
  }

  /** (-) 200 doublings are budget-legal and succeed, sharing every level. */
  @Test
  void twoHundredDoublingsSucceedWithinTheMainnetBudget() {
    CekMachine.EvalResult r = run(doubled(200));
    UplcAst.Const.DataValue d = value(r);
    assertTrue(d.isNode());
    assertNull(d.encodedOrNull(), "building must not encode");
    assertTrue(r.budget().cpu() < MAINNET_TX.cpu() / 10, () -> "spent " + r.budget());
    // 4 * 2^200 nodes: the SatInt sum saturates, as upstream's does.
    assertEquals(Long.MAX_VALUE, DataNodes.size(d));
  }

  /** (+) Destructuring the doubled value is O(1) and returns the shared child. */
  @Test
  void destructuringIsConstantCost() {
    String body = "[(force (builtin headList)) [(builtin unListData) " + doubled(200) + "]]";
    UplcAst.Const.DataValue child = value(run(body));
    assertTrue(child.isNode());
    assertNull(child.encodedOrNull());
  }

  /** (+) serialiseData of it is charged by its (saturated) size and fails on the budget. */
  @Test
  void serialisingItExhaustsTheBudget() {
    assertThrows(
        CostModel.BudgetExhausted.class,
        () -> run("[(builtin serialiseData) " + doubled(200) + "]"));
  }

  /** (+) equalsData of two distinct doubled values is charged first and fails on the budget. */
  @Test
  void comparingItExhaustsTheBudget() {
    assertThrows(
        CostModel.BudgetExhausted.class,
        () -> run("[(builtin equalsData) " + doubled(200) + " " + doubled(200) + "]"));
  }

  /**
   * (-) before the 2 MiB cap was removed: where the budget allows it (counting mode), a 6 MiB
   * encoding is produced, as upstream produces it.
   */
  @Test
  void serialisingAboveTheFormerCeilingSucceedsWhenTheBudgetAllows() {
    CekMachine.EvalResult r =
        CekMachine.evaluateWithBudget(
            program("[(builtin serialiseData) " + doubled(21) + "]"), new CostModel());
    var con = assertInstanceOf(CekMachine.CekValue.Con.class, r.value());
    var bs = assertInstanceOf(UplcAst.Const.ByteStringValue.class, con.value());
    // L(0) = 1 (0x01), L(k) = 2 + 2 L(k-1): 3 * 2^21 - 2 bytes.
    assertEquals(3 * (1 << 21) - 2, bs.bytes().length);
  }

  /** (+) A small doubled value still serialises to upstream's canonical bytes. */
  @Test
  void aSmallDoubledValueSerialisesCanonically() {
    CekMachine.EvalResult r = run("[(builtin serialiseData) " + doubled(2) + "]");
    var con = assertInstanceOf(CekMachine.CekValue.Con.class, r.value());
    var bs = assertInstanceOf(UplcAst.Const.ByteStringValue.class, con.value());
    // [[1,1],[1,1]] as Plutus encodes it: indefinite non-empty lists.
    assertEquals("9f9f0101ff9f0101ffff", java.util.HexFormat.of().formatHex(bs.bytes()));
  }
}
