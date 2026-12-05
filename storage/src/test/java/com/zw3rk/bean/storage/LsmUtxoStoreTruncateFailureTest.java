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

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A failed reset must preserve the live generation, including its memtable and run leases. */
class LsmUtxoStoreTruncateFailureTest {
  @Test
  void manifestFailurePreservesLiveStateAndAllowsRetry(@TempDir Path dir) throws Exception {
    for (var fault :
        List.of(
            RollbackUtxoStoreSupport.FaultPoint.MANIFEST_TEMP_FSYNC,
            RollbackUtxoStoreSupport.FaultPoint.MANIFEST_PUBLISH,
            RollbackUtxoStoreSupport.FaultPoint.MANIFEST_DIRECTORY_FSYNC)) {
      Path root = dir.resolve(fault.name());
      byte[] persistedKey = new byte[32];
      byte[] pendingKey = new byte[32];
      pendingKey[31] = 1;
      try (var store = LsmUtxoStore.create(root, BloomFilter.DEFAULT_BITS_PER_KEY)) {
        store.put(persistedKey, 0, new byte[] {1}, 10);
        store.flush(10);
        store.put(pendingKey, 0, new byte[] {2}, 11);
        try (AutoCloseable ignored =
            RollbackUtxoStoreSupport.runAtForTest(
                fault,
                () -> {
                  // The manifest writer must still see the entire old live generation.
                  assertEquals(1, store.runCount());
                  assertEquals(10, store.highestFlushedSlot());
                  assertEquals(1, store.memtableSize());
                  throw new RollbackUtxoStoreSupport.InjectedFailure(fault.name());
                })) {
          assertThrows(RollbackUtxoStoreSupport.InjectedFailure.class, store::truncate);
        }
        assertEquals(1, store.runCount(), fault.name());
        assertEquals(10, store.highestFlushedSlot(), fault.name());
        assertEquals(1, store.memtableSize(), fault.name());
        assertArrayEquals(new byte[] {1}, store.get(persistedKey, 0).orElseThrow());
        assertArrayEquals(new byte[] {2}, store.get(pendingKey, 0).orElseThrow());
        store.flush(11); // The failed manifest temporary must not wedge the surviving writer.
      }
      try (var reopened = LsmUtxoStore.open(root, BloomFilter.DEFAULT_BITS_PER_KEY)) {
        assertArrayEquals(new byte[] {1}, reopened.get(persistedKey, 0).orElseThrow());
        assertArrayEquals(new byte[] {2}, reopened.get(pendingKey, 0).orElseThrow());
        reopened.truncate();
        assertEquals(0, reopened.runCount());
        assertEquals(-1, reopened.highestFlushedSlot());
      }
      try (var empty = LsmUtxoStore.open(root, BloomFilter.DEFAULT_BITS_PER_KEY)) {
        assertEquals(0, empty.runCount());
        assertEquals(-1, empty.highestFlushedSlot());
      }
    }
  }
}
