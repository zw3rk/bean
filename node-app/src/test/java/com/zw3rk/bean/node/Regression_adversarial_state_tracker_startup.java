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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** Producer startup must not silently run full validation without its mutable parent state. */
final class Regression_adversarial_state_tracker_startup {

  @Test
  void fullValidationProducerFailsExplicitlyWhenARequiredTrackerIsUnavailable() {
    IllegalStateException unavailable =
        assertThrows(
            IllegalStateException.class,
            () ->
                FullNodeMain.requireProducerValidationStateSource(
                    true, true, false, "certificate/reward ledger state"));

    assertTrue(unavailable.getMessage().contains("certificate/reward ledger state"));
  }

  @Test
  void followOnlyMonitorAndRelaxedProducerRemainLiveWithoutTrackers() {
    assertDoesNotThrow(
        () ->
            FullNodeMain.requireProducerValidationStateSource(
                false, true, false, "governance state"));
    assertDoesNotThrow(
        () ->
            FullNodeMain.requireProducerValidationStateSource(
                true, false, false, "governance state"));
  }

  @Test
  void availableTrackerPreservesFullValidationProducerLivenessAndRealWiringOrder()
      throws IOException {
    assertDoesNotThrow(
        () ->
            FullNodeMain.requireProducerValidationStateSource(
                true, true, true, "governance state"));

    String source =
        Files.readString(Path.of("src/main/java/com/zw3rk/bean/node/FullNodeMain.java"));
    int ledgerConstruction = source.indexOf("LedgerStateTracker ledgerStateTracker =");
    int ledgerGuard = source.indexOf("\"certificate/reward ledger state\"", ledgerConstruction);
    int ledgerSource = source.indexOf("mempool.setCertStateSource(", ledgerGuard);
    int ledgerArm = source.indexOf("mempool.requireCertState()", ledgerSource);
    assertTrue(
        ledgerConstruction >= 0
            && ledgerGuard > ledgerConstruction
            && ledgerSource > ledgerGuard
            && ledgerArm > ledgerSource,
        "construct, require availability, wire source, then arm certificate validation");

    // buildGovernance (GOD-2 carve) constructs the tracker in a helper; run() receives it here.
    // Anchor on that availability point in run() — the invariant is unchanged: available BEFORE the
    // guard BEFORE the source BEFORE the arm.
    int govConstruction =
        source.indexOf("GovernanceTracker governanceTracker = govWiring.governanceTracker();");
    int govGuard = source.indexOf("\"governance state\"", govConstruction);
    int govSource = source.indexOf("mempool.setGovStateSource(", govGuard);
    int govArm = source.indexOf("mempool.requireGovState()", govSource);
    assertTrue(
        govConstruction >= 0
            && govGuard > govConstruction
            && govSource > govGuard
            && govArm > govSource,
        "construct, require availability, wire source, then arm governance validation");
  }
}
