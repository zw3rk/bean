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

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.index.AssetAnalytics;
import com.zw3rk.bean.index.AssetAnalytics.RankedToken;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.index.RocksDbIndex;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression: the RocksDB {@code TOP_SUPPLY} / {@code NEWEST} leaderboards served a <b>stale
 * holderCount</b> after a spend-only block.
 *
 * <p>{@code RocksDbIndex.apply()}'s selective cache invalidation (ADR-0039 "Step 2") dropped {@code
 * topSupplyCache}/{@code newestCache} only when supply / first-mint changed, and {@code
 * mostHoldersCache} only when the holder count changed. But <em>every</em> ranking's {@link
 * RankedToken} carries the asset's {@code holderCount} (materialized at cache-build time). So the
 * common case — a spend/transfer that decrements a holder count without touching supply — left the
 * cached {@code TOP_SUPPLY}/{@code NEWEST} rows serving the pre-spend holderCount while the
 * maintained {@code ASSET_HOLDER_COUNT} projection (and thus {@code MOST_HOLDERS}) was already
 * correct.
 *
 * <p>Repro: mint FOO to one address, query {@code TOP_SUPPLY}+{@code NEWEST} (which builds their
 * caches with holderCount=1), then apply a block that spends that only UTxO. The correct post-spend
 * holderCount is 0 (the asset has no holders) — {@code MOST_HOLDERS} returns no rows — but the two
 * cached leaderboards reported 1 before the fix. The fix invalidates all three caches on any holder
 * count change.
 */
final class Regression_leaderboard_holdercount_stale_after_spend {

  private static final AssetId FOO = Fixtures.asset(0x10, "FOO");
  private static final byte[] ADDR_A = Fixtures.baseAddress(0x01, 0x02);
  private static final byte[] ADDR_B = Fixtures.baseAddress(0x03, 0x04);

  @Test
  void topSupplyAndNewestHolderCountFollowASpendOnlyBlock(@TempDir Path dir) throws Exception {
    IngestBlock mint =
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x10,
                        List.of(),
                        List.of(Fixtures.assetOut(ADDR_A, 2_000_000L, Fixtures.oneAsset(FOO, 100))),
                        Fixtures.oneAsset(FOO, 100)))));
    // Spend the only FOO-holding UTxO with an ADA-only output: no supply/first-mint change, holder
    // count for FOO drops 1 -> 0. This is the spend-only case the selective invalidation missed.
    IngestBlock spend =
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(
                        0x20,
                        List.of(Fixtures.input(0x10, 0)),
                        List.of(Fixtures.adaOut(ADDR_B, 1_900_000L))))));

    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      rocks.apply(mint);
      // Build the TOP_SUPPLY + NEWEST caches while FOO still has a holder (count 1).
      assertEquals(
          1, holderCount(rocks, AssetAnalytics.Ranking.TOP_SUPPLY), "top_supply pre-spend");
      assertEquals(1, holderCount(rocks, AssetAnalytics.Ranking.NEWEST), "newest pre-spend");

      rocks.apply(spend);

      // The maintained projection is authoritative: FOO now has 0 holders.
      assertEquals(
          0,
          AssetAnalytics.leaderboard(rocks, AssetAnalytics.Ranking.MOST_HOLDERS, 10).size(),
          "MOST_HOLDERS drops the now-holderless asset");
      // TOP_SUPPLY/NEWEST still list FOO (supply is unchanged by a spend), but their holderCount
      // must reflect the spend — 0, not the stale pre-spend 1.
      assertEquals(
          0, holderCount(rocks, AssetAnalytics.Ranking.TOP_SUPPLY), "top_supply holderCount stale");
      assertEquals(
          0, holderCount(rocks, AssetAnalytics.Ranking.NEWEST), "newest holderCount stale");
    }
  }

  /** The holderCount of FOO's row on {@code ranking} (FOO is the only asset in the corpus). */
  private static int holderCount(RocksDbIndex rocks, AssetAnalytics.Ranking ranking) {
    return AssetAnalytics.leaderboard(rocks, ranking, 10).stream()
        .filter(t -> t.asset().equals(KalxasFixtures.asset(FOO)))
        .map(RankedToken::holderCount)
        .findFirst()
        .orElseThrow();
  }
}
