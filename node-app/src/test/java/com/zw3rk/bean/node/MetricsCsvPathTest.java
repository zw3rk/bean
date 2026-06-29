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

import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The pure telemetry-CSV path policy ({@link MetricsCsvPath#resolve}). Locks two guarantees: (1)
 * the default filename is network-scoped so a preview and a preprod producer on the same host never
 * intermix their forge metrics; (2) an explicit {@code -D} override still wins verbatim.
 */
final class MetricsCsvPathTest {

  @Test
  void defaultsToNetworkScopedFilename() {
    // No -D override → the network is spliced before the extension.
    assertEquals(
        Path.of("forge-metrics-preview.csv"),
        MetricsCsvPath.resolve(Optional.empty(), "preview", "forge-metrics.csv"));
    assertEquals(
        Path.of("forge-metrics-preprod.csv"),
        MetricsCsvPath.resolve(Optional.empty(), "preprod", "forge-metrics.csv"));
    assertEquals(
        Path.of("forge-diffusion-preprod.csv"),
        MetricsCsvPath.resolve(Optional.empty(), "preprod", "forge-diffusion.csv"));
  }

  @Test
  void preprodAndPreviewNeverCollide() {
    Path preview = MetricsCsvPath.resolve(Optional.empty(), "preview", "forge-metrics.csv");
    Path preprod = MetricsCsvPath.resolve(Optional.empty(), "preprod", "forge-metrics.csv");
    org.junit.jupiter.api.Assertions.assertNotEquals(preview, preprod);
  }

  @Test
  void explicitOverrideWinsVerbatim() {
    // An operator's -Dbean.forge.csv=... is honoured exactly, ignoring the network default.
    assertEquals(
        Path.of("/data/run/custom.csv"),
        MetricsCsvPath.resolve(
            Optional.of("/data/run/custom.csv"), "preview", "forge-metrics.csv"));
  }

  @Test
  void blankOverrideIsIgnored() {
    // A blank/whitespace property is treated as "unset" — fall back to the network default.
    assertEquals(
        Path.of("forge-metrics-preview.csv"),
        MetricsCsvPath.resolve(Optional.of("   "), "preview", "forge-metrics.csv"));
  }

  @Test
  void filenameWithoutExtensionAppendsSuffix() {
    // Defensive: a base with no dot just gets "-<network>" appended.
    assertEquals(
        Path.of("forge-restarts-preprod"),
        MetricsCsvPath.resolve(Optional.empty(), "preprod", "forge-restarts"));
  }

  @Test
  void blankNetworkFallsBackToBareFilename() {
    // Defensive: an unknown/blank network must not produce "forge-metrics-.csv".
    assertEquals(
        Path.of("forge-metrics.csv"),
        MetricsCsvPath.resolve(Optional.empty(), "", "forge-metrics.csv"));
    assertEquals(
        Path.of("forge-metrics.csv"),
        MetricsCsvPath.resolve(Optional.empty(), null, "forge-metrics.csv"));
  }

  @Test
  void siblingSharesTheMetricsDirAndNetworkSuffix() {
    // forge-restarts-<net>.csv lives beside forge-metrics-<net>.csv (same dir, same -<net> suffix)
    // —
    // exactly how forge-metrics.R derives the diffusion/outcomes/restarts siblings.
    assertEquals(
        Path.of("forge-restarts-preview.csv"),
        MetricsCsvPath.sibling(
            Path.of("forge-metrics-preview.csv"), "preview", "forge-restarts.csv"));
  }

  @Test
  void siblingPreservesAnAbsoluteParentDirectory() {
    // An explicit -D override puts the metrics file in some dir; the sibling stays in that same
    // dir.
    assertEquals(
        Path.of("/data/run/forge-restarts-preprod.csv"),
        MetricsCsvPath.sibling(
            Path.of("/data/run/forge-metrics-preprod.csv"), "preprod", "forge-restarts.csv"));
  }

  @Test
  void siblingWithBlankNetworkIsTheBareSibling() {
    // Defensive: a blank network must not yield "forge-restarts-.csv".
    assertEquals(
        Path.of("forge-restarts.csv"),
        MetricsCsvPath.sibling(Path.of("forge-metrics.csv"), "", "forge-restarts.csv"));
  }
}
