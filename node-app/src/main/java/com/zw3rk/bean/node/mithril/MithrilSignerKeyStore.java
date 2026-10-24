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
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The <b>restart-durable per-epoch Mithril BLS key store</b> — the live residual the offline S4
 * custody explicitly left open ({@code lode/plan/bean-native-mithril.md} §6.4: "a restart-durable
 * per-epoch key store … is needed before a real multi-epoch live run"). Mithril has a two-epoch
 * warm-up ({@code SIGNER_SIGNING_OFFSET = 2}: register in {@code e}, sign from {@code e+2}), so a
 * signer <b>must reuse the exact BLS key it registered two epochs earlier</b>; if a restart
 * mid-warm-up regenerated a different key and re-registered it, the key the aggregator has for the
 * signing epoch would no longer match the one bean signs with, and every single signature would be
 * rejected. The stock signer persists this in a SQLite {@code protocol_initializer} table ({@code
 * mithril-signer/src/database/record/protocol_initializer_record.rs}); bean uses a simple on-disk
 * file keystore, one file per epoch, under the node's {@code --db-dir}.
 *
 * <h2>Layout &amp; durability</h2>
 *
 * <ul>
 *   <li>One file per epoch: {@code <dir>/bls-epoch-<N>.key}, holding the raw 32-byte BLS secret-key
 *       scalar ({@code BlsSigningKey::to_bytes}). Restoring the same scalar re-derives the same vk
 *       and the same {@code /register-signer} body, so registration is idempotent across restarts.
 *   <li><b>Atomic writes</b> — a key is written to a sibling {@code .tmp} file, {@code fsync}'d,
 *       then {@code ATOMIC_MOVE}'d into place, so a crash mid-write can never leave a half-written
 *       key (a reader sees either the old file or the whole new one, never a torn one).
 *   <li><b>{@code 0600} where the platform supports POSIX perms</b> — the BLS key is low-value (it
 *       certifies snapshots, not blocks, is capped by stake, and rotates every epoch) but is still
 *       secret material, so it is written owner-only, mirroring the forge hot-key custody
 *       discipline. It lives under {@code --db-dir} (runtime state, gitignored by construction) and
 *       is scoped per network by the db dir.
 * </ul>
 *
 * <p>This class only persists the low-value BLS key. The sensitive KES hot key is <b>never</b>
 * persisted by the signer — {@link MithrilSignerKeyCustody} signs on an ephemeral evolved copy of
 * the forge KES key and discards it (research §4). Thread-safe: all mutation is a single atomic
 * move; the in-memory cache lives in {@link MithrilSignerKeyCustody}, not here.
 */
final class MithrilSignerKeyStore {

  private static final int BLS_SECRET_KEY_SIZE = 32;
  private static final String PREFIX = "bls-epoch-";
  private static final String SUFFIX = ".key";
  private static final Pattern EPOCH_FILE =
      Pattern.compile(Pattern.quote(PREFIX) + "(\\d+)" + Pattern.quote(SUFFIX));

  private final Path dir;

  /**
   * @param dir the keystore directory (created if absent) — in the live node {@code
   *     <db-dir>/mithril-signer}, so it is per-network-isolated and lives beside the other db
   *     state.
   */
  MithrilSignerKeyStore(Path dir) {
    this.dir = dir;
    try {
      Files.createDirectories(dir);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot create mithril signer keystore dir " + dir, e);
    }
  }

  /** The per-epoch key file path (visible for tests). */
  Path fileFor(long epoch) {
    return dir.resolve(PREFIX + epoch + SUFFIX);
  }

  /**
   * The persisted 32-byte BLS secret key for {@code epoch}, or empty if none has been stored (a
   * fresh epoch not yet registered, or a store from before this signer ran). A file whose length is
   * not exactly 32 bytes is treated as corrupt and ignored (empty) so a truncated write can never
   * be silently used as a key.
   */
  Optional<byte[]> load(long epoch) {
    Path f = fileFor(epoch);
    if (!Files.isRegularFile(f)) {
      return Optional.empty();
    }
    try {
      byte[] bytes = Files.readAllBytes(f);
      if (bytes.length != BLS_SECRET_KEY_SIZE) {
        return Optional.empty();
      }
      return Optional.of(bytes);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read mithril signer key " + f, e);
    }
  }

  /**
   * Persist {@code sk32} for {@code epoch} atomically (write-tmp + {@code fsync} + {@code
   * ATOMIC_MOVE}). Idempotent: re-storing the same epoch's key overwrites in place. The key must be
   * exactly 32 bytes.
   */
  void store(long epoch, byte[] sk32) {
    if (sk32.length != BLS_SECRET_KEY_SIZE) {
      throw new IllegalArgumentException(
          "BLS secret key must be " + BLS_SECRET_KEY_SIZE + " bytes, got " + sk32.length);
    }
    Path target = fileFor(epoch);
    Path tmp = dir.resolve(PREFIX + epoch + SUFFIX + ".tmp");
    try {
      writeOwnerOnly(tmp, sk32);
      try {
        Files.move(
            tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } catch (java.nio.file.AtomicMoveNotSupportedException noAtomic) {
        // Rare on odd filesystems — fall back to a plain replace (still crash-safe modulo the
        // narrow window a torn move exposes; the length check on load rejects a partial file).
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
      }
      // The rename's directory entry must be durable too — otherwise a power loss after the
      // (buffered) move loses the key the javadoc above promises is fsync'd, and load() then
      // silently sees "no key". Mirrors PraosNonceCheckpoint (AR4-08). Best-effort: some
      // filesystems refuse to open a directory for fsync; the payload force in writeOwnerOnly
      // is the load-bearing durability.
      fsyncDirectory(target.toAbsolutePath().getParent());
    } catch (IOException e) {
      throw new UncheckedIOException("cannot persist mithril signer key " + target, e);
    } finally {
      try {
        Files.deleteIfExists(tmp);
      } catch (IOException ignored) {
        // best-effort cleanup of the temp file
      }
    }
  }

  /**
   * Delete every persisted epoch key strictly below {@code minEpoch} — retention housekeeping so
   * the keystore does not grow without bound. The warm-up needs only the current epoch plus the two
   * it is warming up for, so the caller keeps a small trailing window. Best-effort: a delete
   * failure is ignored (the stale key is harmless — it is only ever read by its own epoch).
   */
  void pruneBelow(long minEpoch) {
    try (var stream = Files.list(dir)) {
      stream.forEach(
          p -> {
            Matcher m = EPOCH_FILE.matcher(p.getFileName().toString());
            if (m.matches()) {
              // NOD30-3: a stray over-long digit run (20+ digits, e.g. a foreign file dropped
              // into the directory) overflows long — skipping it must not abort retention for
              // every other key.
              final long epoch;
              try {
                epoch = Long.parseLong(m.group(1));
              } catch (NumberFormatException notAnEpoch) {
                return;
              }
              if (epoch < minEpoch) {
                try {
                  Files.deleteIfExists(p);
                } catch (IOException ignored) {
                  // best-effort retention
                }
              }
            }
          });
    } catch (IOException ignored) {
      // best-effort retention — a listing failure never disturbs signing
    }
  }

  /**
   * Write {@code bytes} to {@code file}, owner-only <b>from the moment the file exists</b>.
   *
   * <p>The previous form was {@code Files.write} followed by a {@code chmod}: the secret was
   * written into a file created under the process umask (0644 on a stock box) and only narrowed
   * afterwards, at a fully predictable path — {@code bls-epoch-<N>.key.tmp} beside the keystore.
   * Two consequences, both closed here:
   *
   * <ul>
   *   <li>the 0600 mode is now a <b>creation attribute</b>, so there is no window in which the key
   *       file is group/world readable;
   *   <li>{@code CREATE_NEW} means the open fails on an existing path — including a symlink planted
   *       at the predictable temp name, which {@code Files.write} would have followed, writing the
   *       key through it. The stale-temp delete is the store's own leftover cleanup, and it unlinks
   *       the link itself, never its target.
   * </ul>
   *
   * <p>On a platform without POSIX permissions the creation attribute is unavailable, so it falls
   * back to create-then-narrow — the same best-effort posture as before, with the {@code
   * CREATE_NEW} protection retained.
   */
  private static void writeOwnerOnly(Path file, byte[] bytes) throws IOException {
    Files.deleteIfExists(file); // our own leftover temp; unlinks a planted symlink, not its target
    Set<PosixFilePermission> ownerOnly =
        EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
    Set<StandardOpenOption> create =
        EnumSet.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    boolean posix;
    try {
      posix = Files.getFileStore(file.getParent()).supportsFileAttributeView("posix");
    } catch (IOException | UnsupportedOperationException noStore) {
      posix = false;
    }
    if (posix) {
      try (var ch =
          Files.newByteChannel(file, create, PosixFilePermissions.asFileAttribute(ownerOnly))) {
        ch.write(java.nio.ByteBuffer.wrap(bytes));
        force(ch);
      }
      return;
    }
    try (var ch = Files.newByteChannel(file, create)) {
      ch.write(java.nio.ByteBuffer.wrap(bytes));
      force(ch);
    }
  }

  /** Fsync the just-written payload before it is published, so the javadoc's fsync claim holds. */
  private static void force(java.nio.channels.SeekableByteChannel ch) throws IOException {
    if (ch instanceof java.nio.channels.FileChannel fc) {
      fc.force(true); // data + metadata durable before the ATOMIC_MOVE
    }
  }

  /** Best-effort directory fsync so a rename survives a crash; mirrors PraosNonceCheckpoint. */
  private static void fsyncDirectory(Path dir) {
    if (dir == null) {
      return;
    }
    try (java.nio.channels.FileChannel ch =
        java.nio.channels.FileChannel.open(dir, StandardOpenOption.READ)) {
      ch.force(true);
    } catch (IOException ignored) {
      // Some filesystems refuse to open a directory for fsync; the payload force is load-bearing.
    }
  }
}
