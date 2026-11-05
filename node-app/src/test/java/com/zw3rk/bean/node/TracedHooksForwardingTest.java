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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * {@code FullNodeMain#tracedHooks} is a transparent wrapper: it forwards every call to the
 * harnes hook first and only then runs the env-gated locli install — so a harness that throws
 * to unwind never installs the trace. These tests pin the forwarding order against a probe
 * with no live seams (the install is a no-op while {@code BEAN_LOCLI_TRACE} is unset).
 */
final class TracedHooksForwardingTest {

  private static BootProbe nullSeamProbe() {
    return new BootProbe(
        null, null, null, null, List.of(), NetworkTarget.peerless(42L), false, null, null, null);
  }

  private static void assumeTraceGateOff() {
    Assumptions.assumeTrue(
        System.getenv(LocliTraceHookup.LOCLI_TRACE_ENV) == null,
        "BEAN_LOCLI_TRACE must be unset: the install assertions only hold for the default-off gate");
  }

  @Test
  void stagesForwardInOrder() {
    List<String> seen = new ArrayList<>();
    BootHooks recording =
        new BootHooks() {
          @Override
          public void onWired(BootProbe probe) {
            seen.add("wired");
          }

          @Override
          public void onStage(String stage) {
            seen.add(stage);
          }
        };

    BootHooks wrapped = FullNodeMain.tracedHooks(recording);
    wrapped.onStage("a");
    wrapped.onStage("b");

    assertEquals(List.of("a", "b"), seen, "onStage calls must reach the harnes hook in order");
  }

  @Test
  void wiredForwardsToTheHookWithTheGateOff() {
    assumeTraceGateOff();
    List<String> seen = new ArrayList<>();
    BootHooks recording =
        new BootHooks() {
          @Override
          public void onWired(BootProbe probe) {
            seen.add("wired");
          }
        };

    FullNodeMain.tracedHooks(recording).onWired(nullSeamProbe());

    assertEquals(
        List.of("wired"),
        seen,
        "onWired must reach the harnes hook; with the gate off the install is a no-op");
  }

  @Test
  void aThrowingHookUnwindsBeforeTheInstall() {
    assumeTraceGateOff();
    RuntimeException unwind = new RuntimeException("unwind");
    BootHooks throwing =
        new BootHooks() {
          @Override
          public void onWired(BootProbe probe) {
            throw unwind;
          }
        };

    assertThrows(
        RuntimeException.class,
        () -> FullNodeMain.tracedHooks(throwing).onWired(nullSeamProbe()),
        "a harness hook that throws to unwind must propagate — the install never runs");
  }

  @Test
  void productionInstallEntryIsNullWithTheGateOff() {
    assumeTraceGateOff();

    assertNull(
        FullNodeMain.maybeInstallLocliTrace(nullSeamProbe()),
        "the production entry point installs nothing while BEAN_LOCLI_TRACE is unset");
  }
}
