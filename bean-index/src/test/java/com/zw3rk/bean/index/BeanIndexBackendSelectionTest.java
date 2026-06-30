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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.backend.IndexBackend;
import com.zw3rk.bean.index.backend.RocksDbBackendFactory;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
  void rocksDbOpensExperimentalBackend(@TempDir Path dir) throws Exception {
    RocksDbBackendFactory factory = new RocksDbBackendFactory();

    try (IndexBackend backend =
        factory.open(
            Map.of(
                "--experimental-rocksdb",
                "",
                "--rocksdb-dir",
                dir.toString(),
                "--rocksdb-block-cache-mb",
                "64"))) {
      assertEquals("rocksdb", backend.capabilities().name());
      assertEquals(true, backend.capabilities().completeHistory());
      assertEquals(0, backend.liveIndex().matchCount());
      assertEquals(backend.liveIndex().tip(), backend.settledTip());
    }
  }

  @Test
  void rocksDbFactoryStartsRuntimeSurfacesOnEphemeralPorts(@TempDir Path dir) throws Exception {
    RocksDbBackendFactory factory = new RocksDbBackendFactory();

    try (IndexBackend backend =
            factory.open(Map.of("--experimental-rocksdb", "", "--rocksdb-dir", dir.toString()));
        BeanIndexMain.Servers servers =
            BeanIndexMain.Servers.start(
                backend.liveIndex(),
                new InMemoryBlockStore(8),
                null,
                new BeanIndexMain.Ports(0, 0, 0, 0, 0))) {
      assertTrue(servers.kupoPort() > 0, "Kupo bound an ephemeral port");
      assertTrue(servers.ogmiosPort() > 0, "Ogmios HTTP bound an ephemeral port");
      assertTrue(servers.ogmiosWsPort() > 0, "Ogmios WS bound an ephemeral port");
      assertTrue(servers.utxorpcPort() > 0, "UtxoRPC bound an ephemeral port");
      assertTrue(servers.richPort() > 0, "rich API bound an ephemeral port");
    }
  }

  @Test
  void defaultBackendRemainsSnapshot() {
    Map<String, String> opts = new HashMap<>();

    BeanIndexMain.normalizeBackendOptions(opts);

    assertEquals("snapshot", opts.get("--backend"));
  }

  @Test
  void snapshotAliasSelectsSnapshotBackend() {
    Map<String, String> opts = new HashMap<>();
    opts.put("--snapshot", "/snap");

    BeanIndexMain.normalizeBackendOptions(opts);

    assertEquals("snapshot", opts.get("--backend"));
  }

  @Test
  void offHeapServeAliasMapsToLsmServeMode() {
    Map<String, String> opts = new HashMap<>();
    opts.put("--off-heap-serve", "/lsm/current");

    BeanIndexMain.normalizeBackendOptions(opts);

    assertEquals("lsm", opts.get("--backend"));
    assertEquals("/lsm/current", opts.get("--lsm-dir"));
    assertTrue(opts.containsKey("--allow-missing-projections"));
  }

  @Test
  void offHeapDirAliasMapsToLsmBuildMode() {
    Map<String, String> opts = new HashMap<>();
    opts.put("--off-heap-dir", "/lsm/build");

    BeanIndexMain.normalizeBackendOptions(opts);

    assertEquals("lsm", opts.get("--backend"));
    assertEquals("/lsm/build", opts.get("--lsm-dir"));
    assertTrue(opts.containsKey("--build"));
  }
}
