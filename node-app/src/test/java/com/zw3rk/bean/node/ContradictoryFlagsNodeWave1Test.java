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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Wave 1 contradictory-flag pins (P2–P5) for the node block-sink and validator switches. */
final class ContradictoryFlagsNodeWave1Test {

  @AfterEach
  void clearFlags() {
    System.clearProperty("cardano.bean.leios.cert.enforce");
    System.clearProperty("cardano.bean.leios.cert.structural.enforce");
    System.clearProperty(FoldSinkStage.EB_ENFORCE_PROPERTY);
  }

  @Test
  void certEnforceDefaultsOnAndOptsOutExplicitly() {
    assertTrue(EbFoldingBlockSink.liveCertEnforce(), "cert verdicts enforce unless opted out");
    System.setProperty("cardano.bean.leios.cert.enforce", "false");
    assertFalse(EbFoldingBlockSink.liveCertEnforce());
  }

  @Test
  void freshSinkDefaultsToCertEnforce() {
    assertTrue(new EbFoldingBlockSink(null, null).certEnforce());
  }

  @Test
  void structuralEnforceDefaultsOnAndOptsOutExplicitly() {
    assertTrue(EbFoldingBlockSink.liveStructuralEnforce());
    System.setProperty("cardano.bean.leios.cert.structural.enforce", "false");
    assertFalse(EbFoldingBlockSink.liveStructuralEnforce());
  }

  @Test
  void freshSinkDefaultsToStructuralEnforce() {
    assertTrue(new EbFoldingBlockSink(null, null).certStructuralEnforce());
  }

  @Test
  void sinkPosturePinsBothArmsWithoutGlobalState() {
    EbFoldingBlockSink sink = new EbFoldingBlockSink(null, null);
    sink.setCertEnforce(false);
    sink.setCertStructuralEnforce(false);
    assertFalse(sink.certEnforce());
    assertFalse(sink.certStructuralEnforce());
    sink.setCertEnforce(true);
    sink.setCertStructuralEnforce(true);
    assertTrue(sink.certEnforce());
    assertTrue(sink.certStructuralEnforce());
  }

  @Test
  void ebEnforceDefaultsOffAndOptsInExplicitly() {
    assertEquals("cardano.bean.leios.eb.enforce", FoldSinkStage.EB_ENFORCE_PROPERTY);
    assertFalse(FoldSinkStage.ebEnforceEnabled(), "Gate B stays monitor unless opted in");
    System.setProperty(FoldSinkStage.EB_ENFORCE_PROPERTY, "true");
    assertTrue(FoldSinkStage.ebEnforceEnabled());
  }

  @Test
  void phase2EnforcePropertyHasASingleName() {
    assertEquals("cardano.bean.phase2.enforce", BlockValidator.PHASE2_ENFORCE_PROPERTY);
  }
}
