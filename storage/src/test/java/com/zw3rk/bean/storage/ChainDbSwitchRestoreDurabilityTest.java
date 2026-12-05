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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

final class ChainDbSwitchRestoreDurabilityTest {
  @Test
  @Timeout(30)
  void restoresSuffixAfterVolatileAncestor(@TempDir Path dir) throws Exception {
    restoresSuffix(dir, 1);
  }

  @Test
  @Timeout(30)
  void restoresSuffixAfterSettledAncestor(@TempDir Path dir) throws Exception {
    restoresSuffix(dir, 0);
  }

  private static void restoresSuffix(Path dir, int ancestor) throws Exception {
    ImmutableDb immutable = new ImmutableDb(dir);
    immutable.append(0, 0, hash(0), new byte[] {0}, new byte[] {0}, false);
    ChainDb db = new ChainDb(immutable, 100, null, null, immutable::sync, 60_000);
    AtomicInteger adopted = new AtomicInteger();
    try (var syncer = Executors.newSingleThreadExecutor()) {
      for (int n = 1; n <= 3; n++) {
        assertTrue(db.addBlock(block(n, n, n - 1)));
      }
      db.adoptionObserver((bn, slot, hash) -> adopted.incrementAndGet());
      db.setMidSwitchHookForTest(
          () -> {
            // Fail the force on another thread after rollback, before mutation admission for
            // the next append. The switch owns the ChainDb lock, as it does in production.
            try {
              syncer
                  .submit(
                      () -> {
                        try (AutoCloseable fault =
                            RollbackUtxoStoreSupport.runAtForTest(
                                RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_SEGMENT_FSYNC,
                                () -> {
                                  throw new RollbackUtxoStoreSupport.InjectedFailure("EIO");
                                })) {
                          assertThrows(RuntimeException.class, immutable::sync);
                        }
                        return null;
                      })
                  .get(5, TimeUnit.SECONDS);
            } catch (Exception failure) {
              throw new AssertionError(failure);
            }
            assertTrue(immutable.durabilityFailed());
            assertArrayEquals(hash(3), db.tip().orElseThrow().hash(), "bulk tip stays published");
          });
      assertThrows(
          StorageException.class,
          () -> db.switchToFork(hash(ancestor), List.of(block(ancestor + 1, 99, ancestor))));
      assertArrayEquals(hash(3), db.tip().orElseThrow().hash());
      for (int n = 0; n <= 3; n++) {
        assertArrayEquals(hash(n), db.get(hash(n)).orElseThrow().hash());
      }
      assertTrue(db.get(hash(99)).isEmpty());
      assertEquals(0, adopted.get(), "failed switches and restoration are not adoptions");
      assertThrows(StorageException.class, () -> db.addBlock(block(4, 4, 3)));
      assertThrows(StorageException.class, () -> db.rollbackTo(hash(1)));
    } finally {
      assertThrows(StorageException.class, db::close);
    }
  }

  private static ChainDb.Block block(int n, int identity, int parent) {
    return new ChainDb.Block(
        n, n, hash(identity), hash(parent), new byte[] {(byte) identity}, new byte[] {(byte) n});
  }

  private static byte[] hash(int n) {
    byte[] hash = new byte[32];
    hash[31] = (byte) n;
    return hash;
  }
}
