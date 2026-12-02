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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * + / - / regression tests for Decision 2A: Plutus compiled tiers ({@link CompiledProgram} L2 and
 * {@link CompiledRegion} L3) default to enabled with explicit {@code =false} kill-switches.
 */
final class CompiledTierDefaultOnTest {

  @Test
  void compiledTiersDefaultToEnabledWhenPropertiesUnset() {
    String savedIr = System.getProperty(CompiledProgram.ENABLE_PROPERTY);
    String savedRegion = System.getProperty(CompiledRegion.ENABLE_PROPERTY);
    try {
      System.clearProperty(CompiledProgram.ENABLE_PROPERTY);
      System.clearProperty(CompiledRegion.ENABLE_PROPERTY);
      assertTrue(CompiledProgram.enabled(), "plutus.ir must default ON");
      assertTrue(CompiledRegion.enabled(), "plutus.region must default ON");
    } finally {
      restore(CompiledProgram.ENABLE_PROPERTY, savedIr);
      restore(CompiledRegion.ENABLE_PROPERTY, savedRegion);
    }
  }

  @Test
  void explicitFalseKillSwitchesDisableCompiledTiers() {
    String savedIr = System.getProperty(CompiledProgram.ENABLE_PROPERTY);
    String savedRegion = System.getProperty(CompiledRegion.ENABLE_PROPERTY);
    try {
      System.setProperty(CompiledProgram.ENABLE_PROPERTY, "false");
      System.setProperty(CompiledRegion.ENABLE_PROPERTY, "false");
      assertFalse(CompiledProgram.enabled(), "plutus.ir=false must disable L2");
      assertFalse(CompiledRegion.enabled(), "plutus.region=false must disable L3");
    } finally {
      restore(CompiledProgram.ENABLE_PROPERTY, savedIr);
      restore(CompiledRegion.ENABLE_PROPERTY, savedRegion);
    }
  }

  @Test
  void caseInsensitiveFalseStillDisablesAndExplicitTrueKeepsEnabled() {
    String savedIr = System.getProperty(CompiledProgram.ENABLE_PROPERTY);
    String savedRegion = System.getProperty(CompiledRegion.ENABLE_PROPERTY);
    try {
      System.setProperty(CompiledProgram.ENABLE_PROPERTY, "FALSE");
      System.setProperty(CompiledRegion.ENABLE_PROPERTY, "true");
      assertFalse(CompiledProgram.enabled(), "FALSE kill-switch must be case-insensitive");
      assertTrue(CompiledRegion.enabled(), "explicit true keeps L3 enabled");
    } finally {
      restore(CompiledProgram.ENABLE_PROPERTY, savedIr);
      restore(CompiledRegion.ENABLE_PROPERTY, savedRegion);
    }
  }

  private static void restore(String key, String saved) {
    if (saved == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, saved);
    }
  }
}
