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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorOutputStream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * MI-ARCHLINK — {@code MithrilArchive} resolved entries through a <em>pre-planted</em> directory
 * symlink inside the extraction root.
 *
 * <p>{@code resolveWithinBase} proved containment lexically ({@code resolve().normalize()} then
 * {@code startsWith(base)}), which shows the path <em>spells</em> a descendant of {@code base} — not
 * that walking it stays inside. L-17 had already added a symlink check, and its comment says the
 * resolved target "may itself be (or sit under) a pre-planted symlink" — but the code only ever
 * examined the leaf.
 *
 * <p><b>The sequence.</b> An attacker who can create one entry inside the extraction root before
 * extraction plants {@code base/evil -> /somewhere}. The archive carries {@code evil/victim}.
 * Lexically that is under {@code base}; {@code createDirectories(parent)} succeeds through the link;
 * {@code isSymbolicLink(leaf)} is false because the target is a regular file — and then {@code
 * Files.deleteIfExists(out)} runs <em>before</em> the write. The entry is therefore destructive
 * whether or not the copy completes, which is why this test asserts the victim's CONTENT survives
 * rather than only that an exception was thrown.
 *
 * <p>The fix walks every intermediate component, as {@code
 * MithrilAncillaryVerifier.requireNoLinkedComponent} already did for signed ancillary paths.
 */
final class Regression_mi_archlink_extract_through_planted_symlink {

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
  @DisplayName("an entry resolving through a planted directory symlink is refused, victim intact")
  void refusesToExtractThroughAPlantedDirectorySymlink(@TempDir Path root) throws IOException {
    Path base = Files.createDirectories(root.resolve("extract-here"));
    Path outside = Files.createDirectories(root.resolve("outside"));
    Path victim = Files.writeString(outside.resolve("victim"), "ORIGINAL");

    // The attacker's one prerequisite: a symlink inside the extraction root, planted before we run.
    try {
      Files.createSymbolicLink(base.resolve("evil"), outside);
    } catch (UnsupportedOperationException | IOException noSymlinks) {
      Assumptions.abort("filesystem does not support symbolic links: " + noSymlinks);
    }

    byte[] archive = tarZst(Map.of("evil/victim", "OVERWRITTEN-BY-ARCHIVE"));

    IOException refusal = null;
    try {
      MithrilArchive.extractTarZst(new ByteArrayInputStream(archive), base);
    } catch (IOException e) {
      refusal = e;
    }

    // Assert the HARM first, then the refusal. Ordered the other way, a regression reports only
    // "expected IOException" and buries what actually happened: deleteIfExists() runs before the
    // write, so a verifier that checks just the leaf destroys the victim whether or not the copy
    // lands. These two assertions are what tell a future reader the difference.
    assertTrue(Files.exists(victim), "the file behind the symlink must not be deleted");
    assertEquals(
        "ORIGINAL", Files.readString(victim), "the file behind the symlink must not be rewritten");
    assertNotNull(refusal, "an entry resolving through a symlinked component must be refused");
  }

  @Test
  @DisplayName("ordinary nested directories the extraction itself creates are unaffected")
  void ordinaryNestedEntriesStillExtract(@TempDir Path base) throws IOException {
    byte[] archive =
        tarZst(Map.of("ledger/123/state", "the-ledger-state", "immutable/00042.chunk", "blocks"));

    var written = MithrilArchive.extractTarZst(new ByteArrayInputStream(archive), base);

    assertEquals(2, written.size(), "both entries extract");
    assertEquals("the-ledger-state", Files.readString(base.resolve("ledger/123/state")));
    assertEquals("blocks", Files.readString(base.resolve("immutable/00042.chunk")));
  }
}
