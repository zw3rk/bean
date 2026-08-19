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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Arrays;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The keystore's temp-file write must not expose the BLS secret key, even briefly.
 *
 * <p>The store writes each key to a sibling {@code bls-epoch-<N>.key.tmp} and {@code ATOMIC_MOVE}s
 * it into place. That temp path is fully predictable, and the write used to be {@code Files.write}
 * followed by a {@code chmod}: the secret existed on disk under the process umask (0644 on a stock
 * box) before being narrowed, and — worse — {@code Files.write} <b>follows a symlink</b>, so anything
 * planted at the predictable path received the key. The write now creates the file itself with
 * owner-only permissions and {@code CREATE_NEW}, which fails on any pre-existing path.
 */
final class MithrilSignerKeyStoreTmpHardeningTest {

  @TempDir Path dir;

  private static byte[] sk(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static boolean posix(Path p) {
    try {
      return Files.getFileStore(p).supportsFileAttributeView("posix");
    } catch (IOException | UnsupportedOperationException e) {
      return false;
    }
  }

  @Test
  void theStoredKeyIsOwnerOnly() throws IOException {
    assumeTrue(posix(dir), "POSIX permissions required");
    MithrilSignerKeyStore store = new MithrilSignerKeyStore(dir);

    store.store(700, sk(0xC3));

    Set<PosixFilePermission> perms = Files.getPosixFilePermissions(store.fileFor(700));
    assertEquals(
        Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
        perms,
        "the persisted BLS key is owner-only — the temp file it was renamed from carried the mode");
  }

  /**
   * The predictable temp path is not a write-through channel: a symlink planted there must not
   * receive the key.
   */
  @Test
  void aSymlinkPlantedAtThePredictableTempPathNeverReceivesTheKey() throws IOException {
    assumeTrue(posix(dir), "POSIX permissions required");
    Path bait = dir.resolve("bait");
    Files.write(bait, new byte[] {0x00});
    Path tmp = dir.resolve("bls-epoch-701.key.tmp");
    try {
      Files.createSymbolicLink(tmp, bait);
    } catch (UnsupportedOperationException | IOException noSymlinks) {
      assumeTrue(false, "symlinks unsupported here");
    }

    MithrilSignerKeyStore store = new MithrilSignerKeyStore(dir);
    store.store(701, sk(0xD4));

    assertArrayEquals(
        new byte[] {0x00},
        Files.readAllBytes(bait),
        "the planted symlink's target must be untouched — the key was never written through it");
    assertArrayEquals(sk(0xD4), store.load(701).orElseThrow(), "and the key still round-trips");
    assertFalse(
        Files.exists(tmp, LinkOption.NOFOLLOW_LINKS), "the leftover temp path is cleaned up");
    assertTrue(Files.isRegularFile(store.fileFor(701)), "the key file is a real file, not a link");
  }
}
