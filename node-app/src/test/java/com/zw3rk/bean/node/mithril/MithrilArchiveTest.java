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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link MithrilArchive} — the streaming {@code .tar.zst} extractor (ADR-0014). Round-trips through
 * the real commons-compress + zstd-jni codec (the same stack used against live Mithril archives)
 * and pins the path-traversal guard.
 */
final class MithrilArchiveTest {

  private static byte[] tarZst(Map<String, String> files) throws IOException {
    var bos = new ByteArrayOutputStream();
    try (var zstd = new ZstdCompressorOutputStream(bos);
        var tar = new TarArchiveOutputStream(zstd)) {
      for (var e : files.entrySet()) {
        byte[] data = e.getValue().getBytes(UTF_8);
        TarArchiveEntry entry = new TarArchiveEntry(e.getKey());
        entry.setSize(data.length);
        tar.putArchiveEntry(entry);
        tar.write(data);
        tar.closeArchiveEntry();
      }
    }
    return bos.toByteArray();
  }

  @Test
  void extractsTarZstStreamingToDisk(@TempDir Path dir) throws IOException {
    byte[] archive =
        tarZst(
            Map.of(
                "ledger/123/state", "the-ledger-state",
                "ledger/123/tables/tvar", "the-utxo",
                "immutable/00042.chunk", "blocks"));
    List<String> written = MithrilArchive.extractTarZst(new ByteArrayInputStream(archive), dir);
    assertEquals(3, written.size());
    assertEquals("the-ledger-state", Files.readString(dir.resolve("ledger/123/state")));
    assertEquals("the-utxo", Files.readString(dir.resolve("ledger/123/tables/tvar")));
    assertEquals("blocks", Files.readString(dir.resolve("immutable/00042.chunk")));
    assertTrue(written.contains("immutable/00042.chunk"));
  }

  @Test
  void rejectsPathTraversalEntry(@TempDir Path dir) throws IOException {
    byte[] archive = tarZst(Map.of("../escape.txt", "evil"));
    assertThrows(
        IOException.class,
        () -> MithrilArchive.extractTarZst(new ByteArrayInputStream(archive), dir),
        "an entry escaping the target directory must be rejected");
    assertTrue(Files.notExists(dir.getParent().resolve("escape.txt")), "nothing written outside");
  }

  @Test
  void singleEntryExtractionUses64MiBDefaultAndRejectsOversizedArrayBudget() throws IOException {
    assertEquals(64L * 1024 * 1024, MithrilArchive.DEFAULT_MAX_SINGLE_ENTRY_BYTES);
    byte[] archive = tarZst(Map.of("digests.json", "[]"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            MithrilArchive.extractSingleTarZst(
                new ByteArrayInputStream(archive), MithrilArchive.ExtractLimits.defaults()),
        "extractSingleTarZst must reject a maxEntryBytes exceeding byte[] capacity");
  }

  // CN188 (-/regression): a malformed extract override refuses instead of keeping the default.
  @Test
  void cn188MalformedExtractOverrideIsRefused() {
    String key = "cardano.bean.mithril.extract.maxEntries";
    String old = System.getProperty(key);
    try {
      System.setProperty(key, "abc");
      IllegalArgumentException e =
          org.junit.jupiter.api.Assertions.assertThrows(
              IllegalArgumentException.class, MithrilArchive.ExtractLimits::defaults);
      org.junit.jupiter.api.Assertions.assertTrue(e.getMessage().contains(key), e.getMessage());
      // (+) a valid override is honoured; a blank one keeps the default.
      System.setProperty(key, " 1234 ");
      org.junit.jupiter.api.Assertions.assertEquals(1234L, MithrilArchive.ExtractLimits.defaults().maxEntries());
      System.setProperty(key, "");
      org.junit.jupiter.api.Assertions.assertEquals(5_000_000L, MithrilArchive.ExtractLimits.defaults().maxEntries());
    } finally {
      if (old == null) {
        System.clearProperty(key);
      } else {
        System.setProperty(key, old);
      }
    }
  }
}
