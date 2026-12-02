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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

final class ChainDbSyncFailureLatchTest {
  @Test
  @Timeout(30)
  void poisonedSyncStopsAdoptionAndDeferredSettlement(@TempDir Path dir) throws Exception {
    ImmutableDb immutable = new ImmutableDb(dir);
    CountDownLatch failed = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    AtomicReference<String> thread = new AtomicReference<>();
    AtomicInteger announced = new AtomicInteger();
    ChainDb db =
        new ChainDb(
            immutable,
            1,
            null,
            () -> syncWithFault(immutable),
            10,
            (t, e) -> {
              thread.set(t.getName());
              failure.set(e);
              failed.countDown();
            });
    db.adoptionObserver((bn, sl, hash) -> announced.incrementAndGet());
    try {
      assertTrue(db.addBlock(block(0)));
      assertTrue(db.addBlock(block(1)));
      assertTrue(failed.await(10, TimeUnit.SECONDS), "fatal fsync must reach the handler");
      assertEquals("chaindb-syncer", thread.get());
      assertTrue(failure.get() instanceof RuntimeException);
      assertTrue(immutable.tipSlot().isEmpty(), "failed force cannot publish a durable tip");
      long version = db.tipVersion();
      long bytes = Files.size(dir.resolve("seg-00000000.dat"));
      assertThrows(StorageException.class, () -> db.addBlock(block(2)));
      assertThrows(
          StorageException.class, () -> db.addBlockTimed(block(2), new long[ChainDb.TIMED_LEN]));
      assertThrows(StorageException.class, db::awaitSettled);
      assertThrows(StorageException.class, db::sync);
      for (boolean fsync : new boolean[] {false, true}) {
        assertThrows(
            StorageException.class,
            () -> immutable.append(1, 1, hash(1), new byte[] {1}, new byte[] {1}, fsync));
      }
      assertEquals(bytes, Files.size(dir.resolve("seg-00000000.dat")));
      assertEquals(1, immutable.size());
      assertEquals(version, db.tipVersion(), "no failed adoption is announced");
      assertEquals(2, announced.get());
    } finally {
      assertThrows(StorageException.class, db::close);
    }
  }

  @Test
  void poisonedSegmentRejectsDeferredAppendBeforeWriting(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("segment.dat");
    try (Segment segment = new Segment(0, file)) {
      segment.append(0, 0, hash(0), new byte[] {0}, new byte[] {0}, false);
      try (AutoCloseable hook =
          RollbackUtxoStoreSupport.runAtForTest(
              RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_SEGMENT_FSYNC,
              () -> {
                throw new RollbackUtxoStoreSupport.InjectedFailure("permanent EIO");
              })) {
        assertThrows(RuntimeException.class, segment::sync);
      }
      long bytes = Files.size(file);
      assertThrows(
          StorageException.class,
          () -> segment.append(1, 1, hash(1), new byte[] {1}, new byte[] {1}, false));
      assertEquals(bytes, Files.size(file));
    }
  }

  private static void syncWithFault(ImmutableDb immutable) {
    // Fault hooks are thread-local: install this on the syncer, not on the JUnit caller.
    try (AutoCloseable hook =
        RollbackUtxoStoreSupport.runAtForTest(
            RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_SEGMENT_FSYNC,
            () -> {
              throw new RollbackUtxoStoreSupport.InjectedFailure("permanent EIO");
            })) {
      immutable.sync();
    } catch (RuntimeException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new AssertionError(failure);
    }
  }

  private static ChainDb.Block block(int n) {
    return new ChainDb.Block(
        n,
        n,
        hash(n),
        n == 0 ? new byte[0] : hash(n - 1),
        new byte[] {(byte) n},
        new byte[] {(byte) n});
  }

  private static byte[] hash(int n) {
    byte[] hash = new byte[32];
    hash[31] = (byte) n;
    return hash;
  }
}
