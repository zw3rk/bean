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
package com.zw3rk.bean.node.mithril;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD20 / ZD86 / ZD194: PAX header bytes and retained names are charged against the extraction
 * budgets, on both the directory and the single-entry (digests) extractors.
 */
final class Regression_zd20_archive_metadata_budget {

  /** One 4 KiB file whose PAX header carries a {@code paxBytes} junk record. */
  private static byte[] paxArchive(int paxBytes, boolean dirFirst) throws IOException {
    var bos = new ByteArrayOutputStream();
    try (var zstd = new ZstdCompressorOutputStream(bos);
        var tar = new TarArchiveOutputStream(zstd)) {
      if (dirFirst) {
        TarArchiveEntry dir = new TarArchiveEntry("d/");
        dir.addPaxHeader("comment", "x".repeat(paxBytes));
        tar.putArchiveEntry(dir);
        tar.closeArchiveEntry();
      }
      TarArchiveEntry entry = new TarArchiveEntry("99999.chunk");
      entry.setSize(4096);
      if (!dirFirst) {
        entry.addPaxHeader("comment", "x".repeat(paxBytes));
      }
      tar.putArchiveEntry(entry);
      tar.write(new byte[4096]);
      tar.closeArchiveEntry();
    }
    return bos.toByteArray();
  }

  private static MithrilArchive.ExtractLimits tight(long total) {
    return new MithrilArchive.ExtractLimits(total, 1L << 30, 100, 100_000, 1L << 40);
  }

  @Test
  void smallPaxHeaderIsAccepted(@TempDir Path dir) throws IOException {
    byte[] a = paxArchive(2000, false);
    List<String> w = MithrilArchive.extractTarZst(new ByteArrayInputStream(a), dir);
    assertEquals(List.of("99999.chunk"), w);
  }

  @Test
  void paxBytesAreChargedAgainstTotalCap(@TempDir Path dir) throws IOException {
    // 600 KiB of PAX is under the per-entry metadata bound but far over a 64 KiB total cap; the
    // fixed 512+name estimate plus the 4 KiB payload would have passed.
    byte[] a = paxArchive(600 * 1024, false);
    assertThrows(
        IOException.class,
        () -> MithrilArchive.extractTarZst(new ByteArrayInputStream(a), dir, tight(64 * 1024)));
  }

  @Test
  void oversizedPaxHeaderIsRefusedWhileReading(@TempDir Path dir) throws IOException {
    byte[] a = paxArchive(3 * 1024 * 1024, false);
    assertThrows(
        IOException.class, () -> MithrilArchive.extractTarZst(new ByteArrayInputStream(a), dir));
  }

  @Test
  void singleEntryChargesLeadingPaxHeader() throws IOException {
    byte[] ok = paxArchive(2000, true);
    assertEquals(
        4096,
        MithrilArchive.extractSingleTarZst(new ByteArrayInputStream(ok), tight(1 << 20)).length);
    byte[] a = paxArchive(600 * 1024, true);
    assertThrows(
        IOException.class,
        () -> MithrilArchive.extractSingleTarZst(new ByteArrayInputStream(a), tight(64 * 1024)));
  }

  @Test
  void singleEntryRefusesOversizedLeadingHeader() throws IOException {
    byte[] a = paxArchive(3 * 1024 * 1024, true);
    assertThrows(
        IOException.class,
        () -> MithrilArchive.extractSingleTarZst(new ByteArrayInputStream(a), tight(1L << 30)));
  }

  @Test
  void aggregateNameBudgetBoundsReturnedList(@TempDir Path dir) throws IOException {
    var bos = new ByteArrayOutputStream();
    try (var zstd = new ZstdCompressorOutputStream(bos);
        var tar = new TarArchiveOutputStream(zstd)) {
      for (int i = 0; i < 10; i++) {
        byte[] d = "x".getBytes(UTF_8);
        TarArchiveEntry e = new TarArchiveEntry("file-number-" + i);
        e.setSize(d.length);
        tar.putArchiveEntry(e);
        tar.write(d);
        tar.closeArchiveEntry();
      }
    }
    byte[] a = bos.toByteArray();
    var limits = MithrilArchive.ExtractLimits.defaults();
    assertEquals(
        10,
        MithrilArchive.extractTarZst(new ByteArrayInputStream(a), dir.resolve("ok"), limits, 1000)
            .size());
    assertThrows(
        IOException.class,
        () ->
            MithrilArchive.extractTarZst(
                new ByteArrayInputStream(a), dir.resolve("bad"), limits, 50));
  }
}
