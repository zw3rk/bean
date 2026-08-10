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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** Pins the H-05 production construction sites rather than only hand-built validators. */
final class Regression_adversarial_h05_governance_wiring {

  @Test
  void fullNodeMainWiresAndArmsBothLiveGovernanceValidators() throws IOException {
    String source =
        Files.readString(Path.of("src/main/java/com/zw3rk/bean/node/FullNodeMain.java"));
    assertTrue(source.contains("mempool.requireGovState()"));
    assertTrue(source.contains("blockValidator.requireGovState()"));
    assertTrue(source.contains("mempool.setGovStateSource(governanceTracker::govState)"));
    assertTrue(source.contains("blockValidator.setGovStateSource(governanceTracker::govState)"));
    assertTrue(
        source.indexOf("mempool.setGovStateSource(") < source.indexOf("mempool.requireGovState()"),
        "wire the governance snapshot before arming fail-closed");
  }
}
