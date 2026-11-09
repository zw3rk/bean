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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.node.DeferredRules.Deferred;
import com.zw3rk.bean.node.DeferredRules.Posture;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * NDC-2 after the SCRIPT_WELL_FORMED graduation (44aaf87ec): the block-path rule is enforced by
 * default, so the honesty banner lists "script well-formedness (block path)" only when the operator
 * set the kill-switch. The row's text must then say that, and not the pre-graduation story ("only
 * counted until a soak; =true rejects"), which told an operator who had switched it off to switch
 * it on with a property that is already the default.
 */
final class Regression_ndc2_deferred_row_names_the_kill_switch {

  private static final String ROW = "script well-formedness (block path)";
  private static final String PROPERTY = MonitoredRule.SCRIPT_WELL_FORMED.property();

  private String saved;

  @BeforeEach
  void save() {
    saved = System.getProperty(PROPERTY);
  }

  @AfterEach
  void restore() {
    if (saved == null) {
      System.clearProperty(PROPERTY);
    } else {
      System.setProperty(PROPERTY, saved);
    }
  }

  private static List<Deferred> rows() {
    return DeferredRules.deferred(Posture.UNWIRED).stream()
        .filter(d -> d.rule().equals(ROW))
        .toList();
  }

  /** (−) The shipped default enforces the rule: nothing deferred to report. */
  @Test
  void theDefaultDoesNotListTheRow() {
    System.clearProperty(PROPERTY);
    assertEquals(List.of(), rows());
  }

  /** (+) With the kill-switch set, the row is listed and names the switch the operator set. */
  @Test
  void theKillSwitchRowNamesTheKillSwitch() {
    System.setProperty(PROPERTY, "false");
    List<Deferred> rows = rows();
    assertEquals(1, rows.size(), "listed under the kill-switch");
    String reason = rows.get(0).reason();
    assertTrue(reason.contains("-D" + PROPERTY + "=false"), reason);
    assertFalse(reason.contains("=true rejects"), reason);
    assertFalse(rows.get(0).closedBy().contains("flip after the soak"), rows.get(0).closedBy());
  }
}
