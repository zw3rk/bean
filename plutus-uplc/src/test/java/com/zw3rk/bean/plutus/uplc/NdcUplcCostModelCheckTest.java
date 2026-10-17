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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The leaf comparison behind the {@code v3-pv10-conformance} cost-model description: (+) a vector
 * that agrees is reported as compared with no differences, and its uncompared tail is named; (-) a
 * differing value, a reference longer than bean's leaves and a malformed input are never reported
 * as agreeing.
 */
final class NdcUplcCostModelCheckTest {

  private static final List<String> NAMES = List.of("a-x", "a-y", "b-x", "c-x");

  /** (+) A prefix that agrees: compared, no difference, the tail is named and not compared. */
  @Test
  void aPrefixThatAgreesNamesTheUncomparedTail() {
    var c = NdcUplcCostModelCheck.compare(NAMES, new long[] {1, 2, 3, 4}, new long[] {1, 2});
    assertEquals(4, c.beanLeaves());
    assertEquals(2, c.referenceValues());
    assertEquals(2, c.compared());
    assertTrue(c.differences().isEmpty());
    assertEquals(List.of("b-x", "c-x"), c.notCompared());
  }

  /** (-) A value that differs is reported with its position and name. */
  @Test
  void aDifferingValueIsReported() {
    var c = NdcUplcCostModelCheck.compare(NAMES, new long[] {1, 2, 3, 4}, new long[] {1, 9, 3});
    assertEquals(1, c.differences().size());
    assertEquals("#2 a-y: bean 2, reference 9", c.differences().get(0));
    assertEquals(List.of("c-x"), c.notCompared());
  }

  /** (-) A reference with more values than bean builds disagrees on the surplus. */
  @Test
  void aLongerReferenceIsNotAgreement() {
    var c =
        NdcUplcCostModelCheck.compare(NAMES, new long[] {1, 2, 3, 4}, new long[] {1, 2, 3, 4, 5});
    assertEquals(1, c.differences().size());
    assertTrue(c.differences().get(0).startsWith("#5 (reference only)"), c.differences().get(0));
    assertEquals(4, c.compared());
    assertTrue(c.notCompared().isEmpty());
  }

  /** (-) Names and values that do not line up are refused, not guessed at. */
  @Test
  void namesAndValuesMustLineUp() {
    assertThrows(
        IllegalArgumentException.class,
        () -> NdcUplcCostModelCheck.compare(NAMES, new long[] {1, 2}, new long[] {1}));
  }

  /** The builtin of a leaf is its text before the first dash; builtins keep their first order. */
  @Test
  void leavesGroupByBuiltin() {
    assertEquals(
        "ripemd_160", NdcUplcCostModelCheck.builtinOfLeaf("ripemd_160-cpu-arguments-slope"));
    assertEquals(
        List.of("a", "b"), NdcUplcCostModelCheck.builtinsOf(List.of("a-x", "a-y", "b-x", "a-z")));
  }

  /** (+)(-) Reachable means available at the language and protocol version; unknown is flagged. */
  @Test
  void reachabilityFollowsTheAvailabilityTable() {
    List<String> names = List.of("dropList", "ripemd_160", "addInteger", "notABuiltin");
    assertEquals(
        List.of("ripemd_160", "addInteger", "?notABuiltin"),
        NdcUplcCostModelCheck.reachable(names, PlutusLanguage.PLUTUS_V3, 10));
    assertEquals(
        List.of("dropList", "ripemd_160", "addInteger", "?notABuiltin"),
        NdcUplcCostModelCheck.reachable(names, PlutusLanguage.PLUTUS_V3, 11));
  }

  /**
   * The real shape: bean builds 350 leaves for PlutusV3 at protocol version 10 and amaru's vector
   * has 297. The 53 leaves past it belong to 14 builtins, none of which a PlutusV3 script can use
   * at protocol version 10, so the gate refuses them there and their cost is unreachable.
   */
  @Test
  void theV3Protocol10TailIsUnreachableThere() {
    PlutusLanguage v3 = PlutusLanguage.PLUTUS_V3;
    CostModelTemplate template = CostModelTemplate.forLanguageAndProtocol(v3, 10);
    assertEquals(CostModelTemplate.VARIANT_C, template);
    long[] flat = CostModelFromFlat.flatten(v3, template);
    assertEquals(350, flat.length);
    var c =
        NdcUplcCostModelCheck.compare(
            CostModelParamOrder.names(v3), flat, Arrays.copyOf(flat, 297));
    assertTrue(c.differences().isEmpty());
    assertEquals(53, c.notCompared().size());
    assertEquals("expModInteger-cpu-arguments-coefficient00", c.notCompared().get(0));
    assertEquals("scaleValue-memory-arguments-slope", c.notCompared().get(52));
    List<String> builtins = NdcUplcCostModelCheck.builtinsOf(c.notCompared());
    assertEquals(14, builtins.size(), String.valueOf(builtins));
    assertEquals(List.of(), NdcUplcCostModelCheck.reachable(builtins, v3, 10));
    // ...while at protocol version 11 every one of them is reachable.
    assertEquals(builtins, NdcUplcCostModelCheck.reachable(builtins, v3, 11));
  }
}
