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

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * P-LISTMEM — a characterization guard, <b>not</b> a fix: bean's list/array measure is already the
 * one upstream uses.
 *
 * <p>The 2026-09-21 adversarial review filed P-LISTMEM (Medium, PLAUSIBLE) claiming that
 * {@code ExMemory.memUsage} measures a list as {@code elems.size()} whereas "upstream's
 * {@code ExMemoryUsage [a]} sums element usages ({@code ListCostedByLength} exists precisely
 * because the default is not the length)", and proposed a per-builtin size override for
 * {@code listToArray}. That is wrong at bean's pin. The actual instance
 * ({@code PlutusCore/Evaluation/Machine/ExMemoryUsage.hs} @ {@code 252301c}) is:
 *
 * <pre>
 *   instance ExMemoryUsage [a] where
 *     memoryUsage = go
 *       where
 *         go xs = case dropN @100 xs of
 *           Just rest -&gt; CostRose 100 [go rest]
 *           Nothing   -&gt; singletonRose (fromIntegral (length xs))
 * </pre>
 *
 * <p>Note the head: {@code instance ExMemoryUsage [a]}, with <b>no</b> {@code ExMemoryUsage a}
 * constraint — the measure cannot even look at an element. It walks the spine in batches of 100
 * ({@code 100} per full batch plus the length of the remainder), which flattens to exactly
 * {@code length xs}. There is no {@code ListCostedByLength} at this pin at all. The sibling
 * instance is likewise a length:
 *
 * <pre>
 *   instance ExMemoryUsage (Vector a) where
 *     memoryUsage l = singletonRose . fromIntegral $ Vector.length l
 * </pre>
 *
 * <p>So {@code elems.size()} for both {@code ProtoList} and {@code ProtoArray} is correct, and
 * applying the review's proposed override would have changed {@code listToArray}'s charge — a
 * consensus divergence. The corpus cannot catch that on its own: its only two {@code listToArray}
 * cases use nine single-word integers, where the sum and the length coincide (both 9). This test
 * uses multi-word elements, where they do not.
 */
final class Regression_p_listmem_list_measure_is_length_not_sum {

  /** A 3-element list of integers of 1, 2 and 4 words: sum = 7, length = 3. */
  private static UplcAst.Const.ProtoList multiWordList() {
    return new UplcAst.Const.ProtoList(
        UplcAst.Type.INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.ONE), // memInteger = 1
            new UplcAst.Const.IntegerValue(BigInteger.ONE.shiftLeft(100)), // = 2
            new UplcAst.Const.IntegerValue(BigInteger.ONE.shiftLeft(200)))); // = 4
  }

  @Test
  void listMeasureIsTheElementCountNotTheSumOfElementUsages() {
    var l = multiWordList();
    assertEquals(1L, ExMemory.memUsage(l.elements().get(0)), "element measure precondition");
    assertEquals(2L, ExMemory.memUsage(l.elements().get(1)), "element measure precondition");
    assertEquals(4L, ExMemory.memUsage(l.elements().get(2)), "element measure precondition");
    assertEquals(
        3L,
        ExMemory.memUsage(l),
        "upstream's `instance ExMemoryUsage [a]` has no element constraint: it is the LENGTH (3),"
            + " not the sum of element usages (7)");
  }

  @Test
  void arrayMeasureIsAlsoTheElementCount() {
    var a = new UplcAst.Const.ProtoArray(multiWordList().elements());
    assertEquals(
        3L,
        ExMemory.memUsage(a),
        "upstream's `instance ExMemoryUsage (Vector a)` is Vector.length");
  }

  /**
   * The spine is walked in batches of 100 upstream ({@code CostRose 100 [go rest]} then the
   * remainder's length), which flattens to the plain length for any size — including across a
   * batch boundary, where a naive reading of the batching could go wrong.
   */
  @Test
  void theBatchedSpineWalkFlattensToThePlainLengthAcrossBatchBoundaries() {
    for (int n : new int[] {0, 1, 99, 100, 101, 199, 200, 201, 250}) {
      List<UplcAst.Const> elems = new ArrayList<>(n);
      for (int i = 0; i < n; i++) {
        // 4-word elements throughout, so a summing measure would report 4n, not n.
        elems.add(new UplcAst.Const.IntegerValue(BigInteger.ONE.shiftLeft(200)));
      }
      final int size = n;
      assertEquals(
          (long) n,
          ExMemory.memUsage(new UplcAst.Const.ProtoList(UplcAst.Type.INTEGER, elems)),
          () -> "a " + size + "-element list must measure " + size);
    }
  }

  /**
   * And the charge that actually depends on it: {@code listToArray} is {@code linear_in_x} in both
   * dimensions, so this is the one place the measure is observable on-chain.
   */
  @Test
  void listToArrayIsChargedByTheLengthNotTheSum() {
    var l = multiWordList(); // length 3, element-usage sum 7
    assertEquals(
        BuiltinCostModel.DEFAULT.costFromSizes(
            UplcAst.BuiltinFunction.LIST_TO_ARRAY, new long[] {3}),
        BuiltinCostModel.DEFAULT.cost(UplcAst.BuiltinFunction.LIST_TO_ARRAY, List.of(l)),
        "listToArray must be charged for x=3 (the length), not x=7 (the sum)");
  }
}
