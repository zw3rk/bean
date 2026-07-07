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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.rocksdb.RocksDB;

/**
 * The shared schema helper must describe the exact same column families, in the exact same order,
 * as the writer's {@link RocksDbIndex.Cf} enum — a secondary/read-only open passes these
 * descriptors and a drift would fail the open (ADR-0039 §CF-schema pinning). This locks the
 * descriptor list to the enum so a future CF addition to one but not the other is caught at build
 * time.
 */
final class RocksDbSchemaTest {

  @Test
  void columnFamilyNamesAreDefaultThenEveryCfEnumInOrder() {
    List<byte[]> names = RocksDbSchema.columnFamilyNames();

    // DEFAULT first, then one entry per Cf constant in declaration order.
    assertEquals(RocksDbIndex.Cf.values().length + 1, names.size(), "DEFAULT + every Cf");
    assertArrayEquals(
        RocksDB.DEFAULT_COLUMN_FAMILY, names.get(0), "DEFAULT column family is first");
    RocksDbIndex.Cf[] cfs = RocksDbIndex.Cf.values();
    for (int i = 0; i < cfs.length; i++) {
      assertArrayEquals(
          cfs[i].bytes(),
          names.get(i + 1),
          "descriptor " + (i + 1) + " must match Cf." + cfs[i].name());
    }
  }

  @Test
  void firstAndLastColumnFamiliesAreTheExpectedNames() {
    List<byte[]> names = RocksDbSchema.columnFamilyNames();
    // Sanity anchors so a reorder that still counts right is still caught: matches CF is index 2
    // (after DEFAULT + meta), and the last CF is the CIP-25 metadata projection the CNT+metadata
    // export reads fold-free (#96, appended after assetHolderCount at schema v6).
    assertEquals("meta", str(names.get(1)));
    assertEquals("matches", str(names.get(2)));
    assertEquals("assetMetadata", str(names.get(names.size() - 1)));
  }

  @Test
  void schemaVersionTracksTheWriter() {
    assertEquals(RocksDbIndex.SCHEMA_VERSION, RocksDbSchema.SCHEMA_VERSION);
  }

  private static String str(byte[] bytes) {
    return new String(bytes, StandardCharsets.UTF_8);
  }
}
