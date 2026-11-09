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
package com.zw3rk.bean.node.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.diagnostics.snapshot.SnapshotUtxoStores;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD13: the soak persisted its LSM overlay and resume checkpoint inside the caller's {@code --work}
 * cache, so a second run resumed the UTxO at the first run's frontier while replaying the same
 * blocks. (+) the raw base is still reused across runs; (-) no overlay or checkpoint state survives
 * a run, so the next run always starts at the snapshot base.
 */
final class Regression_zd13_soak_overlay_is_per_run {

  private static final byte[] TX_ID = new byte[32];

  private static SnapshotUtxoStores.RawBaseFactory factory(AtomicInteger builds) {
    return new SnapshotUtxoStores.RawBaseFactory() {
      @Override
      public RawUtxoStore fromTables(Path tablesFile, int networkId, Path dir) throws IOException {
        builds.incrementAndGet();
        return RawUtxoStore.build(
            dir, List.of(new RawUtxoStore.Entry(TX_ID, 0, new byte[] {1, 2, 3})).iterator());
      }

      @Override
      public RawUtxoStore fromGenesis(Path shelleyGenesisFile, Path dir) {
        throw new AssertionError("tables-backed soak must not read genesis");
      }
    };
  }

  @Test
  void noOverlayOrCheckpointSurvivesARunButTheRawBaseIsReused(@TempDir Path work)
      throws Exception {
    Path tables = Files.write(work.resolve("tables"), new byte[] {1});
    LedgerPoint point = new LedgerPoint(1000L, new byte[32]);
    AtomicInteger builds = new AtomicInteger();
    for (int run = 0; run < 2; run++) {
      try (MonitoredRuleSoakMain.TablesBase opened =
          MonitoredRuleSoakMain.openTablesBase(work, tables, 0, point, factory(builds))) {
        assertTrue(opened.raw().get(TX_ID, 0).isPresent());
        // While the run is live its overlay is a fresh directory, never the shared work root.
        assertFalse(Files.exists(work.resolve("utxo-overlay-lsm")));
        assertFalse(Files.exists(work.resolve("utxo-overlay-lsm-point")));
      }
      try (Stream<Path> entries = Files.list(work)) {
        List<String> names = entries.map(p -> p.getFileName().toString()).sorted().toList();
        assertFalse(
            names.stream().anyMatch(n -> n.startsWith("overlay-") || n.contains("overlay-lsm")),
            "per-run overlay state must be gone after the run: " + names);
      }
    }
    assertEquals(1, builds.get(), "the raw base cache is still shared between runs");
  }
}
