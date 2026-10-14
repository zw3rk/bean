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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.MithrilSnapshotVerification.VerificationPolicy;
import com.zw3rk.bean.node.mithril.MithrilVerificationException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>F4</b> (work order points 2 and 3): a STRICT snapshot boot that refuses an incomplete Mithril
 * layout must say which files are missing and how to fetch a complete one. Before, it named one
 * missing file per boot attempt, and every Mithril refusal told the operator to run {@code make
 * snapshot}, a target this repository's {@code Makefile} does not have. The real tool is the {@code
 * downloadSnapshot} task ({@code node-app/build.gradle.kts}, {@code SnapshotMain}).
 *
 * <p>No cardano-ledger rule governs this: Mithril snapshot trust is outside the ledger. The only
 * Mithril code in cardano-ledger {@code a8202cd7f3} and in {@code cardano-ledger-conway-1.22.1.0}
 * is {@code scripts/mithril-download.sh} (identical in both trees), which fetches with {@code
 * mithril-client} and a genesis key taken from Mithril's own configuration ({@code :68}).
 */
final class Regression_f4_strict_snapshot_refusal_is_actionable {

  private static final String FETCH = "gradle :node-app:downloadSnapshot";
  private static final List<String> ARTIFACTS =
      List.of(
          "ancillary_manifest.json",
          "ancillary.vkey",
          "certificate-chain.json",
          "genesis.vkey",
          "cardano-database-digests.json");

  @Test
  void aStrictRefusalNamesEveryMissingTrustFileAndTheFetchCommand(@TempDir Path dir)
      throws Exception {
    Path ledger = stateOnly(dir);

    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () -> MithrilSnapshotVerification.verify(ledger, null, VerificationPolicy.STRICT));

    for (String artifact : ARTIFACTS) {
      assertTrue(e.getMessage().contains(artifact), artifact + " is named: " + e.getMessage());
    }
    assertTrue(e.getMessage().contains(ledger.toString()), "where it looked: " + e.getMessage());
    assertTrue(e.getMessage().contains(FETCH), e.getMessage());
    assertFalse(e.getMessage().contains("make snapshot"), e.getMessage());
  }

  @Test
  void aStrictRefusalOnAPinnedNetworkNamesThatNetworkInTheCommand(@TempDir Path dir)
      throws Exception {
    Path ledger = stateOnly(dir);

    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () ->
                MithrilSnapshotVerification.verify(
                    ledger, null, VerificationPolicy.STRICT, "preview"));

    assertTrue(
        e.getMessage().contains(FETCH + " -PsnapshotArgs=\"--network preview --db <dir>\""),
        e.getMessage());
  }

  @Test
  void onlyTheFilesThatAreMissingAreNamed(@TempDir Path dir) throws Exception {
    Path ledger = MithrilTestLayout.write(dir);
    Files.delete(dir.resolve("certificate-chain.json"));
    Files.delete(dir.resolve("cardano-database-digests.json"));

    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () -> MithrilSnapshotVerification.verify(ledger, null, VerificationPolicy.STRICT));

    assertTrue(e.getMessage().contains("certificate-chain.json"), e.getMessage());
    assertTrue(e.getMessage().contains("cardano-database-digests.json"), e.getMessage());
    assertFalse(e.getMessage().contains("no ancillary_manifest.json"), e.getMessage());
    assertFalse(e.getMessage().contains("no genesis.vkey"), e.getMessage());
  }

  @Test
  void theMissingGenesisKeyRefusalGivesTheRealCommand(@TempDir Path dir) throws Exception {
    Path ledger = MithrilTestLayout.write(dir);
    Files.delete(dir.resolve("genesis.vkey"));

    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () -> MithrilSnapshotVerification.verify(ledger, null, VerificationPolicy.WARN_ONLY));

    assertTrue(e.getMessage().contains("genesis vkey"), e.getMessage());
    assertTrue(e.getMessage().contains(FETCH), e.getMessage());
    assertFalse(e.getMessage().contains("make snapshot"), e.getMessage());
  }

  @Test
  void theDigestMismatchRefusalGivesTheRealCommand(@TempDir Path dir) throws Exception {
    Path ledger = MithrilTestLayout.write(dir);
    Files.writeString(
        dir.resolve("cardano-database-digests.json"),
        "[{\"immutable_file_name\":\"00041.chunk\",\"digest\":\"" + "d".repeat(64) + "\"}]");

    MithrilVerificationException e =
        assertThrows(
            MithrilVerificationException.class,
            () -> MithrilSnapshotVerification.verify(ledger, null, VerificationPolicy.STRICT));

    assertTrue(e.getMessage().contains("cardano_database_merkle_root"), e.getMessage());
    assertTrue(e.getMessage().contains(FETCH), e.getMessage());
    assertFalse(e.getMessage().contains("make snapshot"), e.getMessage());
  }

  @Test
  void theBannerWarningGivesTheRealCommand() {
    String row = EnforcementPosture.snapshotRow(VerificationPolicy.WARN_ONLY, true, null, false);

    assertTrue(row.contains("⚠ SNAPSHOT"), row);
    assertTrue(row.contains(FETCH), row);
    assertFalse(row.contains("make snapshot"), row);
  }

  @Test
  void theCommandTheMessagesNameExists() throws Exception {
    // Gradle runs a module's tests in the module directory.
    String build = Files.readString(Path.of("build.gradle.kts"));
    assertTrue(build.contains("tasks.register<JavaExec>(\"downloadSnapshot\")"), "the task");
    assertTrue(build.contains("com.zw3rk.bean.node.SnapshotMain"), "its main class");
    assertTrue(build.contains("snapshotArgs"), "its argument property");
  }

  // --- the valid neighbours: what must keep passing ----------------------------------------------

  @Test
  void aCompleteLayoutIsNotRefusedForAMissingFile(@TempDir Path dir) throws Exception {
    Path ledger = MithrilTestLayout.write(dir);

    var verified =
        assertDoesNotThrow(
            () -> MithrilSnapshotVerification.verify(ledger, null, VerificationPolicy.STRICT));

    assertTrue(verified.authenticated());
  }

  @Test
  void aDigestsListReachedThroughALinkIsNotRefusedAsMissing(@TempDir Path dir) throws Exception {
    // The digests binding reads the file through a symbolic link; the completeness check before it
    // must not call such a file missing, or STRICT would refuse a layout it accepted before.
    Path ledger = MithrilTestLayout.write(dir.resolve("db"));
    Path digests = dir.resolve("db/cardano-database-digests.json");
    Path shared = Files.move(digests, dir.resolve("shared-digests.json"));
    Files.createSymbolicLink(digests, shared);

    var verified =
        assertDoesNotThrow(
            () -> MithrilSnapshotVerification.verify(ledger, null, VerificationPolicy.STRICT));

    assertTrue(verified.authenticated());
  }

  @Test
  void warnOnlyStillLoadsAnIncompleteLayout(@TempDir Path dir) throws Exception {
    Path ledger = MithrilTestLayout.write(dir);
    Files.delete(dir.resolve("certificate-chain.json"));
    Files.delete(dir.resolve("genesis.vkey"));
    Files.delete(dir.resolve("cardano-database-digests.json"));

    var verified =
        assertDoesNotThrow(
            () -> MithrilSnapshotVerification.verify(ledger, null, VerificationPolicy.WARN_ONLY));

    assertTrue(verified.authenticated(), "the signed manifest still verifies");
  }

  private static Path stateOnly(Path base) throws Exception {
    Path ledger = Files.createDirectories(base.resolve("ledger/42"));
    Files.write(ledger.resolve("state"), MithrilTestLayout.AT_ORIGIN_STATE);
    Files.writeString(ledger.resolve("tables"), "TABLES");
    return ledger;
  }
}
