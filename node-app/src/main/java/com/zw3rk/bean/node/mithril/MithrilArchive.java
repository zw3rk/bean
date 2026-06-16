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

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream;

/**
 * Extracts a Mithril {@code .tar.zst} archive (the certified ledger-state ancillary, or an
 * immutable range) into a directory (ADR-0014). Streams HTTP → zstd → tar → disk so a
 * hundreds-of-MB ancillary is never buffered whole.
 *
 * <p>The archive content is untrusted plumbing — bean re-verifies the extracted files fail-closed
 * (the IOG-signed ancillary manifest + the stake-certified cardano-database Merkle root). This
 * class only guards against a hostile <i>archive structure</i>: path-traversal entry names (a
 * {@code ../}-escape that would write outside the target) are rejected.
 */
public final class MithrilArchive {

  private MithrilArchive() {}

  /**
   * Extract a {@code .tar.zst} stream into {@code targetDir} (created if absent), returning the
   * archive-relative paths of the regular files written, in archive order. The stream is fully
   * consumed; the caller owns closing {@code tarZst}.
   */
  public static List<String> extractTarZst(InputStream tarZst, Path targetDir) throws IOException {
    Path base = targetDir.toAbsolutePath().normalize();
    Files.createDirectories(base);
    List<String> written = new ArrayList<>();
    try (ZstdCompressorInputStream zstd = new ZstdCompressorInputStream(tarZst);
        TarArchiveInputStream tar = new TarArchiveInputStream(zstd)) {
      TarArchiveEntry entry;
      while ((entry = tar.getNextEntry()) != null) {
        Path out = resolveWithinBase(base, entry.getName());
        if (entry.isDirectory()) {
          Files.createDirectories(out);
          continue;
        }
        Path parent = out.getParent();
        if (parent != null) {
          Files.createDirectories(parent);
        }
        try (var os = Files.newOutputStream(out)) {
          tar.transferTo(os); // TarArchiveInputStream bounds reads to this entry's size
        }
        written.add(entry.getName());
      }
    }
    return written;
  }

  /**
   * Extract the single regular file from a {@code .tar.zst} stream as bytes — for the digests
   * archive, whose tar wraps exactly one {@code <network>-e<epoch>-i<immutable>.digests.json}. The
   * caller owns closing {@code tarZst}.
   */
  public static byte[] extractSingleTarZst(InputStream tarZst) throws IOException {
    try (ZstdCompressorInputStream zstd = new ZstdCompressorInputStream(tarZst);
        TarArchiveInputStream tar = new TarArchiveInputStream(zstd)) {
      TarArchiveEntry entry;
      while ((entry = tar.getNextEntry()) != null) {
        if (!entry.isDirectory()) {
          return tar.readAllBytes(); // bounded to this entry by TarArchiveInputStream
        }
      }
    }
    throw new IOException("archive contained no regular file");
  }

  /**
   * Resolve {@code name} under {@code base}, rejecting any entry that escapes it (path traversal).
   */
  private static Path resolveWithinBase(Path base, String name) throws IOException {
    Path resolved = base.resolve(name).normalize();
    if (!resolved.startsWith(base)) {
      throw new IOException("archive entry escapes the target directory (path traversal): " + name);
    }
    return resolved;
  }
}
