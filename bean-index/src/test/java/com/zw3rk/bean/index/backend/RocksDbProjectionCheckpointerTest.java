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
package com.zw3rk.bean.index.backend;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.RocksDbIndex;
import com.zw3rk.bean.index.backend.RocksDbProjectionCheckpointer.Checkpoint;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class RocksDbProjectionCheckpointerTest {

  private static final IndexPoint A = Fixtures.point(100, 0xA1);
  private static final IndexPoint B = Fixtures.point(200, 0xB2);

  @Test
  void periodicPersistAdvancesBundleTipTrackingTheIndex(@TempDir Path dir) throws Exception {
    // Part B: re-persisting the bundle as the index advances keeps the on-disk bundle tip tracking
    // the index tip, so a later reopen finds them consistent (a zero-gap reconcile — no roll-back).
    try (RocksDbIndex index = RocksDbIndex.open(dir)) {
      index.apply(new IngestBlock(A, 1, List.of()));
      AtomicReference<IndexPoint> current = new AtomicReference<>(A);
      RocksDbProjectionCheckpointer checkpointer =
          new RocksDbProjectionCheckpointer(
              3600,
              () ->
                  Optional.of(
                      new Checkpoint(
                          current.get(), RocksDbBackendFactoryTest.bundleAt(current.get()))),
              c ->
                  RocksDbBackendFactory.writeProjectionBundle(
                      dir, "preview", "/immutable", c.tip(), c.bundle()));

      checkpointer.persistOnce();
      assertEquals(1, checkpointer.persistedCount());

      index.apply(new IngestBlock(B, 2, List.of()));
      current.set(B);
      checkpointer.persistOnce();
      assertEquals(2, checkpointer.persistedCount(), "bundle re-persisted at the advanced tip");
    }

    // Reopen: index tip B, bundle tip B -> consistent, restored with no reconcile roll-back.
    try (IndexBackend backend =
        new RocksDbBackendFactory().open(Map.of("--rocksdb-dir", dir.toString()))) {
      assertEquals(B, backend.liveIndex().tip().orElseThrow());
      assertTrue(backend.projections().complete());
      assertEquals(B, backend.projections().bundle().orElseThrow().tip());
    }
  }

  @Test
  void scheduledLoopWritesAtLeastOneCheckpoint(@TempDir Path dir) throws Exception {
    CountDownLatch wrote = new CountDownLatch(1);
    RocksDbProjectionCheckpointer checkpointer =
        new RocksDbProjectionCheckpointer(
            1,
            () -> Optional.of(new Checkpoint(A, RocksDbBackendFactoryTest.bundleAt(A))),
            c -> {
              RocksDbBackendFactory.writeProjectionBundle(
                  dir, "preview", "/immutable", c.tip(), c.bundle());
              wrote.countDown();
            });
    checkpointer.start();
    try {
      assertTrue(wrote.await(10, TimeUnit.SECONDS), "the scheduled loop ran a checkpoint");
    } finally {
      checkpointer.close();
    }
  }

  @Test
  void persistOnceIsANoOpWhenNothingToCapture() {
    RocksDbProjectionCheckpointer checkpointer =
        new RocksDbProjectionCheckpointer(
            3600,
            Optional::empty,
            c -> {
              throw new AssertionError("sink must not be called when there is nothing to persist");
            });
    assertDoesNotThrow(checkpointer::persistOnce);
    assertEquals(0, checkpointer.persistedCount());
  }

  @Test
  void persistOnceSwallowsSinkFailure() {
    RocksDbProjectionCheckpointer checkpointer =
        new RocksDbProjectionCheckpointer(
            3600,
            () -> Optional.of(new Checkpoint(A, RocksDbBackendFactoryTest.bundleAt(A))),
            c -> {
              throw new IOException("disk full");
            });
    // Best-effort: a failed checkpoint must never propagate out and disturb ingest.
    assertDoesNotThrow(checkpointer::persistOnce);
    assertEquals(0, checkpointer.persistedCount());
  }

  @Test
  void checkpointRejectsTipNotMatchingBundle() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new Checkpoint(B, RocksDbBackendFactoryTest.bundleAt(A)));
  }

  @Test
  void constructorRejectsNonPositiveInterval() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new RocksDbProjectionCheckpointer(0, Optional::empty, c -> {}));
  }
}
