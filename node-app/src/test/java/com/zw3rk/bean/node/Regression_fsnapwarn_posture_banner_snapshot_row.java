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

import com.zw3rk.bean.node.MithrilSnapshotVerification.VerificationPolicy;
import org.junit.jupiter.api.Test;

/**
 * <b>F-SNAPWARN</b> — the posture banner names the resolved snapshot trust.
 *
 * <p>{@code NodeBootstrap.snapshotVerificationPolicy} gives a pinned public-magic node {@code
 * STRICT} but an unpinned one {@code WARN_ONLY} (CON-10: STRICT without pinned roots is TOFU),
 * under which a missing Mithril manifest is one log line and the snapshot is trusted as-is. Nothing
 * on the banner said so. The row is derived from the same policy resolver the boot uses, so the
 * default follower is pinned end to end.
 */
final class Regression_fsnapwarn_posture_banner_snapshot_row {

  private static final long PREPROD = 1L;
  private static final long DEVNET = 42L;

  @Test
  void theDefaultPublicFollowerIsWarnOnlyAndTheBannerSaysSoLoudly() {
    VerificationPolicy policy =
        NodeBootstrap.snapshotVerificationPolicy(false, PREPROD, false, false, false);
    assertEquals(VerificationPolicy.WARN_ONLY, policy, "the default public follower");
    String row =
        EnforcementPosture.snapshotRow(
            policy, true, NodeBootstrap.pinnedSnapshotNetwork(PREPROD, false), false);
    assertTrue(row.contains("snapshot : WARN_ONLY"), row);
    assertTrue(row.contains("loaded UNVERIFIED"), row);
    assertTrue(row.contains("roots not pinned"), row);
    assertTrue(row.contains("⚠ SNAPSHOT"), "an unverified public boot is a warning line: " + row);

    String banner =
        EnforcementPosture.banner(
            true, false, 0, true, true, true, MultiPeerBranchLedgerGate.Mode.MONITOR, row);
    assertTrue(banner.contains(" snapshot : WARN_ONLY"), "the row is on the banner: " + banner);
  }

  @Test
  void aVerifiedWarnOnlyBootCarriesTheRowButNoWarning() {
    String row = EnforcementPosture.snapshotRow(VerificationPolicy.WARN_ONLY, true, null, true);
    assertTrue(row.contains("loaded verified"), row);
    assertFalse(row.contains("⚠"), row);
  }

  @Test
  void theUnpinnedProducerIsWarnOnlyWhileThePinnedFollowerIsStrict() {
    // CON-10: STRICT without pinned roots self-authenticates against the snapshot directory's
    // own keys (TOFU) while reporting a STRICT pass. The unpinned producer therefore resolves
    // WARN_ONLY — the honest label — and only the pinned follower is STRICT. (This method
    // previously asserted STRICT for the unpinned producer: that assertion encoded the defect.)
    VerificationPolicy producer =
        NodeBootstrap.snapshotVerificationPolicy(true, PREPROD, false, false, false);
    VerificationPolicy optedIn =
        NodeBootstrap.snapshotVerificationPolicy(false, PREPROD, false, false, true);
    assertEquals(VerificationPolicy.WARN_ONLY, producer);
    assertEquals(VerificationPolicy.STRICT, optedIn);
    String row =
        EnforcementPosture.snapshotRow(
            optedIn, true, NodeBootstrap.pinnedSnapshotNetwork(PREPROD, true), true);
    assertTrue(row.contains("snapshot : STRICT"), row);
    assertTrue(row.contains("roots pinned (preprod)"), row);
  }

  @Test
  void aPrivateDevnetOrSnapshotLessBootIsNotAWarning() {
    String devnet =
        EnforcementPosture.snapshotRow(VerificationPolicy.WARN_ONLY, false, null, false);
    assertTrue(devnet.contains("loaded UNVERIFIED"), devnet);
    assertFalse(devnet.contains("⚠"), "a private devnet has no Mithril proof to demand: " + devnet);
    assertEquals(
        VerificationPolicy.WARN_ONLY,
        NodeBootstrap.snapshotVerificationPolicy(true, DEVNET, false, false, false));
    String none = EnforcementPosture.snapshotRow(VerificationPolicy.STRICT, true, null, null);
    assertTrue(none.contains("snapshot : none"), none);
  }

  @Test
  void theOldBannerOverloadsAreUnchanged() {
    String b =
        EnforcementPosture.banner(
            true, false, 0, true, true, true, MultiPeerBranchLedgerGate.Mode.MONITOR);
    assertFalse(b.contains(" snapshot :"), "no row unless the boot supplies one: " + b);
  }
}
