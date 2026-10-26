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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S8-R5-C4 — the snapshot downloader's sidecar writes refuse a pre-planted symlink instead of
 * following it, mirroring the extractor one call earlier ({@code MithrilArchive}). The written
 * bytes and the re-run overwrite behaviour are unchanged.
 */
final class Regression_r5_snapshot_downloader_refuses_symlinks {

  @Test
  void aPrePlantedSymlinkIsRefusedAndItsTargetIsUntouched(@TempDir Path dir) throws Exception {
    Path victim = dir.resolve("operator.json");
    Files.writeString(victim, "operator");
    Path link = dir.resolve("certificate-chain.json");
    Files.createSymbolicLink(link, victim);

    IOException refused =
        assertThrows(
            IOException.class,
            () -> SnapshotDownloader.writeBytesRefusingSymlink(link, new byte[] {'[', ']'}),
            "a pre-planted symlink must not be followed");
    assertTrue(
        refused.getMessage().contains("symlink"),
        "the refusal names the cause, was: " + refused.getMessage());
    assertEquals("operator", Files.readString(victim), "the link target is untouched");
  }

  @Test
  void plainAndReRunWritesBehaveAsBefore(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("certificate-chain.json");
    SnapshotDownloader.writeBytesRefusingSymlink(file, new byte[] {'[', ']'});
    assertArrayEquals(new byte[] {'[', ']'}, Files.readAllBytes(file));
    SnapshotDownloader.writeBytesRefusingSymlink(file, new byte[] {'[', '1', ']'});
    assertArrayEquals(new byte[] {'[', '1', ']'}, Files.readAllBytes(file));
  }
}
