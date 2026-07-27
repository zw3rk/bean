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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.index.AssetAnalytics;
import com.zw3rk.bean.index.AssetAnalytics.RankedToken;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.index.RocksDbIndex;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * FIX-LB1 regression: every cached leaderboard row must reflect a same-holder re-mint.
 *
 * <p>Each leaderboard cache stores a complete {@link RankedToken}, including its supply. A re-mint
 * to an address that already holds the asset changes supply without changing the holder count or
 * first-mint slot. Selective invalidation used to rebuild only {@code TOP_SUPPLY}, leaving {@code
 * MOST_HOLDERS} and {@code NEWEST} with stale embedded supplies.
 */
final class Regression_leaderboard_supply_stale_after_remint {

  private static final byte[] ADDR = Fixtures.baseAddress(0x01, 0x02);
  private static final AssetId FOO = Fixtures.asset(0x10, "FOO");

  @Test
  void everyLeaderboardReflectsSameHolderRemint(@TempDir Path dir) throws Exception {
    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      rocks.apply(mint(1, 5));

      // Materialize every cache at supply=5.
      for (AssetAnalytics.Ranking ranking : AssetAnalytics.Ranking.values()) {
        assertEquals(BigInteger.valueOf(5), supply(rocks, ranking), "pre-remint " + ranking);
      }

      // The same address receives another FOO output: supply changes 5 -> 15, holders stay at 1.
      rocks.apply(mint(2, 10));
      assertEquals(
          BigInteger.valueOf(15),
          rocks.assetSupply(KalxasFixtures.asset(FOO)),
          "persisted supply projection");
      assertEquals(
          1, AssetAnalytics.holderCount(rocks, KalxasFixtures.asset(FOO)), "same holder");

      assertAll(
          () ->
              assertEquals(
                  BigInteger.valueOf(15),
                  supply(rocks, AssetAnalytics.Ranking.TOP_SUPPLY),
                  "top_supply"),
          () ->
              assertEquals(
                  BigInteger.valueOf(15),
                  supply(rocks, AssetAnalytics.Ranking.MOST_HOLDERS),
                  "most_holders"),
          () ->
              assertEquals(
                  BigInteger.valueOf(15), supply(rocks, AssetAnalytics.Ranking.NEWEST), "newest"));
    }
  }

  private static IngestBlock mint(int n, long qty) {
    return new IngestBlock(
        Fixtures.point(n * 100L, n),
        n,
        List.of(
            Fixtures.btx(
                Fixtures.txMint(
                    n,
                    List.of(),
                    List.of(Fixtures.assetOut(ADDR, 1_000_000L, Fixtures.oneAsset(FOO, qty))),
                    Fixtures.oneAsset(FOO, qty)))));
  }

  private static BigInteger supply(RocksDbIndex rocks, AssetAnalytics.Ranking ranking) {
    return AssetAnalytics.leaderboard(rocks, ranking, 10).stream()
        .filter(row -> row.asset().equals(KalxasFixtures.asset(FOO)))
        .map(RankedToken::supply)
        .findFirst()
        .orElseThrow();
  }
}
