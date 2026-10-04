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

/**
 * {@link TxRangeRootStoreFile} exception contract at boot: a bad header is an {@link IOException}
 * (never a raw {@link IllegalArgumentException}), a refusal never rewrites either file, and an
 * interrupted creation (data file shorter than the header) is recoverable by {@code rebuild}.
 */
final class TxRangeRootStoreFileHeaderRefusalTest {

  private static final int NETWORK_MAGIC = 764824073;
  private static final String DATA = "ctx-ranges.bin";
  private static final String CKPT = "ctx-ranges.ckpt";

  private static byte[] hash(int fill) {
    byte[] h = new byte[TxRangeRootStore.HASH_SIZE];
    java.util.Arrays.fill(h, (byte) fill);
    return h;
  }

  private static void seed(Path dir) throws IOException {
    try (TxRangeRootStoreFile s = TxRangeRootStoreFile.open(dir, NETWORK_MAGIC)) {
      s.append(0, hash(1));
      s.append(15, hash(2));
    }
  }

  private static void assertRefusesAsIoWithoutRewrite(Path dir, String mustContain)
      throws IOException {
    byte[] dataBefore = Files.readAllBytes(dir.resolve(DATA));
    byte[] ckptBefore = Files.readAllBytes(dir.resolve(CKPT));
    IOException o =
        assertThrows(IOException.class, () -> TxRangeRootStoreFile.open(dir, NETWORK_MAGIC));
    assertTrue(o.getMessage().contains(mustContain), o.getMessage());
    IOException r =
        assertThrows(IOException.class, () -> TxRangeRootStoreFile.rebuild(dir, NETWORK_MAGIC));
    assertTrue(r.getMessage().contains(mustContain), r.getMessage());
    assertArrayEquals(dataBefore, Files.readAllBytes(dir.resolve(DATA)));
    assertArrayEquals(ckptBefore, Files.readAllBytes(dir.resolve(CKPT)));
  }

  @Test
  void aV1HeaderIsAnIoExceptionNamingV1AndRewritesNothing(@TempDir Path dir) throws IOException {
    seed(dir);
    byte[] data = Files.readAllBytes(dir.resolve(DATA));
    data[8 + 3] = 1; // version int (big-endian) at offset 8 := 1
    data[8] = data[9] = data[10] = 0;
    Files.write(dir.resolve(DATA), data);
    assertRefusesAsIoWithoutRewrite(dir, "v1");
  }

  @Test
  void aBadMagicIsAnIoExceptionAndRewritesNothing(@TempDir Path dir) throws IOException {
    seed(dir);
    byte[] data = Files.readAllBytes(dir.resolve(DATA));
    data[0] ^= (byte) 0xFF;
    Files.write(dir.resolve(DATA), data);
    assertRefusesAsIoWithoutRewrite(dir, "magic");
  }

  @Test
  void rebuildRecoversAnInterruptedCreationShorterThanTheHeader(@TempDir Path dir)
      throws IOException {
    for (int len : new int[] {0, 10}) {
      Path d = dir.resolve("len" + len);
      Files.createDirectories(d);
      Files.write(d.resolve(DATA), new byte[len]);
      assertThrows(IOException.class, () -> TxRangeRootStoreFile.open(d, NETWORK_MAGIC));
      try (TxRangeRootStoreFile s = TxRangeRootStoreFile.rebuild(d, NETWORK_MAGIC)) {
        assertEquals(0L, s.settledEnd());
        assertTrue(s.peaks().isEmpty());
      }
      try (TxRangeRootStoreFile s = TxRangeRootStoreFile.open(d, NETWORK_MAGIC)) {
        assertEquals(0L, s.settledEnd());
        s.append(0, hash(7));
        assertEquals(15L, s.settledEnd());
      }
    }
  }
}
