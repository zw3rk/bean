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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.MithrilSnapshotVerification.VerificationPolicy;
import org.junit.jupiter.api.Test;

/**
 * <b>CON-10</b>: a block producer booting on a public network with {@code
 * BEAN_ENFORCE_VALIDATION=0} resolved {@code VerificationPolicy.STRICT} while {@code
 * pinnedSnapshotNetwork} was {@code null}, so {@code requirePinnedRoot} no-op'd and the boot
 * verified the snapshot against the {@code genesis.vkey}/{@code ancillary.vkey} files co-located in
 * the untrusted snapshot directory — self-authenticating TOFU under a STRICT badge. STRICT now
 * requires the pin: the same producer resolves WARN_ONLY (the honest label; the banner row names
 * "roots not pinned"), and only a pinned boot is STRICT.
 */
final class Regression_con10_strict_requires_pinned_roots {

  private static final long PREPROD = 1L;

  /** The monitor posture: {@code BEAN_ENFORCE_VALIDATION=0} turns the pin off by default. */
  private static boolean monitorPin() {
    return EnforcementPosture.resolvePinnedSnapshotRoots(false, null);
  }

  /** The enforce posture with no operator override: the pin is on by default. */
  private static boolean enforcePin() {
    return EnforcementPosture.resolvePinnedSnapshotRoots(true, null);
  }

  @Test
  void aMonitorPostureProducerIsWarnOnlyNeverStrictUnpinned() {
    VerificationPolicy policy =
        NodeBootstrap.snapshotVerificationPolicy(true, PREPROD, false, false, monitorPin());
    assertEquals(
        VerificationPolicy.WARN_ONLY,
        policy,
        "CON-10: a producer without pinned roots must not resolve STRICT");
  }

  @Test
  void theKillSwitchLeavesAnHonestWarnOnlyLabel() {
    VerificationPolicy policy =
        NodeBootstrap.snapshotVerificationPolicy(
            true,
            PREPROD,
            false,
            false,
            EnforcementPosture.resolvePinnedSnapshotRoots(true, "false"));
    assertEquals(
        VerificationPolicy.WARN_ONLY,
        policy,
        "an explicit pin opt-out keeps the boot working under the honest weaker label");
  }

  @Test
  void aPinnedProducerIsStillStrict() {
    assertEquals(
        VerificationPolicy.STRICT,
        NodeBootstrap.snapshotVerificationPolicy(true, PREPROD, false, false, enforcePin()));
  }

  @Test
  void aPinnedFollowerIsStillStrict() {
    assertEquals(
        VerificationPolicy.STRICT,
        NodeBootstrap.snapshotVerificationPolicy(false, PREPROD, false, false, enforcePin()));
  }

  @Test
  void theInsecureOverrideRefusalStillKeysOnTheProtectedRole() {
    // The --insecure-snapshot guard is role-based, not pin-based: an unpinned producer still
    // cannot take the dev override without the explicit environment allow.
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () ->
                NodeBootstrap.snapshotVerificationPolicy(true, PREPROD, true, false, monitorPin()));
    assertTrue(e.getMessage().contains("BEAN_ALLOW_INSECURE_PUBLIC_PRODUCER_SNAPSHOT"));
  }

  @Test
  void theBannerRowNamesWarnOnlyAndUnpinnedRootsForTheMonitorProducer() {
    VerificationPolicy policy =
        NodeBootstrap.snapshotVerificationPolicy(true, PREPROD, false, false, monitorPin());
    String row =
        EnforcementPosture.snapshotRow(
            policy, true, NodeBootstrap.pinnedSnapshotNetwork(PREPROD, monitorPin()), true);
    assertTrue(row.contains("WARN_ONLY"), row);
    assertTrue(row.contains("roots not pinned"), row);
  }
}
