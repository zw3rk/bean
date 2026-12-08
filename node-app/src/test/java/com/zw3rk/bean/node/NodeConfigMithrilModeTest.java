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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.node.mithril.MithrilMode;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The {@code --mithril-mode} / {@code BEAN_MITHRIL_MODE} CLI plumbing and its defaults. */
final class NodeConfigMithrilModeTest {

  @Test
  void archivalNodeDefaultsToFull() {
    NodeConfig c = NodeConfig.parse(new String[] {"--network", "preprod"}, Map.of());
    assertEquals(MithrilMode.FULL, c.mithrilMode(), "archival [0, N]: full from genesis");
  }

  @Test
  void snapshotBootedNodeDefaultsToSigmaOnly() {
    NodeConfig c =
        NodeConfig.parse(
            new String[] {"--network", "preprod", "--snapshot", "/tmp/state"}, Map.of());
    assertEquals(MithrilMode.SIGMA_ONLY, c.mithrilMode(), "snapshot-booted: sigma-only");
  }

  @Test
  void prunedNodeDefaultsToSigmaOnly() {
    NodeConfig c =
        NodeConfig.parse(
            new String[] {"--network", "preprod", "--history-retention", "2epochs"}, Map.of());
    assertEquals(MithrilMode.SIGMA_ONLY, c.mithrilMode(), "pruned: sigma-only");
  }

  @Test
  void explicitFlagWinsOverThePostureDefaultEitherWay() {
    NodeConfig prunedButFull =
        NodeConfig.parse(
            new String[] {
              "--network", "preprod", "--history-retention", "2epochs", "--mithril-mode", "full"
            },
            Map.of());
    assertEquals(MithrilMode.FULL, prunedButFull.mithrilMode());

    NodeConfig archivalButSigmaOnly =
        NodeConfig.parse(
            new String[] {"--network", "preprod", "--mithril-mode", "sigma-only"}, Map.of());
    assertEquals(MithrilMode.SIGMA_ONLY, archivalButSigmaOnly.mithrilMode());

    NodeConfig additive =
        NodeConfig.parse(
            new String[] {
              "--network",
              "preprod",
              "--snapshot",
              "/tmp/state",
              "--mithril-mode",
              "additive"
            },
            Map.of());
    assertEquals(MithrilMode.ADDITIVE, additive.mithrilMode());
  }

  @Test
  void flagOrderDoesNotMatterForTheDefault() {
    // --mithril-mode is absent here; --snapshot comes after the point where the default would
    // be computed in a single-pass parser. The resolve-after-the-loop must still see it.
    NodeConfig c =
        NodeConfig.parse(
            new String[] {"--history-retention", "2epochs", "--network", "preprod"}, Map.of());
    assertEquals(MithrilMode.SIGMA_ONLY, c.mithrilMode());
  }

  @Test
  void envVarProvidesTheFlag() {
    NodeConfig c =
        NodeConfig.parse(
            new String[] {"--network", "preprod"}, Map.of("BEAN_MITHRIL_MODE", "additive"));
    assertEquals(MithrilMode.ADDITIVE, c.mithrilMode());
  }

  @Test
  void cliBeatsEnv() {
    NodeConfig c =
        NodeConfig.parse(
            new String[] {"--network", "preprod", "--mithril-mode", "full"},
            Map.of("BEAN_MITHRIL_MODE", "additive"));
    assertEquals(MithrilMode.FULL, c.mithrilMode(), "explicit CLI wins over the environment");
  }

  @Test
  void unknownValueFailsFast() {
    assertThrows(
        IllegalArgumentException.class,
        () -> NodeConfig.parse(new String[] {"--mithril-mode", "pruned"}, Map.of()),
        "a typo must fail the boot, never silently sign a different entity set");
  }
}
