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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD14: {@code ReplayBenchmarkMain} reused any {@code --utxo-cache} that held a {@code utxo.idx},
 * with no binding to the snapshot being replayed. (+) a cache bound to this snapshot opens. (-) a
 * cache with no binding, or bound to another snapshot, is refused.
 */
final class Regression_zd14_replay_utxo_cache_is_bound_to_snapshot {

  private static final byte[] TX_ID = new byte[32];
  private static final byte[] VALUE = {9, 8, 7};

  private static Path cacheWithEntry(Path dir) throws Exception {
    Path cache = dir.resolve("cache");
    try (RawUtxoStore built =
        RawUtxoStore.build(cache, List.of(new RawUtxoStore.Entry(TX_ID, 0, VALUE)).iterator())) {
      assertArrayEquals(VALUE, built.get(TX_ID, 0).orElseThrow());
    }
    return cache;
  }

  @Test
  void aCacheBoundToThisSnapshotIsReused(@TempDir Path dir) throws Exception {
    Path cache = cacheWithEntry(dir);
    LedgerPoint point = new LedgerPoint(500L, new byte[32]);
    Files.writeString(
        cache.resolve(ReplayBenchmarkMain.CACHE_BINDING),
        ReplayBenchmarkMain.cacheBinding(0, point));
    try (RawUtxoStore opened =
        ReplayBenchmarkMain.openOrBuildUtxo(cache, dir.resolve("no-tables"), 0, point)) {
      assertArrayEquals(VALUE, opened.get(TX_ID, 0).orElseThrow());
    }
  }

  @Test
  void aCacheWithNoBindingIsRefused(@TempDir Path dir) throws Exception {
    Path cache = cacheWithEntry(dir);
    LedgerPoint point = new LedgerPoint(500L, new byte[32]);
    assertThrows(
        IllegalStateException.class,
        () -> ReplayBenchmarkMain.openOrBuildUtxo(cache, dir.resolve("no-tables"), 0, point));
  }

  @Test
  void aCacheBoundToAnotherSnapshotOrNetworkIsRefused(@TempDir Path dir) throws Exception {
    Path cache = cacheWithEntry(dir);
    LedgerPoint built = new LedgerPoint(500L, new byte[32]);
    Files.writeString(
        cache.resolve(ReplayBenchmarkMain.CACHE_BINDING),
        ReplayBenchmarkMain.cacheBinding(0, built));
    byte[] otherHash = new byte[32];
    otherHash[0] = 1;
    LedgerPoint otherSnapshot = new LedgerPoint(500L, otherHash);
    assertThrows(
        IllegalStateException.class,
        () ->
            ReplayBenchmarkMain.openOrBuildUtxo(cache, dir.resolve("no-tables"), 0, otherSnapshot));
    assertThrows(
        IllegalStateException.class,
        () -> ReplayBenchmarkMain.openOrBuildUtxo(cache, dir.resolve("no-tables"), 1, built));
  }
}
