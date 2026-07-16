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

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * Crash-safe, private file writes and bounded reads. Generalises the wallet vault's save/load
 * (finding D5) and the storage {@code Manifest}'s temp+fsync+atomic-rename (finding E1) into one
 * hardened helper, so no caller re-rolls the durability dance:
 *
 * <ol>
 *   <li>Write the new contents to a sibling temp file created {@code 0600} (owner-only, where the
 *       filesystem supports POSIX permissions).
 *   <li>{@code force} (fsync) the temp file's data + metadata to disk.
 *   <li>If the target already exists, copy it to a recoverable {@code <name>.bak} (also fsynced), so
 *       a prior version survives a later fault.
 *   <li>Atomically rename the temp over the target ({@code ATOMIC_MOVE}) — the single commit point.
 *   <li>Best-effort fsync the parent directory so the rename itself is durable.
 * </ol>
 *
 * <p>Because the target is only ever replaced by the final atomic rename, a fault at <em>any</em>
 * earlier step (including inside the caller's content writer) leaves the previous file completely
 * intact; the temp is cleaned up. Reads go through {@link #readBounded}, which enforces the size cap
 * on the bytes actually read — never on a {@code Files.size()} that a concurrent writer could grow
 * between the check and the read (TOCTOU-safe).
 */
public final class AtomicFiles {

  private AtomicFiles() {}

  /** {@code rw-------} — owner read/write only. */
  private static final Set<PosixFilePermission> OWNER_ONLY =
      EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);

  /** Streams the file contents to the given output. May throw to simulate/propagate a write fault. */
  @FunctionalInterface
  public interface ContentWriter {
    void writeTo(OutputStream out) throws IOException;
  }

  /** Atomically write {@code contents} to {@code target} (see the class contract). */
  public static void write(Path target, byte[] contents) throws IOException {
    Objects.requireNonNull(contents, "contents");
    write(target, out -> out.write(contents));
  }

  /**
   * Atomically write via a caller-supplied {@link ContentWriter}. If the writer throws, the temp is
   * removed and {@code target} is left untouched — the fault-injection seam the tests use to prove
   * the prior file survives a mid-write failure.
   */
  public static void write(Path target, ContentWriter writer) throws IOException {
    Objects.requireNonNull(target, "target");
    Objects.requireNonNull(writer, "writer");
    Path absolute = target.toAbsolutePath();
    Path parent = absolute.getParent();
    if (parent == null) {
      throw new IOException("target has no parent directory: " + target);
    }
    Files.createDirectories(parent);

    // Sibling temp in the SAME directory, so ATOMIC_MOVE stays within one filesystem.
    Path tmp = createOwnerOnlyTemp(parent, absolute.getFileName().toString());
    boolean committed = false;
    try {
      // 1) write + fsync the new contents to the temp file. The OutputStream wrapper is NOT
      // closed explicitly: closing it would close the channel, and we still need it open to
      // force(). The try-with-resources on the channel does the final close.
      try (FileChannel ch =
          FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
        OutputStream os = java.nio.channels.Channels.newOutputStream(ch);
        writer.writeTo(os);
        os.flush();
        ch.force(true);
      }

      // 2) preserve a recoverable copy of the prior version before overwriting it.
      if (Files.exists(absolute)) {
        Path bak = absolute.resolveSibling(absolute.getFileName().toString() + ".bak");
        Path bakTmp = absolute.resolveSibling(absolute.getFileName().toString() + ".bak.tmp");
        Files.copy(absolute, bakTmp, StandardCopyOption.REPLACE_EXISTING);
        forceFile(bakTmp);
        Files.move(bakTmp, bak, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      }

      // 3) the commit point: atomically replace the target.
      Files.move(tmp, absolute, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      committed = true;

      // 4) best-effort: fsync the directory so the rename is durable.
      fsyncDirectory(parent);
    } finally {
      if (!committed) {
        // A fault before the commit: drop the temp, leave the target as it was.
        try {
          Files.deleteIfExists(tmp);
        } catch (IOException ignored) {
          // best effort — the orphan temp is harmless
        }
      }
    }
  }

  /**
   * Read at most {@code maxBytes} from {@code path}. Unlike a {@code size()}-then-{@code
   * readAllBytes()} sequence, the cap is enforced against the bytes actually read, so a file that
   * grows between a would-be size check and the read cannot smuggle past the limit (TOCTOU-safe).
   * Throws {@link IOException} if the file exceeds the cap.
   */
  public static byte[] readBounded(Path path, long maxBytes) throws IOException {
    Objects.requireNonNull(path, "path");
    if (maxBytes < 0 || maxBytes >= Integer.MAX_VALUE) {
      throw new IllegalArgumentException("maxBytes out of range: " + maxBytes);
    }
    int cap = (int) maxBytes;
    try (InputStream in = Files.newInputStream(path)) {
      byte[] data = in.readNBytes(cap);
      // If a byte remains, the file is larger than the cap — reject rather than truncate.
      if (in.read() != -1) {
        throw new IOException("file exceeds " + maxBytes + " bytes: " + path);
      }
      return data;
    }
  }

  // --- internals --------------------------------------------------------------------------------

  /** Create a fresh, owner-only temp file next to the target (POSIX perms where supported). */
  private static Path createOwnerOnlyTemp(Path dir, String baseName) throws IOException {
    String prefix = baseName + ".tmp-";
    if (supportsPosix(dir)) {
      return Files.createTempFile(
          dir, prefix, null, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(OWNER_ONLY));
    }
    // Non-POSIX filesystem (e.g. Windows): create then best-effort restrict.
    Path tmp = Files.createTempFile(dir, prefix, null);
    restrictBestEffort(tmp);
    return tmp;
  }

  private static boolean supportsPosix(Path dir) {
    return dir.getFileSystem().supportedFileAttributeViews().contains("posix");
  }

  private static void restrictBestEffort(Path file) {
    try {
      Files.setPosixFilePermissions(file, OWNER_ONLY);
    } catch (UnsupportedOperationException | IOException ignored) {
      // Windows / non-POSIX — nothing more we can portably do here.
    }
  }

  private static void forceFile(Path file) throws IOException {
    try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
      ch.force(true);
    }
  }

  /**
   * fsync a directory so a rename/create within it is durable. Best-effort: some filesystems reject
   * opening a directory for read on some platforms — a failure here is not fatal to correctness.
   */
  private static void fsyncDirectory(Path dir) {
    try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
      ch.force(true);
    } catch (IOException ignored) {
      // Directory fsync is best-effort (unsupported on some platforms).
    }
  }
}
