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

import org.junit.jupiter.api.Test;

/**
 * The startup deferred-validation self-report is honest about what bean does not enforce (HE-B5).
 */
final class DeferredRulesTest {

  @Test
  void everyDeferredRuleNamesItsReasonAndClosingStep() {
    assertFalse(DeferredRules.CURRENT.isEmpty(), "there are known deferred rules to report");
    for (DeferredRules.Deferred d : DeferredRules.CURRENT) {
      assertFalse(d.rule().isBlank(), "rule named");
      assertFalse(d.reason().isBlank(), "reason given");
      assertTrue(d.closedBy().startsWith("HE-"), "names the plan step that closes it: " + d.rule());
    }
  }

  @Test
  void theIsValidBlockPathGapIsClosedNotDeferred() {
    // HE-C6 flip (2026-06-27): phase-2 block-path enforce is now default-on under the enforce
    // posture (HE-C5 discharged — from-genesis is_valid byte-exact across all eras), so the
    // is_valid trust point is no longer a deferred rule. The honest self-report must NOT list it.
    String banner = DeferredRules.banner();
    assertTrue(banner.contains("deferred validation"), banner);
    assertFalse(
        DeferredRules.CURRENT.stream().anyMatch(d -> d.rule().contains("phase-2 is_valid")),
        "the phase-2 is_valid block-path gap is closed (HE-C6 flipped) — must not be deferred");
  }

  @Test
  void theScriptDataHashGapIsClosedNotDeferred() {
    // WS65 (2026-10-01, owner decision): L-SDH's scriptIntegrity.blockEnforce is now default-on
    // (a kill-switch, not an opt-in), so the honest self-report must NOT list it as deferred.
    assertFalse(
        DeferredRules.CURRENT.stream().anyMatch(d -> d.rule().contains("script_data_hash")),
        "the script_data_hash block-path gap is closed (WS65 flip) — must not be deferred");
  }
}
