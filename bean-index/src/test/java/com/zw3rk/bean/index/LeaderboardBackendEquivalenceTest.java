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

import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class LeaderboardBackendEquivalenceTest {

  private static final byte[] ADDR_A = Fixtures.baseAddress(0x01, 0x02);
  private static final byte[] ADDR_B = Fixtures.baseAddress(0x03, 0x04);
  private static final byte[] ADDR_C = Fixtures.baseAddress(0x05, 0x06);

  private static final AssetId FOO = Fixtures.asset(0x10, "FOO");
  private static final AssetId BAR = Fixtures.asset(0x11, "BAR");
  private static final AssetId SAME = Fixtures.asset(0x12, "SAME");
  private static final AssetId LOW_TIE = Fixtures.asset(0x13, "TIE");
  private static final AssetId MID_TIE = Fixtures.asset(0x14, "TIE");
  private static final AssetId HIGH_TIE = Fixtures.asset(0x15, "TIE");
  private static final AssetId MOVE = Fixtures.asset(0x16, "MOVE");
  private static final AssetId BURNED = Fixtures.asset(0x17, "BURN");

  @Test
  void offHeapAndRocksDbLeaderboardsMatchAfterReopen(@TempDir Path dir) throws Exception {
    List<IngestBlock> blocks = leaderboardBlocks();
    InMemoryIndex expected = new InMemoryIndex();
    applyAll(expected, blocks);

    Path lsmDir = dir.resolve("lsm");
    Path rocksDir = dir.resolve("rocks");
    try (OffHeapIndex lsm = new OffHeapIndex(lsmDir, 4096);
        RocksDbIndex rocks = RocksDbIndex.open(rocksDir)) {
      applyAll(lsm, blocks);
      applyAll(rocks, blocks);
      lsm.compact();
      assertLeaderboardsEqual(expected, lsm, rocks);
    }

    try (OffHeapIndex lsm = OffHeapIndex.openExisting(lsmDir);
        RocksDbIndex rocks = RocksDbIndex.open(rocksDir)) {
      assertLeaderboardsEqual(expected, lsm, rocks);
    }
  }

  @Test
  void layeredLsmAndRocksDbLeaderboardsMatchAfterRollback(@TempDir Path dir) throws Exception {
    InMemoryIndex expected = new InMemoryIndex();
    IngestBlock baseBlock = baseLeaderboardBlock();
    List<IngestBlock> liveBlocks = liveLeaderboardBlocks();
    expected.apply(baseBlock);

    try (OffHeapIndex base = new OffHeapIndex(dir.resolve("base"), 4096);
        RocksDbIndex rocks = RocksDbIndex.open(dir.resolve("rocks"))) {
      base.apply(baseBlock);
      base.compact();
      rocks.apply(baseBlock);
      LayeredLsmIndex layered = new LayeredLsmIndex(base);
      applyAll(expected, liveBlocks);
      applyAll(layered, liveBlocks);
      applyAll(rocks, liveBlocks);
      assertLeaderboardsEqual(expected, layered, rocks);

      expected.rollbackTo(baseBlock.point());
      layered.rollbackTo(baseBlock.point());
      rocks.rollbackTo(baseBlock.point());
      assertLeaderboardsEqual(expected, layered, rocks);
    }
  }

  private static void assertLeaderboardsEqual(QueryIndex expected, QueryIndex... actual) {
    for (AssetAnalytics.Ranking ranking : AssetAnalytics.Ranking.values()) {
      for (int limit : List.of(0, 1, 2, 10)) {
        List<AssetAnalytics.RankedToken> expectedRows =
            AssetAnalytics.leaderboard(expected, ranking, limit);
        for (QueryIndex index : actual) {
          assertEquals(
              expectedRows,
              AssetAnalytics.leaderboard(index, ranking, limit),
              ranking + " limit=" + limit + " on " + index.getClass().getSimpleName());
        }
      }
    }
  }

  private static List<IngestBlock> leaderboardBlocks() {
    List<IngestBlock> liveBlocks = liveLeaderboardBlocks();
    return List.of(baseLeaderboardBlock(), liveBlocks.get(0), liveBlocks.get(1));
  }

  private static IngestBlock baseLeaderboardBlock() {
    Transaction foo =
        Fixtures.txMint(
            0x10,
            List.of(),
            List.of(
                Fixtures.assetOut(ADDR_A, 1_000_000L, Fixtures.oneAsset(FOO, 70)),
                Fixtures.assetOut(ADDR_B, 1_000_000L, Fixtures.oneAsset(FOO, 30))),
            Fixtures.oneAsset(FOO, 100));
    Transaction bar =
        Fixtures.txMint(
            0x11,
            List.of(),
            List.of(
                Fixtures.assetOut(ADDR_A, 1_000_000L, Fixtures.oneAsset(BAR, 20)),
                Fixtures.assetOut(ADDR_B, 1_000_000L, Fixtures.oneAsset(BAR, 20)),
                Fixtures.assetOut(ADDR_C, 1_000_000L, Fixtures.oneAsset(BAR, 20))),
            Fixtures.oneAsset(BAR, 60));
    Transaction sameAddress =
        Fixtures.txMint(
            0x12,
            List.of(),
            List.of(
                Fixtures.assetOut(ADDR_A, 1_000_000L, Fixtures.oneAsset(SAME, 5)),
                Fixtures.assetOut(ADDR_A, 1_000_000L, Fixtures.oneAsset(SAME, 7))),
            Fixtures.oneAsset(SAME, 12));
    Transaction lowTie = tieMint(0x13, LOW_TIE, ADDR_A);
    Transaction midTie = tieMint(0x14, MID_TIE, ADDR_B);
    Transaction highTie = tieMint(0x15, HIGH_TIE, ADDR_C);
    Transaction createMove =
        Fixtures.txMint(
            0x16,
            List.of(),
            List.of(Fixtures.assetOut(ADDR_A, 1_000_000L, Fixtures.oneAsset(MOVE, 5))),
            Fixtures.oneAsset(MOVE, 5));
    Transaction move =
        Fixtures.tx(
            0x18,
            List.of(Fixtures.input(0x16, 0)),
            List.of(Fixtures.assetOut(ADDR_B, 1_000_000L, Fixtures.oneAsset(MOVE, 5))));
    return new IngestBlock(
        Fixtures.point(100, 0xA1),
        1,
        List.of(
            Fixtures.btx(foo),
            Fixtures.btx(bar),
            Fixtures.btx(sameAddress),
            Fixtures.btx(lowTie),
            Fixtures.btx(midTie),
            Fixtures.btx(highTie),
            Fixtures.btx(createMove),
            Fixtures.btx(move)));
  }

  private static List<IngestBlock> liveLeaderboardBlocks() {
    IngestBlock mintBurned =
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x20,
                        List.of(),
                        List.of(
                            Fixtures.assetOut(ADDR_C, 1_000_000L, Fixtures.oneAsset(BURNED, 7))),
                        Fixtures.oneAsset(BURNED, 7)))));
    IngestBlock burn =
        new IngestBlock(
            Fixtures.point(300, 0xC3),
            3,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x21,
                        List.of(Fixtures.input(0x20, 0)),
                        List.of(Fixtures.adaOut(ADDR_C, 1_000_000L)),
                        Fixtures.oneAsset(BURNED, -7)))));
    return List.of(mintBurned, burn);
  }

  private static Transaction tieMint(int txFill, AssetId asset, byte[] address) {
    return Fixtures.txMint(
        txFill,
        List.of(),
        List.of(Fixtures.assetOut(address, 1_000_000L, Fixtures.oneAsset(asset, 5))),
        Fixtures.oneAsset(asset, 5));
  }

  private static void applyAll(LiveIndex index, List<IngestBlock> blocks) {
    blocks.forEach(index::apply);
  }

  private static void applyAll(OffHeapIndex index, List<IngestBlock> blocks) {
    blocks.forEach(index::apply);
  }

  private static void applyAll(InMemoryIndex index, List<IngestBlock> blocks) {
    blocks.forEach(index::apply);
  }

  private static void applyAll(LayeredLsmIndex index, List<IngestBlock> blocks) {
    blocks.forEach(index::apply);
  }
}
