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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** MW5 round 2f: sidecar-write failure rollback, and the interrupt/closed-channel diagnostics. */
final class FileImmutableDigestCacheFailureModesTest {

  private static ImmutableDigestCache.Trio trio(int b) {
    byte[] d = new byte[32];
    java.util.Arrays.fill(d, (byte) b);
    return new ImmutableDigestCache.Trio(d, d, d);
  }

  @Test
  void aFailedSidecarWriteRollsTheInMemoryCommitBack(@TempDir Path dir) throws IOException {
    Path m = dir.resolve("mithril");
    try (FileImmutableDigestCache cache = FileImmutableDigestCache.open(m, 1)) {
      cache.append(0, trio(1));
      // A directory where the sidecar temp file goes makes the sidecar write fail.
      Path block = m.resolve("cdb-digests.bin.crc.tmp");
      Files.createDirectory(block);
      assertThrows(IOException.class, () -> cache.append(1, trio(2)));
      assertEquals(1L, cache.contiguousFrom0());
      assertTrue(cache.digest(1, ImmutableDigestCache.DigestKind.CHUNK).isEmpty());
      byte[] rootBefore = cache.merkleRoot(0);
      Files.delete(block);
      cache.append(1, trio(2)); // retry works and the CRC is consistent
      assertEquals(2L, cache.contiguousFrom0());
      assertArrayEquals(rootBefore, FileImmutableDigestCache.open(m, 1).merkleRoot(0));
    }
    try (FileImmutableDigestCache reopened = FileImmutableDigestCache.open(m, 1)) {
      assertEquals(2L, reopened.contiguousFrom0());
    }
  }

  @Test
  void anInterruptedReadNamesTheCauseAndTheRecovery(@TempDir Path dir) throws IOException {
    try (FileImmutableDigestCache cache = FileImmutableDigestCache.open(dir.resolve("m"), 1)) {
      cache.append(0, trio(1));
      Thread.currentThread().interrupt();
      try {
        RuntimeException e =
            assertThrows(
                RuntimeException.class,
                () -> cache.digest(0, ImmutableDigestCache.DigestKind.CHUNK));
        String chain = e.getMessage() + " | " + e.getCause().getMessage();
        assertTrue(chain.contains("interrupt") && chain.contains("reopen"), chain);
      } finally {
        Thread.interrupted();
      }
    }
  }
}
