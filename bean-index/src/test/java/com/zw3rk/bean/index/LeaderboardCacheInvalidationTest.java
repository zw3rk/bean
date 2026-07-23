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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.AssetId;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Step 2: the RocksDB backend invalidates only the leaderboard cache(s) whose source data a block
 * actually changed, instead of forcing a full-CF rescan of all three every block. Correctness (the
 * cache always equals a fresh rebuild) is pinned by {@code RocksDbIndexTest.assertSameIndex}; this
 * test pins the optimization: irrelevant blocks do not trigger a rebuild.
 */
class LeaderboardCacheInvalidationTest {

  private static final byte[] ADDR = Fixtures.baseAddress(0x01, 0x02);
  private static final AssetId BEAN = Fixtures.asset(0x0A, "BEAN");

  private static IngestBlock mint(int n, AssetId asset, long qty) {
    return new IngestBlock(
        Fixtures.point(n * 100L, n),
        n,
        List.of(
            Fixtures.btx(
                Fixtures.txMint(
                    n,
                    List.of(),
                    List.of(Fixtures.assetOut(ADDR, 1_000_000L, Fixtures.oneAsset(asset, qty))),
                    Fixtures.oneAsset(asset, qty)))));
  }

  private static IngestBlock adaOnly(int n) {
    return new IngestBlock(
        Fixtures.point(n * 100L, n),
        n,
        List.of(
            Fixtures.btx(Fixtures.tx(n, List.of(), List.of(Fixtures.adaOut(ADDR, 1_000_000L))))));
  }

  private static void query(RocksDbIndex rocks, AssetAnalytics.Ranking ranking) {
    AssetAnalytics.leaderboard(rocks, ranking, 10);
  }

  @Test
  void invalidatesOnlyTheLeaderboardsWhoseDataChanged(@TempDir Path dir) throws IOException {
    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      rocks.apply(mint(1, BEAN, 5)); // a brand-new asset: invalidates all three
      // Populate all three caches.
      query(rocks, AssetAnalytics.Ranking.TOP_SUPPLY);
      query(rocks, AssetAnalytics.Ranking.NEWEST);
      query(rocks, AssetAnalytics.Ranking.MOST_HOLDERS);
      long base = rocks.leaderboardRebuildCount();
      assertTrue(base >= 3, "all three leaderboards should have been built once");

      // (a) An ADA-only block changes no leaderboard data → no cache is rebuilt.
      rocks.apply(adaOnly(2));
      query(rocks, AssetAnalytics.Ranking.TOP_SUPPLY);
      query(rocks, AssetAnalytics.Ranking.NEWEST);
      query(rocks, AssetAnalytics.Ranking.MOST_HOLDERS);
      assertEquals(
          base,
          rocks.leaderboardRebuildCount(),
          "an ADA-only block must not rebuild any leaderboard");

      // (b) Re-minting an existing asset to an existing holder changes supply only. Even though
      // NEWEST and MOST_HOLDERS keep the same ordering, their cached RankedToken rows carry supply.
      rocks.apply(mint(3, BEAN, 10));
      query(rocks, AssetAnalytics.Ranking.NEWEST);
      query(rocks, AssetAnalytics.Ranking.MOST_HOLDERS);
      assertEquals(
          base + 2,
          rocks.leaderboardRebuildCount(),
          "a supply-only change must rebuild NEWEST and MOST_HOLDERS rows");

      // TOP_SUPPLY also rebuilds because both its ordering key and row supply changed.
      query(rocks, AssetAnalytics.Ranking.TOP_SUPPLY);
      assertEquals(
          base + 3,
          rocks.leaderboardRebuildCount(),
          "a supply change must rebuild all three caches");
    }
  }
}
