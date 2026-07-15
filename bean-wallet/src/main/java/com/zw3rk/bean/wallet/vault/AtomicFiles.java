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

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;

/**
 * Crash-safe file writes and bounded reads for secret-bearing files (finding D5 / KEY-02).
 *
 * <p>A naive {@code Files.newOutputStream(target)} truncates the destination the instant it opens,
 * so a crash or disk error mid-write destroys the only copy — fatal for a wallet vault whose secret
 * (a mnemonic) cannot be re-derived. {@link #writeAtomic} instead writes to an owner-only ({@code
 * 0600}) sibling temp file, forces it to stable storage, keeps the previous version as a
 * recoverable {@code .bak}, and swaps the temp into place with an atomic rename — so at every
 * instant an observer (or a crash-recovery) sees either the whole old file or the whole new file,
 * never a torn one.
 *
 * <p>{@link #readBounded} caps the number of bytes read before any allocation/decrypt, so a vault
 * file that has grown implausibly large (corruption or a hostile substitution) cannot force an
 * unbounded read.
 *
 * <p>This is a small package-local helper, not the shared {@code AtomicFiles} library envisaged for
 * the storage/snapshot paths (handoff G2); it is intentionally scoped to the wallet vault.
 */
final class AtomicFiles {

  private AtomicFiles() {}

  /** Owner-only permissions ({@code rw-------}) for the temp file, mirrored onto the target. */
  private static final String OWNER_ONLY = "rw-------";

  /** A body that writes the file contents to an already-opened, soon-to-be-fsync'd stream. */
  @FunctionalInterface
  interface StreamWriter {
    void writeTo(OutputStream out) throws IOException;
  }

  /** The recoverable prior-version path for {@code target} ({@code <name>.bak}). */
  static Path backupPath(Path target) {
    Path name = target.getFileName();
    return target.resolveSibling(name.toString() + ".bak");
  }

  /**
   * Atomically write {@code target}: {@code writer} fills a 0600 sibling temp file which is
   * fsync'd, the current {@code target} (if any) is preserved as {@link #backupPath}, and the temp
   * is renamed over {@code target} with an atomic move; finally the directory entry is fsync'd. If
   * {@code writer} throws (a simulated/real mid-write fault), the temp is deleted and {@code
   * target} is left exactly as it was.
   */
  static void writeAtomic(Path target, StreamWriter writer) throws IOException {
    Path abs = target.toAbsolutePath();
    Path dir = abs.getParent();
    if (dir == null) {
      throw new IOException("target has no parent directory: " + target);
    }
    Files.createDirectories(dir);

    Path tmp = Files.createTempFile(dir, "." + abs.getFileName() + "-", ".tmp", ownerOnlyAttrs());
    boolean committed = false;
    try {
      // Write the payload, then force file data + metadata to stable storage before the rename.
      try (FileChannel ch =
          FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
        OutputStream out = Channels.newOutputStream(ch);
        writer.writeTo(out);
        out.flush();
        ch.force(true);
      }
      // Belt-and-suspenders: ensure the temp is 0600 even where createTempFile attrs were ignored.
      applyOwnerOnly(tmp);

      // Keep the previous vault recoverable before we replace it.
      if (Files.exists(target)) {
        Files.copy(
            target,
            backupPath(target),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.COPY_ATTRIBUTES);
      }

      // Atomic swap; fall back to a plain replace only where the FS can't do an atomic move.
      try {
        Files.move(
            tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
      }
      committed = true;
      fsyncDir(dir);
    } finally {
      if (!committed) {
        Files.deleteIfExists(tmp);
      }
    }
  }

  /**
   * Read {@code file} in full but reject anything larger than {@code maxBytes} before returning —
   * bounding the read against a corrupt/hostile oversized file. Uses a {@code maxBytes+1} read cap
   * so a file that grows between the size check and the read is still rejected (TOCTOU-safe).
   */
  static byte[] readBounded(Path file, long maxBytes) throws IOException {
    long size = Files.size(file);
    if (size > maxBytes) {
      throw new IOException("file too large: " + size + " bytes > limit " + maxBytes);
    }
    long cap = Math.min(maxBytes + 1, Integer.MAX_VALUE);
    try (InputStream in = Files.newInputStream(file)) {
      byte[] data = in.readNBytes((int) cap);
      if (data.length > maxBytes) {
        throw new IOException("file too large: exceeds limit " + maxBytes);
      }
      return data;
    }
  }

  // ---- internals -----------------------------------------------------------

  /** POSIX 0600 attributes, or none on a filesystem without POSIX permission support. */
  private static FileAttribute<?>[] ownerOnlyAttrs() {
    if (posix()) {
      return new FileAttribute<?>[] {
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(OWNER_ONLY))
      };
    }
    return new FileAttribute<?>[0];
  }

  /** Force 0600 on {@code path} where POSIX permissions are supported; a no-op otherwise. */
  private static void applyOwnerOnly(Path path) throws IOException {
    if (posix()) {
      Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(OWNER_ONLY));
    }
  }

  private static boolean posix() {
    return FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
  }

  /**
   * fsync the directory entry so the rename itself is durable. Best-effort: opening a directory as
   * a channel is not supported on every platform (e.g. macOS rejects it), and a crash before the
   * dir fsync at worst loses the rename, not the data — the temp/backup remain on disk for
   * recovery.
   */
  private static void fsyncDir(Path dir) {
    try (FileChannel dch = FileChannel.open(dir, StandardOpenOption.READ)) {
      dch.force(true);
    } catch (IOException ignored) {
      // Directory fsync is unsupported on some platforms/filesystems; not fatal.
    }
  }
}
