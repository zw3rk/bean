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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.EnforcementPosture;
import org.junit.jupiter.api.Test;

/**
 * Regression — the <b>HE-C6 enforce flip</b> (2026-06-27): the block-path phase-2 enforce must
 * <b>follow the enforce posture by default</b>, not stay opt-in-off.
 *
 * <p><b>Why this is now safe (HE-C5 discharged).</b> HE-C6 was deliberately held default-off while
 * the {@code is_valid} aggregate (HE-C5) was unproven, because a wrong block-path phase-2 enforce
 * <em>forks</em> the node. HE-C5's blocker was that the from-genesis replay was a <em>false</em>
 * oracle — bean hardcoded the variant-E/PV11 cost model, so budget-sensitive scripts on older
 * protocol versions falsely diverged. That is now closed: per-epoch deployed cost models ({@code
 * EpochCostModelTable}) + per-epoch enacted protocol version ({@code EnactedProtocolVersion}) make
 * from-genesis a <em>true</em> oracle, and the all-era from-genesis soak is byte-exact: {@code
 * safeDirection=0, dangerous=0, threw=0} over 5.7M redeemers / 3,625,313 script txs across Alonzo +
 * Babbage + Conway. So phase-2's accept-side is now as strong as header/phase-1 (already
 * default-on), and it joins the same {@code BEAN_ENFORCE_VALIDATION} posture + kill-switch.
 *
 * <p>This pins the <em>policy</em> (the resolution rule + the operator banner) so the flip cannot
 * be silently reverted to opt-in-off. The reject <em>mechanism</em> (recompute-vs-{@code is_valid}
 * → throw) is covered by {@code BlockValidatorTest.phase2EnforceHaltsOnAnIsValidDivergence}.
 *
 * <p>Refs: {@code lode/runbooks/enforcement-flips.md} §2.3 (HE-C5 → HE-C6), {@code
 * lode/reports/2026-06-27-phase2-enforce-flip-hec6.md}.
 */
final class Regression_hec6_phase2_enforce_flip_default_under_posture {

  @Test
  void phase2EnforceFollowsThePostureWhenNotOverridden() {
    // THE FLIP: enforce posture (the default) ⇒ phase-2 block path enforces.
    assertTrue(
        EnforcementPosture.resolvePhase2Enforce(true, null),
        "default-on: the enforce posture must enable phase-2 block-path enforce (HE-C6 flip)");
    // Monitor posture ⇒ phase-2 monitors (logs, never rejects) — symmetric with header/phase-1.
    assertFalse(
        EnforcementPosture.resolvePhase2Enforce(false, null),
        "monitor posture must keep phase-2 monitor-only");
  }

  @Test
  void explicitOverrideWinsBothWays() {
    // Per-layer kill-switch: force phase-2 monitor while header + phase-1 still enforce.
    assertFalse(
        EnforcementPosture.resolvePhase2Enforce(true, "false"),
        "-Dcardano.bean.phase2.enforce=false disables phase-2 even under the enforce posture");
    // Soak knob: force phase-2 enforce on the block path while header + phase-1 only monitor.
    assertTrue(
        EnforcementPosture.resolvePhase2Enforce(false, "true"),
        "-Dcardano.bean.phase2.enforce=true enables phase-2 even under the monitor posture");
  }

  @Test
  void theFlipIsVisibleInTheOperatorBanner() {
    // The honest startup posture (HE-A3) must report phase-2 as enforcing under the enforce
    // posture.
    String enforce = EnforcementPosture.banner(true, true, 2, true);
    assertTrue(
        enforce.contains("phase-2  : follow enforce (halts)"),
        "the enforce banner must show phase-2 enforcing, not monitor-only: " + enforce);
    // ...and still honestly report monitor-only when phase-2 is overridden off.
    String split = EnforcementPosture.banner(true, true, 2, false);
    assertTrue(
        split.contains("phase-2  : follow MONITOR-only (trusts is_valid)"),
        "an overridden-off phase-2 must still be reported honestly: " + split);
  }
}
