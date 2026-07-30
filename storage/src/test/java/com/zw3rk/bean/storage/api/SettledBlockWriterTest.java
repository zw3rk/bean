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
package com.zw3rk.bean.storage.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Pins the narrow neutral-byte writer facade used by downstream fixture generators. */
final class SettledBlockWriterTest {

  @Test
  void writesBlocksReadableThroughThePublicSettledReader(@TempDir Path parent) {
    Path root = parent.resolve("settled");
    byte[] hash = filled(32, 0x11);
    byte[] header = {0x21, 0x22};
    byte[] body = {0x31, 0x32, 0x33};

    try (SettledBlockWriter writer = SettledBlockWriter.create(root)) {
      writer.append(7, 42, hash, header, body);
      hash[0] = 0;
      header[0] = 0;
      body[0] = 0;
    }

    try (SettledBlockReader reader = SettledBlockReader.open(root)) {
      SettledBlockReader.Block block = reader.tip().orElseThrow();
      assertEquals(7, block.blockNumber());
      assertEquals(42, block.point().slot());
      assertArrayEquals(filled(32, 0x11), block.point().hash());
      assertArrayEquals(new byte[] {0x21, 0x22}, block.headerCbor());
      assertArrayEquals(new byte[] {0x31, 0x32, 0x33}, block.bodyCbor());
    }
  }

  @Test
  void createRefusesAnExistingPath(@TempDir Path parent) throws Exception {
    Path root = Files.createDirectory(parent.resolve("settled"));

    assertThrows(IllegalArgumentException.class, () -> SettledBlockWriter.create(root));
  }

  private static byte[] filled(int length, int value) {
    byte[] bytes = new byte[length];
    java.util.Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
