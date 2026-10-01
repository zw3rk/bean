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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HexFormat;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * WS64 item 1: {@link RejectedBlockForensics#formatRejectionLine} is the ONE structured rejection
 * line — pure, so this asserts on it directly rather than intercepting {@link System.Logger} output
 * (the same seam style as {@code MetricsServer.renderPrometheus} / {@code
 * EnforcementPosture.resolvePhase2Enforce}).
 */
final class RejectedBlockForensicsTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void namesEveryRequiredFieldWithASpecificKillSwitch() {
    byte[] hash = filled(32, 0xAB);
    RejectedBlockForensics.Rejection r =
        new RejectedBlockForensics.Rejection(
            "TREASURY_VALUE",
            Optional.of("cardano.bean.treasuryValue.blockEnforce"),
            hash,
            12_345L,
            "CONWAY",
            "current_treasury_value 1 != the ledger treasury 2 in tx aa..");
    String line = RejectedBlockForensics.formatRejectionLine(r);

    assertTrue(line.contains("cause=TREASURY_VALUE"), line);
    assertTrue(line.contains("block=" + HexFormat.of().formatHex(hash)), line);
    assertTrue(line.contains("slot=12345"), line);
    assertTrue(line.contains("era=CONWAY"), line);
    assertTrue(line.contains("-Dcardano.bean.treasuryValue.blockEnforce=true"), line);
    assertTrue(
        line.contains(BlockValidator.GENERAL_KILL_SWITCH),
        "named even with a specific switch — the general one still disables everything: " + line);
    assertTrue(line.contains("current_treasury_value 1 != the ledger treasury 2 in tx aa.."), line);
  }

  @Test
  void namesOnlyTheGeneralSwitchWhenThereIsNoSpecificOne() {
    RejectedBlockForensics.Rejection r =
        new RejectedBlockForensics.Rejection(
            BlockValidator.PHASE1_BASELINE_CAUSE,
            Optional.empty(),
            filled(32, 1),
            1L,
            "CONWAY",
            "input not found in UTxO");
    String line = RejectedBlockForensics.formatRejectionLine(r);
    assertTrue(line.contains("kill-switch=" + BlockValidator.GENERAL_KILL_SWITCH), line);
  }

  @Test
  void onRejectedLogsWithoutThrowing() {
    RejectedBlockForensics forensics = new RejectedBlockForensics();
    assertDoesNotThrow(
        () ->
            forensics.onRejected(
                new RejectedBlockForensics.Rejection(
                    RejectedBlockForensics.HEADER_CAUSE,
                    Optional.empty(),
                    filled(32, 2),
                    2L,
                    "CONWAY",
                    "Praos header validation failed")));
  }
}
