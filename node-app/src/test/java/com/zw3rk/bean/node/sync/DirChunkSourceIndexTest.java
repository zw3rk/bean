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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A chunk is served under its own file number, never under its list position. This is bean's
 * storage rule (no Haskell ledger rule applies): the ImmutableDB names chunk N as {@code N.chunk}
 * (ouroboros-consensus ImmutableDB chunk numbering), so a directory that lacks chunk 0 must not
 * have its first file passed off as the chain start.
 */
final class DirChunkSourceIndexTest {

  @Test
  void aSuffixDirectoryDoesNotServeItsFirstFileAsChunkZero(@TempDir Path dir) throws IOException {
    Files.write(dir.resolve("00005.chunk"), new byte[] {5});
    DirChunkSource src = new DirChunkSource(dir);
    assertThrows(RuntimeException.class, () -> src.fetchChunk(0));
  }

  @Test
  void aGapInTheNumberingIsNotServedUnderTheWrongIndex(@TempDir Path dir) throws IOException {
    Files.write(dir.resolve("00000.chunk"), new byte[] {0});
    Files.write(dir.resolve("00002.chunk"), new byte[] {2});
    DirChunkSource src = new DirChunkSource(dir);
    assertThrows(RuntimeException.class, () -> src.fetchChunk(1));
  }

  @Test
  void aDenseDirectoryIsServedByNumber(@TempDir Path dir) throws IOException {
    Files.write(dir.resolve("00000.chunk"), new byte[] {0});
    Files.write(dir.resolve("00001.chunk"), new byte[] {1});
    DirChunkSource src = new DirChunkSource(dir);
    assertArrayEquals(new byte[] {0}, src.fetchChunk(0));
    assertArrayEquals(new byte[] {1}, src.fetchChunk(1));
  }
}
