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
package com.zw3rk.bean.wallet.vault;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for {@link AtomicFiles} — the crash-safe write / bounded read helper that backs the wallet
 * vault (finding D5 / KEY-02). The key property: a write that fails partway must never destroy the
 * prior file (direct truncate-in-place does).
 */
final class AtomicFilesTest {

  private static boolean posix() {
    return FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
  }

  @Test
  void writeAtomicRoundTrips(@TempDir Path dir) throws IOException {
    Path target = dir.resolve("data.bin");
    byte[] payload = "hello vault".getBytes(StandardCharsets.UTF_8);

    AtomicFiles.writeAtomic(target, out -> out.write(payload));

    assertArrayEquals(payload, Files.readAllBytes(target));
  }

  @Test
  void aFaultDuringWriteLeavesThePriorFileIntact(@TempDir Path dir) throws IOException {
    Path target = dir.resolve("data.bin");
    byte[] prior = "PRIOR-GOOD-CONTENT".getBytes(StandardCharsets.UTF_8);
    AtomicFiles.writeAtomic(target, out -> out.write(prior));

    // A writer that emits some bytes and then fails — mimics a crash / disk error mid-save.
    assertThrows(
        IOException.class,
        () ->
            AtomicFiles.writeAtomic(
                target,
                out -> {
                  out.write("HALF-WRITTEN".getBytes(StandardCharsets.UTF_8));
                  throw new IOException("simulated disk error");
                }));

    // The atomic contract: the prior file is untouched and still readable.
    assertArrayEquals(prior, Files.readAllBytes(target), "prior file must survive a failed write");
  }

  @Test
  void aFaultDuringWriteLeavesNoStrayTempFiles(@TempDir Path dir) throws IOException {
    Path target = dir.resolve("data.bin");
    AtomicFiles.writeAtomic(target, out -> out.write(new byte[] {1, 2, 3}));

    assertThrows(
        IOException.class,
        () ->
            AtomicFiles.writeAtomic(
                target,
                out -> {
                  throw new IOException("boom");
                }));

    try (Stream<Path> entries = Files.list(dir)) {
      long strays = entries.filter(p -> p.getFileName().toString().contains(".tmp")).count();
      assertEquals(0, strays, "no leftover temp files after a failed write");
    }
  }

  @Test
  void writeAtomicSetsOwnerOnlyPermissions(@TempDir Path dir) throws IOException {
    Assumptions.assumeTrue(posix(), "POSIX permissions required");
    Path target = dir.resolve("secret.bin");

    AtomicFiles.writeAtomic(target, out -> out.write(new byte[] {9, 9, 9}));

    Set<PosixFilePermission> perms = Files.getPosixFilePermissions(target);
    assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), perms);
  }

  @Test
  void readBoundedRejectsOversizeBeforeReading(@TempDir Path dir) throws IOException {
    Path file = dir.resolve("big.bin");
    Files.write(file, new byte[2048]);

    assertThrows(IOException.class, () -> AtomicFiles.readBounded(file, 1024));
  }

  @Test
  void readBoundedReturnsContentWithinTheBound(@TempDir Path dir) throws IOException {
    Path file = dir.resolve("ok.bin");
    byte[] payload = "within bound".getBytes(StandardCharsets.UTF_8);
    Files.write(file, payload);

    assertArrayEquals(payload, AtomicFiles.readBounded(file, 1024));
  }

  @Test
  void writeAtomicKeepsARecoverablePriorVersion(@TempDir Path dir) throws IOException {
    Path target = dir.resolve("data.bin");
    byte[] v1 = "VERSION-ONE".getBytes(StandardCharsets.UTF_8);
    byte[] v2 = "VERSION-TWO".getBytes(StandardCharsets.UTF_8);

    AtomicFiles.writeAtomic(target, out -> out.write(v1));
    AtomicFiles.writeAtomic(target, out -> out.write(v2));

    Path backup = AtomicFiles.backupPath(target);
    assertTrue(Files.exists(backup), "a recoverable prior version must exist after re-save");
    assertArrayEquals(v1, Files.readAllBytes(backup), "backup holds the previous content");
    assertArrayEquals(v2, Files.readAllBytes(target), "target holds the new content");
  }
}
