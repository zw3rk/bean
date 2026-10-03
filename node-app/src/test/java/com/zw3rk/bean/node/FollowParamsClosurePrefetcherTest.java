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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS97 — the {@code closurePrefetcher} seam {@link FollowParams} adds, in the style {@link
 * FollowParamsTest} already established for every other optional seam: absent by default,
 * round-trips the exact reference when populated, and {@code null} preserves the absent default
 * (not treated as the new seam alone — a new file, since an existing test must not be edited).
 */
final class FollowParamsClosurePrefetcherTest {

  private static final BooleanSupplier RUNNING = () -> true;

  private static FollowParams.Builder minimal(ChainDb chainDb) {
    return FollowParams.builder("relay.example", 3001, 2L, chainDb, RUNNING, 5_000L);
  }

  @Test
  void absentByDefault(@TempDir Path dir) {
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      FollowParams p = minimal(chainDb).build();
      assertTrue(p.closurePrefetcher().isEmpty(), "closurePrefetcher default absent");
    }
  }

  @Test
  void populatedBuilderCarriesTheExactReference(@TempDir Path dir) {
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      EbFoldingBlockSink.ClosurePrefetcher prefetcher = (slot, ebHash) -> {};
      FollowParams p = minimal(chainDb).withClosurePrefetcher(prefetcher).build();
      assertSame(prefetcher, p.closurePrefetcher().orElseThrow());
    }
  }

  @Test
  void withNullPreservesTheAbsentDefault(@TempDir Path dir) {
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      FollowParams p = minimal(chainDb).withClosurePrefetcher(null).build();
      assertTrue(p.closurePrefetcher().isEmpty());
    }
  }
}
