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

/** The startup enforcement-posture banner tells the truth per layer × path (HE-A3 / HE-E2). */
final class EnforcementPostureTest {

  @Test
  void monitorModeSinglePeerIsHonestlyReported() {
    String b = EnforcementPosture.banner(false, false, 0, false);
    assertTrue(b.contains("single-peer"), "topology is single-peer");
    assertTrue(b.contains("recommended enforcing topology"), "nudges to multi-peer");
    assertTrue(b.contains("header   : single-peer monitor"), "single-peer header is monitor");
    assertTrue(b.contains("phase-1  : follow monitor"), "phase-1 follow is monitor");
    assertTrue(b.contains("does not reject"), "monitor mode says it does not reject");
    // In monitor mode phase-2 follows the posture and only logs (still trusts is_valid).
    assertTrue(b.contains("phase-2  : follow MONITOR-only (trusts is_valid)"));
  }

  @Test
  void enforceModeMultiPeerIsHonestlyReported() {
    String b = EnforcementPosture.banner(true, true, 5, true);
    assertTrue(b.contains("multi-peer (5 peers)"), "topology names the peer count");
    assertFalse(b.contains("recommended enforcing topology"), "no nudge when already multi-peer");
    assertTrue(
        b.contains("header   : single-peer enforce (halts)  |  multi-peer enforce (de-peers)"));
    assertTrue(b.contains("phase-1  : follow enforce (halts)  |  mempool enforce"));
    // HE-C6 flip (2026-06-27): under the enforce posture phase-2 on the follow path now ENFORCES
    // (recompute-and-reject), no longer unconditionally trusting is_valid — HE-C5 is discharged
    // (the from-genesis is_valid aggregate is byte-exact across all eras).
    assertTrue(
        b.contains("phase-2  : follow enforce (halts)"),
        "phase-2 follow enforces under the enforce posture (HE-C6 flipped)");
    assertFalse(b.contains("does not reject"), "enforce mode omits the monitor-only note");
  }

  @Test
  void phase2CanStayMonitorEvenWhileHeaderAndPhase1Enforce() {
    // The -Dcardano.bean.phase2.enforce=false override keeps phase-2 monitor while header + phase-1
    // enforce — the banner must report that split honestly (per-layer truth, HE-A3).
    String b = EnforcementPosture.banner(true, true, 3, false);
    assertTrue(b.contains("phase-1  : follow enforce (halts)"), "phase-1 still enforces");
    assertTrue(
        b.contains("phase-2  : follow MONITOR-only (trusts is_valid)"),
        "phase-2 honestly reports monitor when its override is off");
  }

  @Test
  void resolvePhase2EnforceFollowsPostureUnlessOverridden() {
    // HE-C6 flip: with no explicit override, phase-2 block-path enforce FOLLOWS the header/phase-1
    // posture — enforce ⇒ enforce, monitor ⇒ monitor.
    assertTrue(
        EnforcementPosture.resolvePhase2Enforce(true, null), "enforce posture ⇒ phase-2 enforces");
    assertFalse(
        EnforcementPosture.resolvePhase2Enforce(false, null), "monitor posture ⇒ phase-2 monitors");
    // An explicit override wins both ways: force-off this layer alone under enforce (its
    // kill-switch), or force-on under monitor (e.g. a soak driving the block path).
    assertFalse(
        EnforcementPosture.resolvePhase2Enforce(true, "false"),
        "override=false disables on enforce");
    assertTrue(
        EnforcementPosture.resolvePhase2Enforce(false, "true"), "override=true enables on monitor");
  }

  @Test
  void exactChainExtensionEnforcementIsExplicitAndDefaultOff() {
    assertFalse(
        EnforcementPosture.resolveExactChainExtensions(true, null),
        "general enforce does not silently flip this acceptance-changing rule");
    assertFalse(EnforcementPosture.resolveExactChainExtensions(true, "false"));
    assertFalse(
        EnforcementPosture.resolveExactChainExtensions(false, "true"),
        "the general monitor kill-switch still wins");
    assertTrue(EnforcementPosture.resolveExactChainExtensions(true, "true"));
  }

  @Test
  void pinnedSnapshotRootEnforcementIsDefaultOnUnderEnforceWithAKillSwitch() {
    assertTrue(
        EnforcementPosture.resolvePinnedSnapshotRoots(true, null),
        "F4: the owner flipped the pin on under enforce after the count (2026-10-14)");
    assertFalse(EnforcementPosture.resolvePinnedSnapshotRoots(true, "false"), "the kill-switch");
    assertFalse(
        EnforcementPosture.resolvePinnedSnapshotRoots(false, "true"),
        "the general monitor kill-switch still wins");
    assertTrue(EnforcementPosture.resolvePinnedSnapshotRoots(true, "true"));
  }

  @Test
  void bootstrapWitnessEnforcementRequiresGlobalAndOwnerGates() {
    assertFalse(EnforcementPosture.resolveBootstrapWitnesses(true, null));
    assertFalse(EnforcementPosture.resolveBootstrapWitnesses(true, "false"));
    assertFalse(
        EnforcementPosture.resolveBootstrapWitnesses(false, "true"),
        "the global monitor posture still wins");
    assertTrue(EnforcementPosture.resolveBootstrapWitnesses(true, "true"));
  }

  @Test
  void singularPeerIsGrammatical() {
    assertTrue(EnforcementPosture.banner(true, true, 1, true).contains("multi-peer (1 peer)"));
  }

  // --- A-HIGH-14: the banner reports the WIRING, never the flag alone -------------------------

  @Test
  void anUnwiredHeaderMonitorIsReportedOffNotEnforcing() {
    // (−) THE DEFECT: headerSingle was `enforce ? "enforce (halts)" : "monitor"` without ever
    // consulting whether a HeaderMonitor exists. A swallowed construction failure (or a network
    // magic with no known system start) left headerMonitor = null, so the follow path did no Praos
    // header validation, the tip-divergence forge gate was skipped, and the producer
    // self-maintained η — every forged block carrying a wrong η and being rejected — while the
    // operator read "enforce (halts)".
    String b = EnforcementPosture.banner(true, false, 0, true, false, true);
    assertFalse(
        b.contains("header   : single-peer enforce (halts)"),
        "an unwired header monitor must not claim enforcement: " + b);
    assertTrue(b.contains("header   : single-peer OFF (not wired"), b);
    assertTrue(b.contains("⚠ UNWIRED"), "the missing layer is named on its own line: " + b);
    assertTrue(b.contains("no Praos header monitor"), b);
    // the layers that ARE wired still report honestly
    assertTrue(b.contains("phase-1  : follow enforce (halts)"), b);
  }

  @Test
  void anUnwiredBlockValidatorIsReportedOffForBothPhases() {
    // blockValidator is null unless all three snapshot inputs are present, yet the banner printed
    // "phase-1 : follow enforce". Both follow phases live on that object, so both must read OFF.
    String b = EnforcementPosture.banner(true, true, 4, true, true, false);
    assertFalse(
        b.contains("phase-1  : follow enforce (halts)"),
        "an unwired block validator must not claim phase-1 enforcement: " + b);
    assertFalse(b.contains("phase-2  : follow enforce (halts)"), b);
    assertTrue(b.contains("phase-1  : follow OFF (not wired"), b);
    assertTrue(b.contains("phase-2  : follow OFF (not wired"), b);
    assertTrue(b.contains("no phase-1/phase-2 block validator"), b);
    // the enforce note must not claim phase-1 either
    assertTrue(b.contains(" note     : header enforce is DEFAULT-ON"), b);
  }

  @Test
  void withNothingWiredTheNoteSaysNothingEnforces() {
    String b = EnforcementPosture.banner(true, false, 0, true, false, false);
    assertTrue(b.contains("no follow-path layer enforces — nothing is wired."), b);
    assertTrue(b.contains("no Praos header monitor and no phase-1/phase-2 block validator"), b);
  }

  @Test
  void aFullyWiredEnforceNodeReadsExactlyAsBefore() {
    // (+) the positive case: with both validators wired the wiring-derived banner reports the same
    // posture the flag-only banner did — this change removes overclaims, it adds no noise.
    String b = EnforcementPosture.banner(true, true, 3, true, true, true);
    assertTrue(
        b.contains("header   : single-peer enforce (halts)  |  multi-peer enforce (de-peers)"), b);
    assertTrue(b.contains("phase-1  : follow enforce (halts)  |  mempool enforce"), b);
    assertTrue(b.contains("phase-2  : follow enforce (halts)  |  mempool enforce"), b);
    assertTrue(
        b.contains(" note     : header + phase-1 + phase-2 enforce is DEFAULT-ON"
            + " (rejects divergences)."),
        b);
    assertFalse(b.contains("UNWIRED"), "a fully wired node prints no unwired warning");
    assertFalse(b.contains("not wired"), b);
    // and the legacy 4-arg banner (used by the HE-C6 regression) is the wired reading of the same
    // posture, so no existing operator-facing line changed for a normally wired node.
    assertEquals(EnforcementPosture.banner(true, true, 3, true), b);
    assertEquals(
        EnforcementPosture.banner(false, false, 0, false),
        EnforcementPosture.banner(false, false, 0, false, true, true));
  }

  @Test
  void enforceModeRefusesToBootWithAnUnbuildableHeaderMonitor() {
    // (−) THE DEFECT: FullNodeMain caught the HeaderMonitor construction failure into System.err
    // and continued with headerMonitor = null. This is the decision the boot now takes there:
    // under enforce it throws (fail closed) and preserves the swallowed cause.
    RuntimeException cause = new IllegalStateException("snapshot nonces undecodable");
    IllegalStateException fatal =
        org.junit.jupiter.api.Assertions.assertThrows(
            IllegalStateException.class,
            () ->
                EnforcementPosture.requireWiredUnderEnforce(
                    true, "Praos header validation (HeaderMonitor)", false, cause),
            "an enforce-mode node must refuse to boot rather than validate nothing in silence");
    assertTrue(fatal.getMessage().contains("snapshot nonces undecodable"), fatal.getMessage());
    assertEquals(cause, fatal.getCause(), "the swallowed cause is preserved, not dropped");
  }

  @Test
  void monitorModeMayBootDegradedAndAWiredLayerNeverThrows() {
    // (+) monitor mode is allowed to degrade (the banner reports the layer OFF), and a layer that
    // IS wired never trips the gate in either posture.
    EnforcementPosture.requireWiredUnderEnforce(
        false, "Praos header validation (HeaderMonitor)", false, new IllegalStateException("x"));
    EnforcementPosture.requireWiredUnderEnforce(
        true, "Praos header validation (HeaderMonitor)", true, null);
    EnforcementPosture.requireWiredUnderEnforce(
        false, "Praos header validation (HeaderMonitor)", true, null);
  }

  @Test
  void unwiredUnderEnforceMessageNamesTheLayerAndTheKillSwitch() {
    // The fail-closed boot message: an enforce-mode node whose header monitor cannot be built must
    // refuse to boot, and say both what is missing and how to boot degraded on purpose.
    String m =
        EnforcementPosture.unwiredUnderEnforceMessage(
            "Praos header validation (HeaderMonitor)",
            "java.lang.IllegalStateException: bad nonce");
    assertTrue(m.contains("Praos header validation (HeaderMonitor)"), m);
    assertTrue(m.contains("bad nonce"), "the swallowed cause is surfaced, not dropped: " + m);
    assertTrue(m.contains("refusing to boot"), m);
    assertTrue(m.contains("--monitor"), "names the kill-switch that boots degraded: " + m);
    assertTrue(m.contains("BEAN_ENFORCE_VALIDATION=0"), m);
  }
}
