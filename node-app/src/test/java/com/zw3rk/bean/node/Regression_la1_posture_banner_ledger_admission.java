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

import org.junit.jupiter.api.Test;

/**
 * Regression for the reporting half of <b>L-A1</b> (2026-09-18): the enforcement-posture banner
 * must not imply ledger admission that the multi-peer topology does not provide.
 *
 * <p><b>The overclaim.</b> {@code BlockValidator.check} — the object of the banner's "phase-1 /
 * phase-2 follow enforce (halts)" rows — is called from {@code NodeFollower} and {@code
 * SinglePeerValidationWindow}, i.e. the <em>single-peer</em> sink only. On {@code --peers} the sole
 * ledger stage between a fetched branch and canonical publication is {@link
 * MultiPeerBranchLedgerGate}, and its shipped mode is MONITOR: it judges, logs, and adopts anyway.
 * The banner nevertheless read "phase-1 : follow enforce (halts)" and, on single-peer, nudged the
 * operator towards multi-peer as "the recommended enforcing topology" without qualification. An
 * operator following that advice got <em>less</em> ledger enforcement, not more.
 *
 * <p>This is the same defect class A-HIGH-14 removed for unwired layers: a flag that is honoured
 * somewhere must not be reported as honoured everywhere.
 *
 * <p>Why the banner and not the default: {@code --enforce-validation} is default-ON ({@code
 * NodeConfig}), so resolving the gate from it would be an unconditional flip; and ENFORCE also
 * refuses every branch it cannot judge, which includes bootstrap and every genuine reorg — pinned
 * in {@link Regression_la1_multipeer_ledger_gate_default_admits}. So the flag and the banner are
 * made to agree by correcting the banner.
 */
final class Regression_la1_posture_banner_ledger_admission {

  private static final String WARNING = "⚠ LEDGER ADMISSION (multi-peer) is NOT covered";

  // ── (−) The overclaim: enforce + multi-peer + a monitoring gate ───────────────────────────────

  @Test
  void enforceOnMultiPeerWithAMonitoringGateSaysLedgerAdmissionIsNotCovered() {
    // Was the 6-arg (shipped-default) overload while MONITOR was the default; C5 made the default
    // ENFORCE, so the overclaim now needs an explicit -D…ledgerGate=monitor, named here.
    String b =
        EnforcementPosture.banner(
            true, true, 3, true, true, true, MultiPeerBranchLedgerGate.Mode.MONITOR);

    assertTrue(
        b.contains(" ledger   : multi-peer branch gate MONITOR (judges, logs, ADOPTS ANYWAY)"),
        "the multi-peer ledger stage gets its own honest row: " + b);
    assertTrue(b.contains(WARNING), "and the posture says plainly that it does not cover it: " + b);
    assertTrue(
        b.contains("only the SINGLE-peer sink calls"),
        "naming WHY the phase-1 row does not apply here: " + b);
    assertTrue(
        b.contains("cardano.bean.multipeer.ledgerGate=enforce"),
        "and how to arm it: " + b);
    assertTrue(
        b.contains("bootstrap"),
        "including the cost of arming it — it then refuses what it cannot judge: " + b);
    // The rows the banner was already right about are untouched.
    assertTrue(b.contains("phase-1  : follow enforce (halts)  |  mempool enforce"), b);
  }

  @Test
  void anUnwiredValidatorMeansNoGateAtAllAndTheBannerSaysBoth() {
    // The magic-164 posture: no BlockValidator ⇒ the gate is not installed, so the multi-peer path
    // has no ledger stage whatsoever. Both facts must be visible.
    String b = EnforcementPosture.banner(true, true, 2, true, false, false);

    assertTrue(b.contains(" ledger   : multi-peer branch gate OFF (not wired"), b);
    assertTrue(b.contains(WARNING), b);
    assertTrue(b.contains("no Praos header monitor and no phase-1/phase-2 block validator"), b);
  }

  @Test
  void anExplicitlyDisabledGateIsReportedAsDisabledNotAsEnforcing() {
    String b =
        EnforcementPosture.banner(
            true, true, 2, true, true, true, MultiPeerBranchLedgerGate.Mode.OFF);

    assertTrue(
        b.contains(
            " ledger   : multi-peer branch gate OFF"
                + " (-Dcardano.bean.multipeer.ledgerGate=off)"),
        b);
    assertTrue(b.contains(WARNING), "off is even less covered than monitor: " + b);
  }

  // ── (+) Armed, and the cases where there is nothing to warn about ────────────────────────────

  @Test
  void anArmedGateUnderEnforceDropsTheWarning() {
    String b =
        EnforcementPosture.banner(
            true, true, 3, true, true, true, MultiPeerBranchLedgerGate.Mode.ENFORCE);

    assertTrue(
        b.contains(
            " ledger   : multi-peer branch gate enforce"
                + " (refuses a divergent OR unjudgeable branch)"),
        b);
    assertFalse(b.contains(WARNING), "nothing is overclaimed once the gate really enforces: " + b);
  }

  @Test
  void monitorPostureDoesNotWarnBecauseItClaimsNothing() {
    // The warning exists to stop the ENFORCE banner overclaiming. In monitor mode the banner
    // already says the follow does not reject, so repeating it would be noise, not honesty.
    String b =
        EnforcementPosture.banner(
            false, true, 3, false, true, true, MultiPeerBranchLedgerGate.Mode.MONITOR);

    assertFalse(b.contains(WARNING), b);
    assertTrue(
        b.contains(" ledger   : multi-peer branch gate MONITOR"),
        "the row is still there — the posture is reported, warning or not: " + b);
  }

  @Test
  void singlePeerHasNoLedgerRowBecauseTheGateIsNeverConsulted() {
    String b =
        EnforcementPosture.banner(
            true, false, 0, true, true, true, MultiPeerBranchLedgerGate.Mode.MONITOR);

    assertFalse(b.contains(" ledger   :"), "off --peers this gate does not exist: " + b);
    assertFalse(b.contains(WARNING), b);
  }

  // ── The nudge no longer promises ledger enforcement ──────────────────────────────────────────

  @Test
  void theSinglePeerNudgeIsScopedToHeaderStructure() {
    // (−) THE DEFECT: "multi-peer --ledger-peers is the recommended enforcing topology", full stop.
    // True of header structure (PeerHeaderValidator excludes an invalid header from fork choice),
    // false of ledger admission, which is strictly WEAKER on that topology at the shipped default.
    String b =
        EnforcementPosture.banner(
            false, false, 0, false, true, true, MultiPeerBranchLedgerGate.Mode.MONITOR);

    assertTrue(b.contains("recommended enforcing topology"), "the nudge is still made: " + b);
    assertTrue(
        b.contains("recommended enforcing topology for HEADER structure"),
        "but it is now scoped to what is actually true: " + b);
    assertTrue(b.contains("adds NO ledger admission"), b);
    // C5: under the shipped default the multi-peer branch gate enforces, and the nudge says so.
    String shipped = EnforcementPosture.banner(false, false, 0, false);
    assertTrue(shipped.contains("recommended enforcing topology for HEADER structure"), shipped);
    assertTrue(shipped.contains("its ledger admission is the branch gate, which enforces"), shipped);
  }

  // ── The legacy overloads still describe the shipped node ─────────────────────────────────────

  @Test
  void theShorterOverloadsAssumeTheShippedGateDefault() {
    // The 4- and 6-arg banners predate this row; they must keep agreeing with each other and with
    // the shipped default (ENFORCE since C5), so no caller silently starts describing a different
    // node.
    assertEquals(
        EnforcementPosture.banner(
            true, true, 3, true, true, true, MultiPeerBranchLedgerGate.Mode.ENFORCE),
        EnforcementPosture.banner(true, true, 3, true, true, true));
    assertEquals(
        EnforcementPosture.banner(true, true, 3, true, true, true),
        EnforcementPosture.banner(true, true, 3, true));
    assertEquals(
        MultiPeerBranchLedgerGate.Mode.ENFORCE,
        MultiPeerBranchLedgerGate.Mode.parse(null),
        "and that assumption is the real default, not a guess");
  }
}
