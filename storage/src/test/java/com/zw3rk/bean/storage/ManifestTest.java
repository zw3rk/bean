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
package com.zw3rk.bean.storage;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Unit tests for {@link Manifest} — the durable, atomically-rewritten run list. */
class ManifestTest {

  @Test
  void writeFullyRetriesLegalShortWrites() throws Exception {
    byte[] expected = new byte[257];
    for (int index = 0; index < expected.length; index++) {
      expected[index] = (byte) index;
    }
    ByteArrayOutputStream received = new ByteArrayOutputStream();
    WritableByteChannel shortWriter =
        new WritableByteChannel() {
          private boolean open = true;

          @Override
          public int write(ByteBuffer source) {
            int length = Math.min(3, source.remaining());
            for (int index = 0; index < length; index++) {
              received.write(source.get());
            }
            return length;
          }

          @Override
          public boolean isOpen() {
            return open;
          }

          @Override
          public void close() {
            open = false;
          }
        };

    Manifest.writeFully(shortWriter, ByteBuffer.wrap(expected));

    assertArrayEquals(expected, received.toByteArray());
  }

  @Test
  void writeFullyRejectsAChannelThatNeverMakesProgress() {
    WritableByteChannel stalled =
        new WritableByteChannel() {
          @Override
          public int write(ByteBuffer source) {
            return 0;
          }

          @Override
          public boolean isOpen() {
            return true;
          }

          @Override
          public void close() {}
        };

    java.io.IOException failure =
        assertThrows(
            java.io.IOException.class,
            () -> Manifest.writeFully(stalled, ByteBuffer.wrap(new byte[] {1})));
    assertTrue(failure.getMessage().contains("no write progress"));
  }

  @Test
  void writeReadRoundTrip(@TempDir Path dir) throws Exception {
    Manifest m =
        new Manifest(
            7,
            12345,
            List.of(
                new Manifest.Entry("run-00000006", 0, 100, 200, 50),
                new Manifest.Entry("run-00000003", 1, 0, 99, 400)));
    m.write(dir);
    Manifest back = Manifest.read(dir);
    assertEquals(m, back);
    assertTrue(Files.isRegularFile(dir.resolve(Manifest.FILE)));
  }

  @Test
  void missingManifestIsEmpty(@TempDir Path dir) throws Exception {
    Manifest m = Manifest.read(dir);
    assertEquals(0, m.nextRunSeq());
    assertEquals(-1, m.highestFlushedSlot());
    assertTrue(m.runs().isEmpty());
  }

  @Test
  void rejectsBadHeader(@TempDir Path dir) throws Exception {
    Files.write(dir.resolve(Manifest.FILE), new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12});
    assertThrows(StorageException.class, () -> Manifest.read(dir));
  }

  @Test
  void providerManifestUsesHandleRelativeNoFollowAtomicPublication(@TempDir Path dir)
      throws Exception {
    Manifest manifest = new Manifest(1, 42, List.of());
    Path target = dir.resolve("outside-target");
    Files.writeString(target, "sentinel");
    Files.createSymbolicLink(dir.resolve(Manifest.FILE + ".tmp"), target);

    try (RollbackUtxoStoreSupport.SecureDirectory secure =
        RollbackUtxoStoreSupport.SecureDirectory.open(dir)) {
      assertThrows(StorageException.class, () -> manifest.write(secure));
    }
    assertEquals("sentinel", Files.readString(target));
    assertFalse(Files.exists(dir.resolve(Manifest.FILE)));
  }

  @Test
  void providerManifestRoundTripsThroughStableDirectoryHandle(@TempDir Path dir) throws Exception {
    Manifest manifest =
        new Manifest(9, 88, List.of(new Manifest.Entry("run-00000008", 1, 1, 88, 12)));
    try (RollbackUtxoStoreSupport.SecureDirectory secure =
        RollbackUtxoStoreSupport.SecureDirectory.open(dir)) {
      manifest.write(secure);
      assertEquals(manifest, Manifest.read(secure));
    }
  }
}
