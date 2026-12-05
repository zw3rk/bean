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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Wave 1 contradictory-flag pins (P1, P6, P7): each flag pair now has one property per polarity.
 */
final class ContradictoryFlagsWave1Test {

  @AfterEach
  void clearFlags() {
    System.clearProperty(ScriptPurposePlan.ENFORCE_PROPERTY);
    System.clearProperty(ScriptPurposePlan.ENFORCE_UNRAISED_PROPERTY);
    System.clearProperty(LedgerState.FREEZE_DIAG_PROPERTY);
    System.clearProperty(LedgerValidator.PAST_HORIZON_BLOCK_ENFORCE_PROP);
    System.clearProperty("cardano.bean.header.diag");
  }

  @Test
  void killSwitchDefaultsOn() {
    assertTrue(ScriptPurposePlan.killSwitchEnabled(), "raised paths enforce unless opted out");
  }

  @Test
  void killSwitchExplicitFalseOptsOut() {
    System.setProperty(ScriptPurposePlan.ENFORCE_PROPERTY, "false");
    assertFalse(ScriptPurposePlan.killSwitchEnabled());
  }

  @Test
  void unraisedOptInDefaultsOff() {
    assertFalse(
        ScriptPurposePlan.enforcementConfigured(), "un-raised path stays count-only by default");
  }

  @Test
  void unraisedOptInExplicitTrueOptsIn() {
    System.setProperty(ScriptPurposePlan.ENFORCE_UNRAISED_PROPERTY, "true");
    assertTrue(ScriptPurposePlan.enforcementConfigured());
  }

  @Test
  void killSwitchAndUnraisedOptInAreIndependentAxes() {
    System.setProperty(ScriptPurposePlan.ENFORCE_PROPERTY, "true");
    assertFalse(
        ScriptPurposePlan.enforcementConfigured(),
        "raising the kill-switch must not raise the un-raised path (P1)");
    System.clearProperty(ScriptPurposePlan.ENFORCE_PROPERTY);
    System.setProperty(ScriptPurposePlan.ENFORCE_UNRAISED_PROPERTY, "true");
    assertTrue(
        ScriptPurposePlan.killSwitchEnabled(),
        "the un-raised opt-in must not disturb the kill-switch default (P1)");
  }

  @Test
  void freezeDiagHasItsOwnProperty() {
    assertEquals("cardano.bean.ledger.freeze.diag", LedgerState.FREEZE_DIAG_PROPERTY);
  }

  @Test
  void freezeDiagDefaultsOffAndOptsInExplicitly() {
    assertFalse(LedgerState.freezeDiagEnabled());
    System.setProperty(LedgerState.FREEZE_DIAG_PROPERTY, "true");
    assertTrue(LedgerState.freezeDiagEnabled());
  }

  @Test
  void headerDiagNoLongerSpamsTheFreezeLog() {
    System.setProperty("cardano.bean.header.diag", "true");
    assertFalse(
        LedgerState.freezeDiagEnabled(), "header diagnostics must not enable freeze diagnostics");
  }

  @Test
  void pastHorizonBlockEnforceDefaultsOffAndOptsInExplicitly() {
    assertEquals(
        "cardano.bean.pastHorizon.blockEnforce", LedgerValidator.PAST_HORIZON_BLOCK_ENFORCE_PROP);
    assertFalse(LedgerValidator.pastHorizonBlockEnforceEnabled());
    System.setProperty(LedgerValidator.PAST_HORIZON_BLOCK_ENFORCE_PROP, "true");
    assertTrue(LedgerValidator.pastHorizonBlockEnforceEnabled());
  }
}
