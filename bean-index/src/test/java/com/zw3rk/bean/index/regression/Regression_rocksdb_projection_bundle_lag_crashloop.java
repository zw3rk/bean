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
package com.zw3rk.bean.index.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.HandleIndex;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.RocksDbIndex;
import com.zw3rk.bean.index.backend.IndexBackend;
import com.zw3rk.bean.index.backend.ProjectionBundleStore;
import com.zw3rk.bean.index.backend.RocksDbBackendFactory;
import com.zw3rk.bean.index.dex.DexPoolTracker;
import com.zw3rk.bean.index.dex.DexTradeTracker;
import com.zw3rk.bean.ledger.conway.GovState;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression: a RocksDB backend whose persisted index tip is AHEAD of the persisted projection
 * bundle tip must NOT crash on reopen.
 *
 * <p>The bug: {@code RocksDbBackendFactory.loadProjectionBundle} enforced {@code manifestTip ==
 * indexTip} and threw {@code IllegalStateException} on any mismatch. But the index tip is persisted
 * on every applied block while the bundle is checkpointed only at settled points, so an unclean
 * shutdown (SIGKILL / a shutdown hook past TimeoutStopSec) leaves the bundle lagging — and the
 * strict check then crash-looped forever on reopen (preprod did 1900+ restarts).
 *
 * <p>The fix reconciles the normal lag by rolling the index back to the bundle tip (in-window),
 * then restoring the bundle, so both re-advance from one contiguous point.
 */
final class Regression_rocksdb_projection_bundle_lag_crashloop {

  private static final IndexPoint A = Fixtures.point(100, 0xA1);
  private static final IndexPoint B = Fixtures.point(200, 0xB2);
  private static final IndexPoint C = Fixtures.point(300, 0xC3);

  @Test
  void reopenReconcilesIndexAheadOfBundleInsteadOfCrashLooping(@TempDir Path dir) throws Exception {
    // Persisted index reaches tip C via live applies (all journaled, within the rollback window)...
    try (RocksDbIndex index = RocksDbIndex.open(dir)) {
      index.apply(new IngestBlock(A, 1, List.of()));
      index.apply(new IngestBlock(B, 2, List.of()));
      index.apply(new IngestBlock(C, 3, List.of()));
    }
    // ...but the last projection checkpoint only made it to the earlier settled tip A (the lag an
    // unclean shutdown leaves behind).
    RocksDbBackendFactory.writeProjectionBundle(dir, "preview", "/immutable", A, bundleAt(A));

    // Before the fix this threw IllegalStateException("... manifest tip ... does not match index
    // tip ...") on every reopen — the crash-loop.
    IndexBackend backend =
        assertDoesNotThrow(
            () -> new RocksDbBackendFactory().open(Map.of("--rocksdb-dir", dir.toString())));
    try (backend) {
      assertEquals(A, backend.liveIndex().tip().orElseThrow(), "index rolled back to bundle tip");
      assertTrue(backend.projections().complete(), "bundle restored");
      assertEquals(A, backend.projections().bundle().orElseThrow().tip());
      assertArrayEquals(
          Fixtures.baseAddress(0x01, 0x02),
          backend
              .projections()
              .bundle()
              .orElseThrow()
              .handles()
              .history()
              .get("cardano")
              .get(0)
              .address(),
          "restored projections match the bundle state, not an empty seed");
    }
  }

  /** A minimal projection bundle pinned to {@code tip}, with one observable handle move. */
  private static ProjectionBundleStore.Bundle bundleAt(IndexPoint tip) {
    HandleIndex.Snapshot handles =
        new HandleIndex.Snapshot(
            List.of(),
            tip,
            Map.of(
                "cardano",
                List.of(new HandleIndex.Move(Fixtures.baseAddress(0x01, 0x02), tip.slot()))));
    DexPoolTracker.Snapshot dexPools = new DexPoolTracker.Snapshot(tip, Map.of());
    DexTradeTracker.Snapshot dexTrades =
        new DexTradeTracker.Snapshot(tip, Map.of(), Map.of(), Map.of());
    LedgerProjection.Snapshot ledger =
        new LedgerProjection.Snapshot(
            tip,
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            Set.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            GovState.seeded(Map.of(), Map.of()));
    return new ProjectionBundleStore.Bundle(handles, dexPools, dexTrades, ledger);
  }
}
