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

import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression for the reporting half of <b>F-P2MULTI</b> (2026-09-21 review): on {@code --peers} the
 * banner printed {@code phase-2 : follow enforce (halts)} from {@code phase2Enforce} alone, and the
 * only line saying that row was single-peer vanished once {@code
 * -Dcardano.bean.multipeer.ledgerGate=enforce} was armed — leaving a banner that claimed phase-2
 * enforcement on a topology that evaluated phase-2 on no block.
 *
 * <p>The multi-peer gate now evaluates phase-2. The phase rows therefore state, on the multi-peer
 * topology, what the gate does with each phase — in the same {@code single-peer … | multi-peer …}
 * shape the header row already uses — so the claim is on the row itself and does not depend on a
 * caveat line that may or may not be printed. The single-peer {@code follow} wording is unchanged.
 */
final class Regression_fp2multi_posture_banner_multipeer_rows {

  private static String row(String banner, String label) {
    return Arrays.stream(banner.split("\n"))
        .filter(l -> l.startsWith(label))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no " + label + " row in:\n" + banner));
  }

  private static String banner(
      boolean phase2Enforce, boolean validatorWired, MultiPeerBranchLedgerGate.Mode gate) {
    return EnforcementPosture.banner(true, true, 3, phase2Enforce, true, validatorWired, gate);
  }

  // ── (−) The finding: armed gate, no caveat, and a phase-2 row that said nothing about --peers ──

  @Test
  void anArmedGateWithPhase2EnforceSaysTheGateRefusesPhase2Divergences() {
    String b = banner(true, true, MultiPeerBranchLedgerGate.Mode.ENFORCE);

    assertEquals(
        " phase-2  : follow enforce (halts)  |  mempool enforce  |  multi-peer gate enforce"
            + " (refuses)",
        row(b, " phase-2  :"),
        b);
    assertEquals(
        " phase-1  : follow enforce (halts)  |  mempool enforce  |  multi-peer gate enforce"
            + " (refuses)",
        row(b, " phase-1  :"),
        b);
  }

  @Test
  void theShippedMonitorGateSaysItLogsAndAdoptsOnBothPhaseRows() {
    String b = banner(true, true, MultiPeerBranchLedgerGate.Mode.MONITOR);

    assertTrue(row(b, " phase-1  :").endsWith("  |  multi-peer gate MONITOR (logs, adopts)"), b);
    assertTrue(row(b, " phase-2  :").endsWith("  |  multi-peer gate MONITOR (logs, adopts)"), b);
  }

  @Test
  void anArmedGateWithPhase2MonitorOnlySaysPhase2IsOnlyLogged() {
    // -Dcardano.bean.phase2.enforce=false: the gate still evaluates phase-2 but refuses only on
    // phase-1. The row must not borrow phase-1's "refuses".
    String b = banner(false, true, MultiPeerBranchLedgerGate.Mode.ENFORCE);

    assertTrue(row(b, " phase-1  :").endsWith("  |  multi-peer gate enforce (refuses)"), b);
    assertTrue(
        row(b, " phase-2  :").endsWith("  |  multi-peer gate MONITOR-only (logs, adopts)"), b);
  }

  @Test
  void aDisabledOrUninstalledGateSaysNeitherPhaseIsEvaluated() {
    String off = banner(true, true, MultiPeerBranchLedgerGate.Mode.OFF);
    assertTrue(row(off, " phase-2  :").endsWith("  |  multi-peer NOT EVALUATED (gate off)"), off);
    assertTrue(row(off, " phase-1  :").endsWith("  |  multi-peer NOT EVALUATED (gate off)"), off);

    String unwired = banner(true, false, MultiPeerBranchLedgerGate.Mode.ENFORCE);
    assertTrue(
        row(unwired, " phase-2  :").endsWith("  |  multi-peer NOT EVALUATED (no validator)"),
        unwired);
  }

  // ── (+) Single-peer is untouched ─────────────────────────────────────────────────────────────

  @Test
  void singlePeerRowsCarryNoMultiPeerColumn() {
    String b =
        EnforcementPosture.banner(
            true, false, 0, true, true, true, MultiPeerBranchLedgerGate.Mode.ENFORCE);

    assertEquals(" phase-1  : follow enforce (halts)  |  mempool enforce", row(b, " phase-1  :"));
    assertEquals(" phase-2  : follow enforce (halts)  |  mempool enforce", row(b, " phase-2  :"));
    assertFalse(b.contains("multi-peer gate"), b);
  }
}
