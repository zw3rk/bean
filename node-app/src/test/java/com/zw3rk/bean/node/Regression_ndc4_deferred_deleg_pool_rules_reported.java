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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.DeferredRules.Deferred;
import com.zw3rk.bean.node.DeferredRules.Posture;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * NDC-4: the five DELEG/POOL block-path rules are judged on every followed block but only counted,
 * so the startup self-report lists them as one deferred entry under every posture, until the
 * monitored soak flips them into {@code MonitoredRule.DEFAULT_ENFORCED}.
 */
final class Regression_ndc4_deferred_deleg_pool_rules_reported {

  private static final String RULE =
      "DELEG delegatee/delegator membership, POOL minPoolCost and retire membership (block path)";

  @Test
  void theEntryIsReportedUnderEveryPosture() {
    for (Posture posture :
        List.of(
            Posture.UNWIRED,
            new Posture(true, true, true, true),
            new Posture(true, false, true, false))) {
      List<Deferred> reported = DeferredRules.deferred(posture);
      assertEquals(
          1L, reported.stream().filter(d -> d.rule().equals(RULE)).count(), posture.toString());
    }
  }

  @Test
  void theEntryNamesEachMonitoredRuleAndTheStepThatClosesIt() {
    Deferred entry =
        DeferredRules.CURRENT.stream().filter(d -> d.rule().equals(RULE)).findFirst().orElseThrow();
    for (String rule :
        List.of(
            "DELEG_DELEGATOR_REGISTERED",
            "DELEG_DELEGATEE_POOL",
            "DELEG_DELEGATEE_DREP",
            "POOL_MIN_COST",
            "POOL_RETIRE_REGISTERED")) {
      assertTrue(entry.reason().contains(rule), rule);
    }
    assertTrue(entry.closedBy().startsWith("HE-"), entry.closedBy());
  }
}
