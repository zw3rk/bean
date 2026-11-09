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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.node.DeferredRules.Deferred;
import com.zw3rk.bean.node.DeferredRules.Posture;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * NDC-2: the block-path half of script well-formedness ({@link MonitoredRule#SCRIPT_WELL_FORMED})
 * was count-only until the monitored soak showed zero divergences; 44aaf87ec flipped it into
 * {@code DEFAULT_ENFORCED}. The startup banner must list it exactly while it is count-only: under
 * the explicit kill-switch {@code =false}, and no longer by default.
 */
final class Regression_ndc2_deferred_rules_lists_script_well_formedness {

  private static final String ROW = "script well-formedness (block path)";

  private static List<String> names() {
    return DeferredRules.deferred(Posture.UNWIRED).stream().map(Deferred::rule).toList();
  }

  @Test
  void theRowIsNotListedByDefaultSinceTheFlip() {
    String saved = System.getProperty(MonitoredRule.SCRIPT_WELL_FORMED.property());
    try {
      System.clearProperty(MonitoredRule.SCRIPT_WELL_FORMED.property());
      assertTrue(MonitoredRule.SCRIPT_WELL_FORMED.isEnforced(), "enforced by default (44aaf87ec)");
      assertFalse(names().contains(ROW), "enforced by default: not deferred: " + names());
    } finally {
      restore(saved);
    }
  }

  @Test
  void theRowDropsOutWhenTheRuleIsEnforced() {
    String saved = System.getProperty(MonitoredRule.SCRIPT_WELL_FORMED.property());
    try {
      System.setProperty(MonitoredRule.SCRIPT_WELL_FORMED.property(), "true");
      assertFalse(names().contains(ROW), "enforced: no longer deferred: " + names());
      System.setProperty(MonitoredRule.SCRIPT_WELL_FORMED.property(), "false");
      assertTrue(names().contains(ROW), "explicitly off: still deferred: " + names());
    } finally {
      restore(saved);
    }
  }

  private static void restore(String saved) {
    if (saved == null) {
      System.clearProperty(MonitoredRule.SCRIPT_WELL_FORMED.property());
    } else {
      System.setProperty(MonitoredRule.SCRIPT_WELL_FORMED.property(), saved);
    }
  }
}
