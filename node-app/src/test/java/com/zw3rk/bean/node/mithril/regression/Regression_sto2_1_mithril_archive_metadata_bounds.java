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
package com.zw3rk.bean.node.mithril.regression;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.MithrilArchive;
import com.zw3rk.bean.node.mithril.MithrilArchive.ExtractLimits;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>STO2-1</b>: {@code MithrilArchive.extractTarZst} only charged regular-file payload bytes in
 * {@code boundedCopy}, so directory entries, zero-byte files and long PAX entry names never moved
 * {@code totalOut} toward the ratio floor or the total cap, and entry names had no length cap. A
 * hostile archive of millions of empty entries could exhaust heap or bypass the compression-ratio
 * guard. Every entry's tar/PAX header metadata is now charged against the total and ratio budgets,
 * and names longer than {@link MithrilArchive#MAX_ENTRY_NAME_CHARS} characters are refused.
 */
final class Regression_sto2_1_mithril_archive_metadata_bounds {

  private static void putFile(TarArchiveOutputStream tar, String name, byte[] data)
      throws IOException {
    TarArchiveEntry entry = new TarArchiveEntry(name);
    entry.setSize(data.length);
    tar.putArchiveEntry(entry);
    tar.write(data);
    tar.closeArchiveEntry();
  }

  private static void putDir(TarArchiveOutputStream tar, String name) throws IOException {
    tar.putArchiveEntry(new TarArchiveEntry(name.endsWith("/") ? name : name + "/"));
    tar.closeArchiveEntry();
  }

  private static byte[] tarZst(List<String> emptyNames) throws IOException {
    var bos = new ByteArrayOutputStream();
    try (var zstd = new ZstdCompressorOutputStream(bos);
        var tar = new TarArchiveOutputStream(zstd)) {
      tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU);
      for (String name : emptyNames) {
        putFile(tar, name, new byte[0]);
      }
    }
    return bos.toByteArray();
  }

  @Test
  void zeroByteEntriesAreChargedAgainstTheTotalBudget(@TempDir Path dir) throws IOException {
    List<String> names = new ArrayList<>();
    for (int i = 0; i < 3_000; i++) {
      names.add("z/" + String.format("%06d", i));
    }
    byte[] archive = tarZst(names);
    // Each zero-byte entry accounts ~520 header-metadata bytes, so 3_000 entries (~1.5 MiB)
    // must breach a 1 MiB total budget although the payload is empty. The ratio floor is
    // disabled (above any reachable total) so only the total cap discriminates.
    ExtractLimits limits =
        new ExtractLimits(1024L * 1024, 1L << 40, 1_000_000, 100, Long.MAX_VALUE);
    IOException e =
        assertThrows(
            IOException.class,
            () -> MithrilArchive.extractTarZst(new ByteArrayInputStream(archive), dir, limits),
            "zero-byte entries must still charge header metadata against the total budget");
    assertTrue(e.getMessage().contains("total decompressed budget"), e.getMessage());
  }

  @Test
  void anOverlongEntryNameIsRejected(@TempDir Path dir) throws IOException {
    // 1_027 chars in short components: legal per component, over the 1_024 budget.
    // (The budget is spelled as a literal here so this test also compiles pre-fix.)
    String name = "dd/".repeat(342) + "f";
    assertEquals(1027, name.length(), "test setup");
    byte[] archive = tarZst(List.of(name));
    ExtractLimits limits = new ExtractLimits(1L << 40, 1L << 40, 1_000_000, 100, Long.MAX_VALUE);
    IOException e =
        assertThrows(
            IOException.class,
            () -> MithrilArchive.extractTarZst(new ByteArrayInputStream(archive), dir, limits),
            "an entry name over the budget must be refused before extraction");
    assertTrue(e.getMessage().contains("entry-name budget"), e.getMessage());
  }

  @Test
  void smallArchiveWithAnEmptyFileAndDirectoryStillExtracts(@TempDir Path dir) throws IOException {
    // A legitimate shape — payload, an empty file and an explicit directory — must keep
    // extracting; metadata charging must not break it, and only regular files are returned.
    var bos = new ByteArrayOutputStream();
    try (var zstd = new ZstdCompressorOutputStream(bos);
        var tar = new TarArchiveOutputStream(zstd)) {
      tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU);
      putFile(tar, "doc/readme", "hello".getBytes(UTF_8));
      putFile(tar, "empty", new byte[0]);
      putDir(tar, "emptydir");
    }
    ExtractLimits limits = new ExtractLimits(1L << 40, 1L << 40, 1_000_000, 100, Long.MAX_VALUE);
    var written =
        assertDoesNotThrow(
            () -> MithrilArchive.extractTarZst(new ByteArrayInputStream(bos.toByteArray()), dir),
            "a small legitimate archive must still extract");
    assertEquals(Set.of("doc/readme", "empty"), new HashSet<>(written), "only regular files");
    assertEquals("hello", Files.readString(dir.resolve("doc/readme")));
    assertEquals(0, Files.size(dir.resolve("empty")));
    assertTrue(Files.isDirectory(dir.resolve("emptydir")));
  }
}
