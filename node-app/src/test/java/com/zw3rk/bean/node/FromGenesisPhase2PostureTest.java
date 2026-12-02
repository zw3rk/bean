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

import java.util.HashMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
final class FromGenesisPhase2PostureTest {
  @Test
  void phase2FollowsPostureUnlessExplicitlyOverridden() throws Exception {
    String property = BlockValidator.PHASE2_ENFORCE_PROPERTY;
    String saved = System.getProperty(property);
    try {
      for (boolean enforce : new boolean[] {false, true}) {
        for (String override : new String[] {null, "true", "false"}) {
          if (override == null) {
            System.clearProperty(property);
          } else {
            System.setProperty(property, override);
          }
          var genesis = B4Rig.shelley();
          BlockValidator validator =
              SnapshotBoot.buildFromGenesisValidator(
                  new HashMap<>(), null, genesis.protocolParams(), 0, genesis, enforce);
          assertEquals(
              override == null ? enforce : Boolean.parseBoolean(override),
              validator.phase2Enforce(),
              "posture=" + enforce + ", override=" + override);
          assertFalse(validator.enforcing(), "phase-1 remains monitor-only");
        }
      }
      System.clearProperty(property);
      var genesis = B4Rig.shelley();
      assertEquals(
          true,
          SnapshotBoot.buildFromGenesisValidator(
                  new HashMap<>(), null, genesis.protocolParams(), 0, genesis)
              .phase2Enforce(),
          "default boot posture enforces phase-2");
    } finally {
      if (saved == null) {
        System.clearProperty(property);
      } else {
        System.setProperty(property, saved);
      }
    }
  }
}
