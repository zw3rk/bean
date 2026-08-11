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
  void pinnedSnapshotRootEnforcementIsExplicitAndDefaultOff() {
    assertFalse(
        EnforcementPosture.resolvePinnedSnapshotRoots(true, null),
        "general enforce does not silently flip public follower bootstrap acceptance");
    assertFalse(EnforcementPosture.resolvePinnedSnapshotRoots(true, "false"));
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
}
