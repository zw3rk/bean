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
 * ZD156: a malformed {@code -Dcardano.bean.phase2.enforce} value used to parse as {@code false}
 * (kill-switch) while the enforce posture stayed on. Only an explicit {@code false} disables; any
 * other non-boolean value falls back to the posture.
 */
final class Regression_zd156_phase2_enforce_malformed_override {

  @Test
  void aMalformedOverrideUnderEnforceKeepsPhase2Enforcing() {
    for (String bad : new String[] {"flase", "0", "no", "", "off", "fals"}) {
      assertTrue(
          EnforcementPosture.resolvePhase2Enforce(true, bad),
          "malformed override '" + bad + "' must not act as the kill-switch");
    }
  }

  @Test
  void aMalformedOverrideUnderMonitorStaysMonitor() {
    assertFalse(EnforcementPosture.resolvePhase2Enforce(false, "yes"));
  }

  @Test
  void explicitValuesStillOverrideWithCaseAndWhitespaceTolerated() {
    assertFalse(EnforcementPosture.resolvePhase2Enforce(true, "false"));
    assertFalse(EnforcementPosture.resolvePhase2Enforce(true, " FALSE "));
    assertTrue(EnforcementPosture.resolvePhase2Enforce(false, "true"));
    assertTrue(EnforcementPosture.resolvePhase2Enforce(false, " True "));
  }
}
