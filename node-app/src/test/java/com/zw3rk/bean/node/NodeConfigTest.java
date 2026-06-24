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

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/** {@link NodeConfig} CLI parsing — the producer spin-to-boundary flags (#71). */
final class NodeConfigTest {

  @Test
  void spinToBoundaryDefaultsOffWithA15msPreBoundary() {
    NodeConfig c = NodeConfig.parse(new String[] {"--network", "preview"});
    assertFalse(c.forgeSpinToBoundary(), "spin-to-boundary is off unless asked");
    assertEquals(
        15, c.forgeSpinPreBoundaryMillis(), "default pre-boundary clears the ~12ms sleep jitter");
  }

  @Test
  void parsesTheSpinFlags() {
    NodeConfig c =
        NodeConfig.parse(
            new String[] {"--forge-spin-to-boundary", "--forge-spin-pre-boundary-ms", "20"});
    assertTrue(c.forgeSpinToBoundary(), "--forge-spin-to-boundary enables it");
    assertEquals(
        20, c.forgeSpinPreBoundaryMillis(), "--forge-spin-pre-boundary-ms sets the window");
  }

  @Test
  void spinPreBoundaryIsIndependentOfTheEnableFlag() {
    // Tuning the window without enabling is harmless (it only takes effect when spin is on).
    NodeConfig c = NodeConfig.parse(new String[] {"--forge-spin-pre-boundary-ms", "8"});
    assertFalse(c.forgeSpinToBoundary());
    assertEquals(8, c.forgeSpinPreBoundaryMillis());
  }

  @Test
  void historyRetentionAndChunkDefaultToNull() {
    NodeConfig c = NodeConfig.parse(new String[] {});
    assertEquals(null, c.historyRetention(), "omitted ⇒ archival (null)");
    assertEquals(null, c.immutableChunk(), "omitted ⇒ default chunk (null)");
  }

  @Test
  void parsesHistoryRetentionAndChunkFlags() {
    NodeConfig c =
        NodeConfig.parse(new String[] {"--history-retention", "14d", "--immutable-chunk", "256MB"});
    assertEquals("14d", c.historyRetention());
    assertEquals("256MB", c.immutableChunk());
  }

  @Test
  void lsmUtxoDefaultsOnWithHeapOptOut() {
    assertTrue(
        NodeConfig.parse(new String[] {}).lsmUtxo(), "off-heap LSM is the default (soak passed)");
    assertFalse(
        NodeConfig.parse(new String[] {"--heap-utxo"}).lsmUtxo(),
        "--heap-utxo opts back to the overlay");
    assertTrue(
        NodeConfig.parse(new String[] {"--lsm-utxo"}).lsmUtxo(),
        "--lsm-utxo still accepted (default)");
  }

  @Test
  void enforceIsNowDefaultOn() {
    // HE-A5 + HE-B6 flip: header + phase-1 enforce is the default (was OFF). Assumes the kill-switch
    // env var is unset, as in CI — skip rather than mis-assert if an operator has it set locally.
    Assumptions.assumeTrue(
        System.getenv("BEAN_ENFORCE_VALIDATION") == null,
        "BEAN_ENFORCE_VALIDATION is set in this environment; skipping the default-on assertion");
    NodeConfig c = NodeConfig.parse(new String[] {"--network", "preview"});
    assertTrue(c.enforceValidation(), "header + phase-1 enforce is default-on after the flip");
  }

  @Test
  void monitorFlagIsTheKillSwitch() {
    // --monitor (and its alias) reverts a default-on node to monitor mode — the always-available
    // kill-switch the runbook (HE-A5/HE-E3) requires.
    assertFalse(
        NodeConfig.parse(new String[] {"--monitor"}).enforceValidation(),
        "--monitor reverts to monitor mode");
    assertFalse(
        NodeConfig.parse(new String[] {"--no-enforce-validation"}).enforceValidation(),
        "--no-enforce-validation is the alias kill-switch");
  }

  @Test
  void explicitEnforceFlagStillForcesOn() {
    assertTrue(
        NodeConfig.parse(new String[] {"--enforce-validation"}).enforceValidation(),
        "--enforce-validation still forces enforce on (redundant but explicit)");
  }

  @Test
  void isEnvFalseRecognisesTheKillSwitchValues() {
    assertTrue(NodeConfig.isEnvFalse("0"));
    assertTrue(NodeConfig.isEnvFalse("false"));
    assertTrue(NodeConfig.isEnvFalse("FALSE"));
    assertTrue(NodeConfig.isEnvFalse("no"));
    assertFalse(NodeConfig.isEnvFalse("1"));
    assertFalse(NodeConfig.isEnvFalse("true"));
    assertFalse(NodeConfig.isEnvFalse(null));
  }
}
