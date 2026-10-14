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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.diagnostics.snapshot.SnapshotBundleLoader;
import com.zw3rk.bean.node.MithrilSnapshotVerification.VerificationPolicy;
import com.zw3rk.bean.node.mithril.MithrilVerificationException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>F4</b>: a public-network node booting from {@code --snapshot} under the enforce posture
 * verified the Mithril ancillary manifest and certificate chain against the {@code ancillary.vkey}
 * and {@code genesis.vkey} found beside the snapshot, because the pin on Bean's bundled roots
 * needed an explicit {@code -Dcardano.bean.snapshot-roots.enforce=true}. A snapshot whose manifest
 * and chain verify only under other keys placed beside it was loaded, by producers (STRICT,
 * unpinned) and followers (WARN_ONLY, unpinned) alike.
 *
 * <p>The owner ruled "count first, then flip" (2026-10-14); the count found 60 of 60 published
 * snapshots of mainnet, preprod and preview and node-1's snapshot accepted with the pin on, none
 * refused. So the pin is now the default under the enforce posture on a public network, and {@code
 * -Dcardano.bean.snapshot-roots.enforce=false} is the kill-switch.
 *
 * <p>Each case runs the boot's own resolution: {@code
 * EnforcementPosture.resolvePinnedSnapshotRoots} as {@code BootConfigStage} calls it (a {@code
 * null} override is the property unset), then {@code SnapshotBoot.snapshotVerificationPolicy} and
 * {@code SnapshotBoot.loadVerifiedSnapshot} as {@code StorageStage.open} calls them, on a complete
 * hand-built layout ({@link MithrilTestLayout}) whose keys are not Mithril's.
 *
 * <p>No cardano-ledger rule governs this: Mithril snapshot trust is outside the ledger. Upstream's
 * only Mithril code, {@code scripts/mithril-download.sh:55-72} (cardano-ledger {@code a8202cd7f3}
 * and {@code cardano-ledger-conway-1.22.1.0}, identical), takes the genesis key from Mithril's
 * configuration for the network ({@code :68}) and never from the snapshot directory.
 */
final class Regression_f4_pinned_snapshot_roots_default_on {

  private static final List<String> PUBLIC = List.of("mainnet", "preprod", "preview");

  @Test
  void underEnforceAPublicProducerRefusesASnapshotRootedInOtherKeys(@TempDir Path dir)
      throws Exception {
    Path ledger = MithrilTestLayout.write(dir);
    for (String network : PUBLIC) {
      MithrilVerificationException e =
          assertThrows(
              MithrilVerificationException.class, () -> boot(true, network, true, null, ledger));
      assertTrue(
          e.getMessage().contains("does not equal Bean's bundled " + network + " trust root"),
          network + ": " + e.getMessage());
    }
  }

  @Test
  void underEnforceAPublicFollowerRefusesASnapshotRootedInOtherKeys(@TempDir Path dir)
      throws Exception {
    Path ledger = MithrilTestLayout.write(dir);
    for (String network : PUBLIC) {
      MithrilVerificationException e =
          assertThrows(
              MithrilVerificationException.class, () -> boot(false, network, true, null, ledger));
      assertTrue(
          e.getMessage().contains("does not equal Bean's bundled " + network + " trust root"),
          network + ": " + e.getMessage());
    }
  }

  @Test
  void underEnforceAPublicFollowerRefusesAnIncompleteLayoutAndSaysWhatIsMissing(@TempDir Path dir)
      throws Exception {
    Path ledger = MithrilTestLayout.write(dir);
    Files.delete(dir.resolve("certificate-chain.json"));
    Files.delete(dir.resolve("cardano-database-digests.json"));

    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> boot(false, "preview", true, null, ledger));

    assertTrue(e.getMessage().contains("certificate-chain.json"), e.getMessage());
    assertTrue(e.getMessage().contains("cardano-database-digests.json"), e.getMessage());
    assertTrue(
        e.getMessage()
            .contains("gradle :node-app:downloadSnapshot -PsnapshotArgs=\"--network preview"),
        e.getMessage());
  }

  @Test
  void aTypoInTheKillSwitchDoesNotTurnThePinOff() {
    assertTrue(EnforcementPosture.resolvePinnedSnapshotRoots(true, null), "the default");
    assertTrue(EnforcementPosture.resolvePinnedSnapshotRoots(true, "true"));
    assertTrue(EnforcementPosture.resolvePinnedSnapshotRoots(true, "flase"), "fails closed");
    assertTrue(EnforcementPosture.resolvePinnedSnapshotRoots(true, ""), "fails closed");
    assertFalse(EnforcementPosture.resolvePinnedSnapshotRoots(true, "false"), "the kill-switch");
    assertFalse(EnforcementPosture.resolvePinnedSnapshotRoots(true, " FALSE "), "the kill-switch");
  }

  @Test
  void theBannerRowNamesThePinAndItsKillSwitch() {
    boolean pin = EnforcementPosture.resolvePinnedSnapshotRoots(true, null);
    long preprod = NetworkTarget.resolve("preprod").magic();
    VerificationPolicy policy =
        NodeBootstrap.snapshotVerificationPolicy(false, preprod, false, false, pin);

    String row =
        EnforcementPosture.snapshotRow(
            policy, true, NodeBootstrap.pinnedSnapshotNetwork(preprod, pin), true);

    assertTrue(row.contains("snapshot : STRICT"), row);
    assertTrue(row.contains("roots pinned (preprod)"), row);
    assertTrue(row.contains("-Dcardano.bean.snapshot-roots.enforce=false"), row);
  }

  @Test
  void anInsecureOverrideRowDoesNotClaimPinnedRoots() {
    String row =
        EnforcementPosture.snapshotRow(
            VerificationPolicy.INSECURE_DEV_OVERRIDE, true, "preprod", false);

    assertFalse(row.contains("roots pinned"), "nothing was compared: " + row);
    assertTrue(row.contains("roots not checked"), row);
    assertTrue(row.contains("--insecure-snapshot skipped verification"), row);
  }

  // --- the valid neighbours: what must keep passing ----------------------------------------------

  @Test
  void theKillSwitchRestoresTheUnpinnedBoot(@TempDir Path dir) throws Exception {
    Path ledger = MithrilTestLayout.write(dir);

    assertTrue(boot(true, "preprod", true, "false", ledger).verifiedBundle().authenticated());
    assertTrue(boot(false, "preprod", true, "false", ledger).verifiedBundle().authenticated());
    String row =
        EnforcementPosture.snapshotRow(
            VerificationPolicy.WARN_ONLY,
            true,
            NodeBootstrap.pinnedSnapshotNetwork(
                1L, EnforcementPosture.resolvePinnedSnapshotRoots(true, "false")),
            false);
    assertTrue(row.contains("roots not pinned"), row);
    assertTrue(row.contains("⚠ SNAPSHOT"), row);
  }

  @Test
  void theMonitorPostureLeavesThePinOff(@TempDir Path dir) throws Exception {
    Path ledger = MithrilTestLayout.write(dir);

    assertFalse(EnforcementPosture.resolvePinnedSnapshotRoots(false, null));
    assertFalse(EnforcementPosture.resolvePinnedSnapshotRoots(false, "true"));
    assertTrue(boot(true, "mainnet", false, null, ledger).verifiedBundle().authenticated());
  }

  @Test
  void aNetworkWithNoBundledRootIsNotPinned(@TempDir Path dir) throws Exception {
    Path ledger = MithrilTestLayout.write(dir);
    boolean pin = EnforcementPosture.resolvePinnedSnapshotRoots(true, null);

    assertNull(NodeBootstrap.pinnedSnapshotNetwork(164L, pin), "Leios testnet");
    assertNull(NodeBootstrap.pinnedSnapshotNetwork(42L, pin), "a devnet");
    assertEquals(
        VerificationPolicy.WARN_ONLY,
        SnapshotBoot.snapshotVerificationPolicy(false, NetworkTarget.resolve("leios"), false, pin));
    assertTrue(boot(true, "leios", true, null, ledger).verifiedBundle().authenticated());
  }

  /**
   * The boot's resolution and load, as {@code BootConfigStage} and {@code StorageStage.open} run
   * them, with no {@code BEAN_ALLOW_INSECURE_PUBLIC_PRODUCER_SNAPSHOT} and no {@code
   * --insecure-snapshot}.
   *
   * @param override the {@code cardano.bean.snapshot-roots.enforce} value, {@code null} when unset
   */
  private static SnapshotBundleLoader.Bundle boot(
      boolean producer, String network, boolean enforce, String override, Path ledger)
      throws Exception {
    boolean pin = EnforcementPosture.resolvePinnedSnapshotRoots(enforce, override);
    NetworkTarget target = NetworkTarget.resolve(network);
    VerificationPolicy policy =
        SnapshotBoot.snapshotVerificationPolicy(producer, target, false, pin);
    return SnapshotBoot.loadVerifiedSnapshot(policy, target, pin, ledger, null);
  }
}
