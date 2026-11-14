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
package com.zw3rk.bean.diagnostics.snapshot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

final class RealDbSoakRunnerTest {

  private static final Path REPOSITORY_SOURCE =
      Path.of(
          "node-diagnostics",
          "src",
          "main",
          "java",
          "com",
          "zw3rk",
          "bean",
          "diagnostics",
          "snapshot",
          "RealDbSoakRunner.java");
  private static final Path PROJECT_SOURCE =
      Path.of(
          "src",
          "main",
          "java",
          "com",
          "zw3rk",
          "bean",
          "diagnostics",
          "snapshot",
          "RealDbSoakRunner.java");

  @Test
  void adaptsInternalBoxedSlotToJdkOnlyObserverValue() {
    assertTrue(RealDbSoakRunner.toOptionalLong(Optional.empty()).isEmpty());
    assertEquals(42, RealDbSoakRunner.toOptionalLong(Optional.of(42L)).orElseThrow());
  }

  /**
   * HC74: the operator's real immutable store is opened read-only (the writable constructor
   * migrates legacy files, creates segment 0 on an empty store and republishes the index on close).
   * The module has no end-to-end store fixture, so this pins the open site and the read-only open's
   * no-write behaviour on an empty store.
   */
  @Test
  void opensTheOperatorsImmutableStoreReadOnly(@org.junit.jupiter.api.io.TempDir Path dir)
      throws Exception {
    String source = Files.readString(sourceFile());
    assertTrue(contains(source, "\\bImmutableDb\\s*\\.\\s*openReadOnly\\s*\\("), "read-only open");
    assertFalse(contains(source, "\\bnew\\s+ImmutableDb\\s*\\("), "no writable open");

    org.junit.jupiter.api.Assertions.assertThrows(
        com.zw3rk.bean.storage.StorageException.class,
        () -> com.zw3rk.bean.storage.ImmutableDb.openReadOnly(dir, 1_000_000_000L),
        "an empty store is refused, not initialised");
    try (var listing = Files.list(dir)) {
      assertEquals(
          0, listing.count(), "the refused read-only open of an empty store created nothing");
    }
  }

  @Test
  void scratchCleanupStreamsPostOrderWithoutMaterializingThePathTree() throws Exception {
    String source = Files.readString(sourceFile());
    String cleanup = method(source, "private static void deleteScratch");

    assertTrue(contains(cleanup, "\\bFiles\\s*\\.\\s*walkFileTree\\s*\\("), cleanup);
    assertTrue(contains(cleanup, "\\bnew\\s+SimpleFileVisitor\\s*<>\\s*\\("), cleanup);
    assertTrue(contains(cleanup, "\\bvisitFile\\s*\\("), cleanup);
    assertTrue(contains(cleanup, "\\bpostVisitDirectory\\s*\\("), cleanup);
    assertTrue(contains(cleanup, "\\bFiles\\s*\\.\\s*delete\\s*\\(\\s*file\\s*\\)"), cleanup);
    assertTrue(contains(cleanup, "\\bFiles\\s*\\.\\s*delete\\s*\\(\\s*directory\\s*\\)"), cleanup);

    assertFalse(contains(cleanup, "\\bFiles\\s*\\.\\s*walk\\s*\\("), cleanup);
    assertFalse(contains(cleanup, "\\.\\s*sorted\\s*\\("), cleanup);
    assertFalse(contains(cleanup, "\\.\\s*toList\\s*\\("), cleanup);
  }

  /**
   * WS50: the live node seeds both DRep-delegation indexes with the served pparams' protocol major
   * before any certificate fold (StatefulValidationWiring#drepMajorAtBoot,
   * LedgerStage#armSettledPair) -- otherwise both default to the Conway-genesis major (9)
   * regardless of the snapshot's real era. This soak built its fresh and settled tracker pairs
   * straight from the snapshot with no such seed (WS39 flagged it: "Fresh and settled agree with
   * each other, so the soak does not diverge, but it does not represent a PV10 network"). A real
   * boot exercise needs an immutable-db + snapshot bundle this module does not fixture for unit
   * tests, so this pins the wiring the same way {@code scratchCleanupStreamsPostOrder…} above pins
   * {@code deleteScratch}'s shape: both tracker pairs are seeded before the engine folds.
   */
  @Test
  void seedsTheDrepDelegationProtocolMajorForBothTrackerPairsBeforeTheEngineRuns()
      throws Exception {
    String source = Files.readString(sourceFile());
    String runChecked = method(source, "private static RealDbSoakResult runChecked");
    int freshSeedAt = indexOfOrThrow(runChecked, "seedDrepDelegationMajor(freshGovernance");
    int settledSeedAt = indexOfOrThrow(runChecked, "seedDrepDelegationMajor(settledGovernance");
    int engineRunAt = indexOfOrThrow(runChecked, "LedgerCheckpointSoakEngine.run(");

    assertTrue(contains(runChecked, "seedDrepDelegationMajor\\(freshGovernance,\\s*freshSigma"));
    assertTrue(
        contains(runChecked, "seedDrepDelegationMajor\\(settledGovernance,\\s*settledSigma"));
    assertTrue(freshSeedAt < engineRunAt, "the fresh pair must be seeded before the fold runs");
    assertTrue(settledSeedAt < engineRunAt, "the settled pair must be seeded before the fold runs");
  }

  /**
   * WS50: the seed itself must read the SERVED pparams' major (the same source {@code
   * GovernanceBoot#enactedProtocolMajor} / {@code drepMajorAtBoot} read at a snapshot boot) and
   * apply it through the same two calls {@code LedgerStage#armSettledPair} makes -- not a fresh
   * default.
   */
  @Test
  void drepDelegationMajorSeedUsesTheServedMajorAndTheLiveNodesTwoCalls() throws Exception {
    String source = Files.readString(sourceFile());
    String seed = method(source, "private static void seedDrepDelegationMajor");

    assertTrue(contains(seed, "\\bEnact\\s*\\.\\s*protocolVersionOf\\s*\\("), seed);
    assertTrue(contains(seed, "\\.\\s*seedProtocolMajor\\s*\\("), seed);
    assertTrue(contains(seed, "\\.\\s*setDRepDelegationProtocolMajor\\s*\\("), seed);
    assertTrue(contains(seed, "\\.\\s*registeredDReps\\s*\\(\\s*\\)"), seed);
  }

  private static int indexOfOrThrow(String source, String needle) {
    int at = source.indexOf(needle);
    if (at < 0) {
      throw new IllegalStateException("not found: " + needle);
    }
    return at;
  }

  private static Path sourceFile() {
    return List.of(REPOSITORY_SOURCE, PROJECT_SOURCE).stream()
        .filter(Files::isRegularFile)
        .findFirst()
        .orElseThrow(
            () ->
                new IllegalStateException(
                    "RealDbSoakRunner source not found at "
                        + REPOSITORY_SOURCE
                        + " or "
                        + PROJECT_SOURCE));
  }

  private static boolean contains(String source, String regex) {
    return Pattern.compile(regex).matcher(source).find();
  }

  private static String method(String source, String signature) {
    int start = source.indexOf(signature);
    if (start < 0) {
      throw new IllegalStateException("method signature not found: " + signature);
    }
    int openingBrace = source.indexOf('{', start);
    if (openingBrace < 0) {
      throw new IllegalStateException("method body not found: " + signature);
    }
    int depth = 0;
    for (int i = openingBrace; i < source.length(); i++) {
      char c = source.charAt(i);
      if (c == '{') {
        depth++;
      } else if (c == '}' && --depth == 0) {
        return source.substring(start, i + 1);
      }
    }
    throw new IllegalStateException("unterminated method body: " + signature);
  }
}
