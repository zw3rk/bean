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
package com.zw3rk.bean.diagnostics.snapshot;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class SnapshotBundleLoaderTest {

  @Test
  void snapshotlessBootReturnsAnEmptyBundleWithoutVerifying() throws Exception {
    boolean[] verified = {false};

    SnapshotBundleLoader.Bundle bundle =
        SnapshotBundleLoader.load(
            null,
            ignored -> {
              verified[0] = true;
              return SnapshotBundleLoader.unverifiedSelection(ignored);
            });

    assertFalse(verified[0]);
    assertNull(bundle.stateBytes());
    assertNull(bundle.point());
    assertNull(bundle.tablesFile());
    assertNull(bundle.basePoint());
  }

  @Test
  void verifiesThenLoadsDirectoryStatePointAndTables(@TempDir Path dir) throws Exception {
    byte[] hash = {1, 2, 3, 4};
    byte[] state = headerState(12_345L, hash);
    Files.write(dir.resolve("state"), state);
    Path tables = Files.createDirectory(dir.resolve("tables"));
    Path[] verified = {null};

    SnapshotBundleLoader.Bundle bundle =
        SnapshotBundleLoader.load(
            dir,
            snapshot -> {
              verified[0] = snapshot;
              assertFalse(Files.readAllBytes(snapshot.resolve("state")).length == 0);
              return SnapshotBundleLoader.unverifiedSelection(snapshot);
            });

    assertEquals(dir, verified[0]);
    assertArrayEquals(state, bundle.stateBytes());
    assertEquals(12_345L, bundle.point().slotNo());
    assertArrayEquals(hash, bundle.point().hash());
    assertEquals(tables, bundle.tablesFile());
    assertEquals(12_345L, bundle.basePoint().slot());
    assertArrayEquals(hash, bundle.basePoint().hash());
  }

  @Test
  void boundedLoadRejectsSnapshotStateLargerThanItsCeiling(@TempDir Path dir) throws Exception {
    Files.write(dir.resolve("state"), new byte[33]);

    assertThrows(
        IllegalArgumentException.class,
        () -> SnapshotBundleLoader.load(dir, SnapshotBundleLoader::unverifiedSelection, 32));
  }

  @Test
  void ignoresSymbolicLinkTables(@TempDir Path dir) throws Exception {
    Files.write(dir.resolve("state"), headerState(12_345L, new byte[] {1, 2, 3, 4}));
    Path target = Files.write(dir.resolve("real-tables"), new byte[] {1});
    Files.createSymbolicLink(dir.resolve("tables"), target);

    SnapshotBundleLoader.Bundle bundle =
        SnapshotBundleLoader.load(dir, SnapshotBundleLoader::unverifiedSelection, 1024);

    assertNull(bundle.tablesFile());
  }

  private static byte[] headerState(long slot, byte[] hash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeUInt(6)
        .writeArrayHeader(3)
        .writeUInt(slot)
        .writeBytes(hash)
        .writeUInt(99)
        .toByteArray();
  }
}
