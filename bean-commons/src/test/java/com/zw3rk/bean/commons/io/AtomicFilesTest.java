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
package com.zw3rk.bean.commons.io;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** Positive and negative tests for {@link AtomicFiles}. */
final class AtomicFilesTest {

  private static byte[] utf8(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  // --- write: positive -------------------------------------------------------------------------

  @Test
  void writesNewFileAtomically(@TempDir Path dir) throws IOException {
    Path target = dir.resolve("data.bin");
    AtomicFiles.write(target, utf8("hello"));
    assertArrayEquals(utf8("hello"), Files.readAllBytes(target));
    // No leftover temp files.
    assertFalse(anyTemp(dir), "temp files must be cleaned up");
  }

  @Test
  void overwriteKeepsRecoverablePriorBak(@TempDir Path dir) throws IOException {
    Path target = dir.resolve("data.bin");
    AtomicFiles.write(target, utf8("v1"));
    AtomicFiles.write(target, utf8("v2"));
    assertArrayEquals(utf8("v2"), Files.readAllBytes(target));
    Path bak = dir.resolve("data.bin.bak");
    assertTrue(Files.exists(bak), "a .bak of the prior version must exist");
    assertArrayEquals(utf8("v1"), Files.readAllBytes(bak));
  }

  @Test
  void createsMissingParentDirectories(@TempDir Path dir) throws IOException {
    Path target = dir.resolve("a/b/c/data.bin");
    AtomicFiles.write(target, utf8("nested"));
    assertArrayEquals(utf8("nested"), Files.readAllBytes(target));
  }

  @Test
  @EnabledOnOs({OS.LINUX, OS.MAC})
  void tempAndFinalFileAreOwnerOnly(@TempDir Path dir) throws IOException {
    Path target = dir.resolve("secret.bin");
    AtomicFiles.write(target, utf8("s3cr3t"));
    Set<PosixFilePermission> perms = Files.getPosixFilePermissions(target);
    // The atomic rename preserves the temp's owner-only permissions.
    assertFalse(perms.contains(PosixFilePermission.GROUP_READ));
    assertFalse(perms.contains(PosixFilePermission.OTHERS_READ));
    assertFalse(perms.contains(PosixFilePermission.OTHERS_WRITE));
  }

  // --- write: fault during write leaves prior file intact --------------------------------------

  @Test
  void faultDuringWriteLeavesPriorFileIntact(@TempDir Path dir) throws IOException {
    Path target = dir.resolve("data.bin");
    AtomicFiles.write(target, utf8("original"));

    IOException boom =
        assertThrows(
            IOException.class,
            () ->
                AtomicFiles.write(
                    target,
                    out -> {
                      out.write(utf8("partial"));
                      throw new IOException("simulated disk failure mid-write");
                    }));
    assertEquals("simulated disk failure mid-write", boom.getMessage());

    // The original content is completely intact.
    assertArrayEquals(utf8("original"), Files.readAllBytes(target));
    // The temp file was cleaned up.
    assertFalse(anyTemp(dir), "the failed temp must be removed");
  }

  @Test
  void faultWritingBrandNewFileLeavesNoTarget(@TempDir Path dir) throws IOException {
    Path target = dir.resolve("data.bin");
    assertThrows(
        IOException.class,
        () ->
            AtomicFiles.write(
                target,
                out -> {
                  throw new IOException("fail before any bytes");
                }));
    assertFalse(Files.exists(target), "no target should be created on a failed first write");
    assertFalse(anyTemp(dir));
  }

  // --- readBounded -----------------------------------------------------------------------------

  @Test
  void readBoundedReturnsContentUnderCap(@TempDir Path dir) throws IOException {
    Path target = dir.resolve("data.bin");
    AtomicFiles.write(target, utf8("small"));
    assertArrayEquals(utf8("small"), AtomicFiles.readBounded(target, 1024));
  }

  @Test
  void readBoundedAcceptsExactlyTheCap(@TempDir Path dir) throws IOException {
    Path target = dir.resolve("data.bin");
    AtomicFiles.write(target, new byte[10]);
    assertEquals(10, AtomicFiles.readBounded(target, 10).length);
  }

  @Test
  void readBoundedRejectsOversizeFile(@TempDir Path dir) throws IOException {
    Path target = dir.resolve("data.bin");
    AtomicFiles.write(target, new byte[100]);
    assertThrows(IOException.class, () -> AtomicFiles.readBounded(target, 99));
  }

  @Test
  void readBoundedRejectsNegativeOrHugeCap(@TempDir Path dir) throws IOException {
    Path target = dir.resolve("data.bin");
    AtomicFiles.write(target, utf8("x"));
    assertThrows(IllegalArgumentException.class, () -> AtomicFiles.readBounded(target, -1));
    assertThrows(
        IllegalArgumentException.class, () -> AtomicFiles.readBounded(target, Integer.MAX_VALUE));
  }

  @Test
  void readBoundedThrowsForMissingFile(@TempDir Path dir) {
    assertThrows(IOException.class, () -> AtomicFiles.readBounded(dir.resolve("nope"), 10));
  }

  private static boolean anyTemp(Path dir) throws IOException {
    try (var stream = Files.list(dir)) {
      return stream.anyMatch(p -> p.getFileName().toString().contains(".tmp"));
    }
  }
}
