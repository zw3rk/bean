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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.index.backend.RocksDbBackendFactory;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class BeanIndexBackendSelectionTest {

  @Test
  void selectsRocksDbBackendFactory() {
    assertEquals("snapshot", BeanIndexMain.backendFactory("snapshot").name());
    assertEquals("lsm", BeanIndexMain.backendFactory("lsm").name());
    assertEquals("rocksdb", BeanIndexMain.backendFactory("rocksdb").name());
  }

  @Test
  void rejectsUnknownBackend() {
    assertThrows(IllegalArgumentException.class, () -> BeanIndexMain.backendFactory("bogus"));
  }

  @Test
  void rocksDbRequiresExperimentalFlag() {
    RocksDbBackendFactory factory = new RocksDbBackendFactory();

    IllegalArgumentException err =
        assertThrows(
            IllegalArgumentException.class,
            () -> factory.open(Map.of("--rocksdb-dir", "target/rocksdb-test")));

    assertEquals(
        "--backend=rocksdb requires --experimental-rocksdb until production soak is complete",
        err.getMessage());
  }

  @Test
  void rocksDbRequiresDirectoryAfterExperimentalFlag() {
    RocksDbBackendFactory factory = new RocksDbBackendFactory();

    IllegalArgumentException err =
        assertThrows(
            IllegalArgumentException.class,
            () -> factory.open(Map.of("--experimental-rocksdb", "")));

    assertEquals("--backend=rocksdb requires --rocksdb-dir=<dir>", err.getMessage());
  }

  @Test
  void rocksDbFailsClosedUntilIndexImplementationLands() {
    RocksDbBackendFactory factory = new RocksDbBackendFactory();

    UnsupportedOperationException err =
        assertThrows(
            UnsupportedOperationException.class,
            () ->
                factory.open(
                    Map.of("--experimental-rocksdb", "", "--rocksdb-dir", "target/rocksdb-test")));

    assertEquals(
        "RocksDB backend is planned but not implemented; use --backend=lsm for production",
        err.getMessage());
  }
}
