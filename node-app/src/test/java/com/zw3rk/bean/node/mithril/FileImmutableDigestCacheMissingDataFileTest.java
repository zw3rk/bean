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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A sidecar with no data file is refused with the recovery-naming message, modifying nothing. */
final class FileImmutableDigestCacheMissingDataFileTest {

  @Test
  void sidecarWithoutDataFileIsRefusedWithTheRecoveryMessage(@TempDir Path dir)
      throws IOException {
    Path mithril = dir.resolve("mithril");
    try (FileImmutableDigestCache c = FileImmutableDigestCache.open(mithril, 1)) {
      byte[] d = new byte[32];
      c.append(0, new ImmutableDigestCache.Trio(d, d, d));
    }
    Path bin = mithril.resolve("cdb-digests.bin");
    Path crc = mithril.resolve("cdb-digests.bin.crc");
    Files.delete(bin);
    byte[] crcBefore = Files.readAllBytes(crc);

    IOException e =
        assertThrows(IOException.class, () -> FileImmutableDigestCache.open(mithril, 1));
    assertFalse(e instanceof java.nio.file.NoSuchFileException, e.toString());
    assertTrue(e.getMessage().contains("rebuild"), e.getMessage());
    assertFalse(Files.exists(bin));
    org.junit.jupiter.api.Assertions.assertArrayEquals(crcBefore, Files.readAllBytes(crc));
  }
}
