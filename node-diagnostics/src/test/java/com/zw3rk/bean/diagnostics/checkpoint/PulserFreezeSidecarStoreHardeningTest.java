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
package com.zw3rk.bean.diagnostics.checkpoint;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * N34: the pulser sidecar is a bean-local file (no Haskell counterpart; the freeze it carries feeds
 * the ratify step, {@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:143} at both
 * the a8202cd7f3 pin and conway-1.22.1.0, which are the same there). Load must read only the
 * regular file this node wrote: a symlink, an oversized file, or a file with bytes after the CBOR
 * body is empty, so TRUST resume falls back to the fresh fold. Load never throws.
 */
final class PulserFreezeSidecarStoreHardeningTest {

  private static final Point POINT = new Point(42L, new byte[32]);

  @Test
  void aSymlinkedSidecarIsRefused(@TempDir Path tmp) throws IOException {
    Path real = tmp.resolve("elsewhere");
    Path dir = tmp.resolve("db");
    Files.createDirectories(dir);
    PulserFreezeSidecarStore.write(tmp, POINT, new byte[] {1, 2, 3});
    Files.move(PulserFreezeSidecarStore.defaultPath(tmp), real);
    Files.createSymbolicLink(PulserFreezeSidecarStore.defaultPath(dir), real);
    assertTrue(PulserFreezeSidecarStore.load(dir, POINT).isEmpty());
  }

  @Test
  void anOversizedSidecarIsEmptyNotRead(@TempDir Path tmp) throws IOException {
    Files.createFile(PulserFreezeSidecarStore.defaultPath(tmp));
    try (RandomAccessFile f =
        new RandomAccessFile(PulserFreezeSidecarStore.defaultPath(tmp).toFile(), "rw")) {
      f.setLength(PulserFreezeSidecarStore.MAX_FILE_BYTES + 1);
    }
    assertTrue(PulserFreezeSidecarStore.load(tmp, POINT).isEmpty());
  }

  @Test
  void bytesAfterTheCborBodyAreRefused(@TempDir Path tmp) throws Exception {
    PulserFreezeSidecarStore.write(tmp, POINT, new byte[] {1, 2, 3});
    byte[] all = Files.readAllBytes(PulserFreezeSidecarStore.defaultPath(tmp));
    byte[] body = Arrays.copyOf(all, all.length - 32);
    byte[] padded = Arrays.copyOf(body, body.length + 1);
    byte[] digest = MessageDigest.getInstance("SHA-256").digest(padded);
    byte[] out = Arrays.copyOf(padded, padded.length + 32);
    System.arraycopy(digest, 0, out, padded.length, 32);
    Files.write(PulserFreezeSidecarStore.defaultPath(tmp), out);
    assertTrue(PulserFreezeSidecarStore.load(tmp, POINT).isEmpty());
  }

  @Test
  void aSidecarTheNodeWroteStillLoads(@TempDir Path tmp) throws IOException {
    PulserFreezeSidecarStore.write(tmp, POINT, new byte[] {1, 2, 3});
    assertArrayEquals(
        new byte[] {1, 2, 3}, PulserFreezeSidecarStore.load(tmp, POINT).orElseThrow());
  }
}
