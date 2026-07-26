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
package com.zw3rk.bean.diagnostics;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class CheckpointDiagnosticsTest {

  @Test
  void snapshotOwnsAllMutableInputs() {
    byte[] hash = bytes(32, 1);
    byte[] ledger = bytes(5, 2);
    byte[] governance = bytes(7, 3);

    CheckpointDiagnostics.Snapshot snapshot =
        new CheckpointDiagnostics.Snapshot(42, hash, ledger, governance);
    hash[0] = 99;
    ledger[0] = 99;
    governance[0] = 99;
    snapshot.hash()[1] = 99;
    snapshot.ledgerState()[1] = 99;
    snapshot.governance()[1] = 99;

    assertArrayEquals(bytes(32, 1), snapshot.hash());
    assertArrayEquals(bytes(5, 2), snapshot.ledgerState());
    assertArrayEquals(bytes(7, 3), snapshot.governance());
  }

  @Test
  void validatesTheJdkBoundary() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new CheckpointDiagnostics.Snapshot(-1, new byte[32], new byte[0], new byte[0]));
    assertThrows(
        IllegalArgumentException.class,
        () -> new CheckpointDiagnostics.Snapshot(0, new byte[31], new byte[0], new byte[0]));
    assertThrows(
        NullPointerException.class,
        () -> new CheckpointDiagnostics.Snapshot(0, new byte[32], null, new byte[0]));
  }

  @Test
  void writesAndLoadsThroughTheFacade(@TempDir Path dir) throws Exception {
    CheckpointDiagnostics.Snapshot expected =
        new CheckpointDiagnostics.Snapshot(123, bytes(32, 4), bytes(12, 5), bytes(8, 6));

    CheckpointDiagnostics.write(dir, expected);
    CheckpointDiagnostics.Snapshot actual = CheckpointDiagnostics.load(dir).orElseThrow();

    assertEquals(expected.slot(), actual.slot());
    assertArrayEquals(expected.hash(), actual.hash());
    assertArrayEquals(expected.ledgerState(), actual.ledgerState());
    assertArrayEquals(expected.governance(), actual.governance());
  }

  @Test
  void missingAndCorruptCheckpointsAreAbsent(@TempDir Path dir) throws Exception {
    assertTrue(CheckpointDiagnostics.load(dir).isEmpty());

    Files.write(dir.resolve("ledger-checkpoint"), new byte[] {1, 2, 3});

    assertTrue(CheckpointDiagnostics.load(dir).isEmpty());
  }

  @Test
  void reportsEqualDifferentAndPrefixByteSequences() {
    CheckpointDiagnostics.ByteDiff equal =
        CheckpointDiagnostics.compare(new byte[] {1, 2}, new byte[] {1, 2});
    assertTrue(equal.identical());
    assertEquals(-1, equal.firstDifference());

    CheckpointDiagnostics.ByteDiff different =
        CheckpointDiagnostics.compare(new byte[] {1, 2, 3}, new byte[] {1, 9, 3});
    assertFalse(different.identical());
    assertEquals(1, different.firstDifference());
    assertEquals(3, different.expectedBytes());
    assertEquals(3, different.actualBytes());

    CheckpointDiagnostics.ByteDiff prefix =
        CheckpointDiagnostics.compare(new byte[] {1, 2}, new byte[] {1, 2, 3});
    assertFalse(prefix.identical());
    assertEquals(2, prefix.firstDifference());
  }

  @Test
  void realDbSoakRejectsUnboundedRequestsAndFailsClosedForMissingInputs(@TempDir Path dir) {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new CheckpointDiagnostics.RealDbSoakRequest(
                dir.resolve("immutable"),
                dir.resolve("snapshot"),
                "preprod",
                dir.resolve("work"),
                0,
                1024,
                1024,
                100,
                1024,
                100,
                1,
                1,
                1,
                false));

    var request =
        new CheckpointDiagnostics.RealDbSoakRequest(
            dir.resolve("immutable"),
            dir.resolve("snapshot"),
            "preprod",
            dir.resolve("work"),
            2160,
            1024,
            1024,
            100,
            1024,
            100,
            1,
            2,
            3,
            false);
    var output = new ByteArrayOutputStream();
    var result = CheckpointDiagnostics.runRealDbSoak(request, new PrintStream(output));

    assertFalse(result.clean());
    assertEquals(CheckpointDiagnostics.RealDbSoakStatus.SETUP_ERROR, result.status());
    assertEquals(2, result.legacyExitCode());
    assertTrue(result.detail().contains("missing"));
    assertEquals(0, result.blocksFolded());
  }

  @Test
  void realDbSoakStatusDerivesCleanAndLegacyExitCode() {
    var clean = result(CheckpointDiagnostics.RealDbSoakStatus.CLEAN);
    var diverged = result(CheckpointDiagnostics.RealDbSoakStatus.DIVERGED);
    var setupError = result(CheckpointDiagnostics.RealDbSoakStatus.SETUP_ERROR);

    assertTrue(clean.clean());
    assertEquals(0, clean.legacyExitCode());
    assertFalse(diverged.clean());
    assertEquals(1, diverged.legacyExitCode());
    assertFalse(setupError.clean());
    assertEquals(2, setupError.legacyExitCode());
  }

  @Test
  void realDbSoakProgressEventsAreValidatedAndJdkShaped(@TempDir Path dir) {
    var snapshot = new CheckpointDiagnostics.SnapshotLoaded(42, 7, dir.resolve("tables"));
    var frontier = new CheckpointDiagnostics.ImmutableFrontier(3, OptionalLong.of(43), 99, 8);
    var config = new CheckpointDiagnostics.SoakConfiguration(2, 6);
    var completed = new CheckpointDiagnostics.FoldCompleted(123);
    var unwritten =
        new CheckpointDiagnostics.SettledWriter(OptionalLong.empty(), true, true, "", "");

    assertEquals(dir.resolve("tables").toAbsolutePath(), snapshot.tablesFile());
    assertEquals(43, frontier.earliestSlot().orElseThrow());
    assertEquals(2, config.boundaryStride());
    assertEquals(123, completed.elapsedNanos());
    assertTrue(unwritten.writtenSlot().isEmpty());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new CheckpointDiagnostics.SettledWriter(
                OptionalLong.empty(), false, true, "different", ""));
  }

  @Test
  void realDbSoakAcceptsLeiosAndValidatesEveryInputCeiling(@TempDir Path dir) {
    var leios =
        new CheckpointDiagnostics.RealDbSoakRequest(
            dir.resolve("immutable"),
            dir.resolve("snapshot"),
            " LEIOS ",
            dir.resolve("work"),
            1,
            1024,
            2048,
            10,
            4096,
            100,
            1,
            1,
            1,
            false);
    assertEquals("leios", leios.network());

    assertThrows(
        IllegalArgumentException.class,
        () ->
            new CheckpointDiagnostics.RealDbSoakRequest(
                dir.resolve("immutable"),
                dir.resolve("snapshot"),
                "preview",
                dir.resolve("work"),
                1,
                0,
                2048,
                10,
                4096,
                100,
                1,
                1,
                1,
                false));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new CheckpointDiagnostics.RealDbSoakRequest(
                dir.resolve("immutable"),
                dir.resolve("snapshot"),
                "preview",
                dir.resolve("work"),
                1,
                1024,
                0,
                10,
                4096,
                100,
                1,
                1,
                1,
                false));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new CheckpointDiagnostics.RealDbSoakRequest(
                dir.resolve("immutable"),
                dir.resolve("snapshot"),
                "preview",
                dir.resolve("work"),
                1,
                1024,
                2048,
                0,
                4096,
                100,
                1,
                1,
                1,
                false));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new CheckpointDiagnostics.RealDbSoakRequest(
                dir.resolve("immutable"),
                dir.resolve("snapshot"),
                "preview",
                dir.resolve("work"),
                1,
                1024,
                2048,
                10,
                0,
                100,
                1,
                1,
                1,
                false));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new CheckpointDiagnostics.RealDbSoakRequest(
                dir.resolve("immutable"),
                dir.resolve("snapshot"),
                "preview",
                dir.resolve("work"),
                1,
                1024,
                2048,
                10,
                4096,
                0,
                1,
                1,
                1,
                false));
  }

  @Test
  void realDbSoakRejectsContainingOrContainedWorkTrees(@TempDir Path dir) {
    Path immutable = dir.resolve("immutable");
    Path snapshot = dir.resolve("snapshot");

    assertThrows(
        IllegalArgumentException.class,
        () -> request(immutable, snapshot, immutable.resolve("scratch")));
    assertThrows(
        IllegalArgumentException.class,
        () -> request(dir.resolve("work").resolve("immutable"), snapshot, dir.resolve("work")));
    assertThrows(
        IllegalArgumentException.class,
        () -> request(immutable, snapshot, snapshot.resolve("scratch")));
    assertThrows(
        IllegalArgumentException.class,
        () -> request(immutable, dir.resolve("work").resolve("snapshot"), dir.resolve("work")));
  }

  @Test
  void realDbSoakFailsClosedForExistingWorkSymlinkOrFile(@TempDir Path dir) throws Exception {
    Path immutable = Files.createDirectory(dir.resolve("immutable"));
    Path snapshot = Files.write(dir.resolve("snapshot"), new byte[] {1});
    Path target = Files.createDirectory(dir.resolve("target"));
    Path alias = Files.createSymbolicLink(dir.resolve("work-link"), target);

    var symlink =
        CheckpointDiagnostics.runRealDbSoak(
            request(immutable, snapshot, alias), new PrintStream(new ByteArrayOutputStream()));
    assertFalse(symlink.clean());
    assertTrue(symlink.detail().contains("work directory"));

    Path file = Files.write(dir.resolve("work-file"), new byte[] {1});
    var nonDirectory =
        CheckpointDiagnostics.runRealDbSoak(
            request(immutable, snapshot, file), new PrintStream(new ByteArrayOutputStream()));
    assertFalse(nonDirectory.clean());
    assertTrue(nonDirectory.detail().contains("work directory"));
  }

  @Test
  void realDbSoakRejectsWorkBelowAnInputThroughASymlinkedAncestor(@TempDir Path dir)
      throws Exception {
    Path immutable = Files.createDirectory(dir.resolve("immutable"));
    Path snapshot = Files.write(dir.resolve("snapshot"), new byte[] {1});
    Path alias = Files.createSymbolicLink(dir.resolve("immutable-alias"), immutable);
    Path disguisedWork = alias.resolve("scratch");

    var result =
        CheckpointDiagnostics.runRealDbSoak(
            request(immutable, snapshot, disguisedWork),
            new PrintStream(new ByteArrayOutputStream()));

    assertFalse(result.clean());
    assertTrue(result.detail().contains("separate real-path trees"));
    assertFalse(Files.exists(immutable.resolve("scratch")));
  }

  private static CheckpointDiagnostics.RealDbSoakRequest request(
      Path immutable, Path snapshot, Path work) {
    return new CheckpointDiagnostics.RealDbSoakRequest(
        immutable, snapshot, "preview", work, 1, 1024, 2048, 10, 4096, 100, 1, 1, 1, false);
  }

  private static CheckpointDiagnostics.RealDbSoakResult result(
      CheckpointDiagnostics.RealDbSoakStatus status) {
    return new CheckpointDiagnostics.RealDbSoakResult(
        status, status.name(), -1, -1, 0, 0, 0, 0, 0, 0, 0, 0, false, false);
  }

  private static byte[] bytes(int size, int start) {
    byte[] result = new byte[size];
    for (int i = 0; i < size; i++) {
      result[i] = (byte) (start + i);
    }
    return result;
  }
}
