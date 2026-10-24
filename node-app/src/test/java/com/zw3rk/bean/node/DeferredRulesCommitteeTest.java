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

import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.node.DeferredRules.Posture;
import org.junit.jupiter.api.Test;

/**
 * NDC-4 (committee): the block-path committee rules are counted, not enforced, so the startup
 * self-report names them while either switch is off, under every posture (they have no posture
 * switch), and its closing step is an HE plan step like every other row.
 */
final class DeferredRulesCommitteeTest {

  private static final String ROW = "committee state rules (block path)";

  @Test
  void theCommitteeRowIsReportedWhileTheRulesAreCountOnly() {
    assertTrue(
        DeferredRules.deferred(Posture.UNWIRED).stream().anyMatch(d -> d.rule().equals(ROW)),
        "the committee rules are count-only on blocks by default");
    assertTrue(
        DeferredRules.deferred(new Posture(true, true, true, true)).stream()
            .anyMatch(d -> d.rule().equals(ROW)),
        "they have no posture switch: every other switch armed does not close them");
  }

  @Test
  void theRowNamesTheEnforcementSwitchesAndItsClosingStep() {
    DeferredRules.Deferred row =
        DeferredRules.deferred(Posture.UNWIRED).stream()
            .filter(d -> d.rule().equals(ROW))
            .findFirst()
            .orElseThrow();
    assertTrue(row.reason().contains("COMMITTEE_CERTS"), row.reason());
    assertTrue(row.reason().contains("COMMITTEE_VOTERS"), row.reason());
    assertTrue(row.closedBy().startsWith("HE-"), row.closedBy());
  }

  @Test
  void theRulesAreNotEnforcedByDefault() {
    assertEquals(false, MonitoredRule.COMMITTEE_CERTS.isEnforced());
    assertEquals(false, MonitoredRule.COMMITTEE_VOTERS.isEnforced());
  }
}
