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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.MithrilSnapshotVerification.VerificationPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>CON-10</b>: a block producer booting on a public network with {@code
 * BEAN_ENFORCE_VALIDATION=0} resolved {@code VerificationPolicy.STRICT} while {@code
 * pinnedSnapshotNetwork} was {@code null}, so {@code requirePinnedRoot} no-op'd and the boot
 * verified the snapshot against the {@code genesis.vkey}/{@code ancillary.vkey} files co-located in
 * the untrusted snapshot directory — self-authenticating TOFU under a clean STRICT badge.
 *
 * <p>The policy stays STRICT (no downgrade to WARN_ONLY: the layout is still enforced), but an
 * unpinned STRICT pass is now labelled TOFU — a warning line on the posture banner and a WARNING
 * (not a clean INFO) verification log — while a pinned STRICT boot stays clean.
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
  void aPublicProducerStaysStrictEvenWhenThePinIsOff() {
    // CON-10 is a labelling fix, not a policy downgrade: the layout stays enforced.
    assertEquals(
        VerificationPolicy.STRICT,
        NodeBootstrap.snapshotVerificationPolicy(true, PREPROD, false, false, monitorPin()),
        "CON-10: an unpinned public producer must stay STRICT (downgrading to WARN_ONLY would"
            + " let a producer with a missing manifest boot unverified)");
  }

  @Test
  void anUnpinnedStrictBannerWarnsTofu() {
    VerificationPolicy policy =
        NodeBootstrap.snapshotVerificationPolicy(true, PREPROD, false, false, monitorPin());
    String row =
        EnforcementPosture.snapshotRow(
            policy, true, NodeBootstrap.pinnedSnapshotNetwork(PREPROD, monitorPin()), true);
    assertTrue(row.contains("snapshot : STRICT"), row);
    assertTrue(row.contains("loaded verified"), row);
    assertTrue(
        row.contains(
            "⚠ SNAPSHOT: STRICT policy verified against on-disk vkey files only"
                + " (TOFU — bundled trust roots not pinned)."),
        row);
  }

  @Test
  void aPinnedStrictBannerStaysClean() {
    VerificationPolicy policy =
        NodeBootstrap.snapshotVerificationPolicy(true, PREPROD, false, false, enforcePin());
    assertEquals(VerificationPolicy.STRICT, policy);
    String row =
        EnforcementPosture.snapshotRow(
            policy, true, NodeBootstrap.pinnedSnapshotNetwork(PREPROD, enforcePin()), true);
    assertTrue(row.contains("snapshot : STRICT"), row);
    assertTrue(row.contains("roots pinned (preprod)"), row);
    assertFalse(row.contains("⚠"), "a pinned STRICT pass carries no warning: " + row);
    assertFalse(row.contains("TOFU"), row);
  }

  @Test
  void anUnpinnedStrictBootStillRefusesAnIncompleteLayout(@TempDir Path dir) throws Exception {
    // (-) exploit: an attacker ships a snapshot dir with no trust artifacts; even unpinned,
    // STRICT must refuse before any byte is trusted.
    Path snapshot = dir.resolve("ledger");
    Files.createDirectory(snapshot);
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () -> MithrilSnapshotVerification.verify(snapshot, null, VerificationPolicy.STRICT));
    assertTrue(e.getMessage().contains("incomplete"), e.getMessage());
  }

  @Test
  void anUnpinnedStrictBootStillRefusesAnIncompleteLayoutWithExplicitNullPin(@TempDir Path dir)
      throws Exception {
    Path snapshot = dir.resolve("ledger");
    Files.createDirectory(snapshot);
    assertThrows(
        IllegalStateException.class,
        () -> MithrilSnapshotVerification.verify(snapshot, null, VerificationPolicy.STRICT, null));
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
  void theKillSwitchMovesAnOptedOutFollowerToWarnOnly() {
    VerificationPolicy policy =
        NodeBootstrap.snapshotVerificationPolicy(
            false,
            PREPROD,
            false,
            false,
            EnforcementPosture.resolvePinnedSnapshotRoots(true, "false"));
    assertEquals(
        VerificationPolicy.WARN_ONLY,
        policy,
        "an explicit pin opt-out keeps the follower boot working under the honest weaker label");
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
}
