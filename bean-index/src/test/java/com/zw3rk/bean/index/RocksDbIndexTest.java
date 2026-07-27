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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.InMemoryIndex.MetadataEntry;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.WitnessSet.Redeemer;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.ColumnFamilyDescriptor;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.ColumnFamilyOptions;
import org.rocksdb.DBOptions;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.RocksIterator;

final class RocksDbIndexTest {

  private static final byte[] ADDR_A = Fixtures.baseAddress(0x01, 0x02);
  private static final byte[] ADDR_B = Fixtures.baseAddress(0x03, 0x04);
  private static final byte[] ADDR_C = Fixtures.baseAddress(0x05, 0x06);
  private static final AssetId BEAN = Fixtures.asset(0x0A, "BEAN");
  private static final MultiAsset FIVE_BEAN = Fixtures.oneAsset(BEAN, 5);
  private static final byte[] INLINE_DATUM = new byte[] {(byte) 0xd8, 0x79, (byte) 0x80};
  private static final byte[] WITNESS_DATUM = new byte[] {(byte) 0x82, 0x01, 0x02};
  private static final byte[] REDEEMER = new byte[] {0x44, 0x45, 0x46};

  private static final IndexPoint A = Fixtures.point(100, 0xA1);
  private static final IndexPoint B = Fixtures.point(200, 0xB2);
  private static final IndexPoint C = Fixtures.point(300, 0xC3);
  private static final IndexPoint B_PRIME = Fixtures.point(250, 0xBB);

  private static String hex(byte[] bytes) {
    return HexFormat.of().formatHex(bytes);
  }

  @Test
  void publicNativeSurfaceIsMonitorGuarded() {
    for (Method method : RocksDbIndex.class.getDeclaredMethods()) {
      int modifiers = method.getModifiers();
      if (!Modifier.isPublic(modifiers) || Modifier.isStatic(modifiers) || method.isSynthetic()) {
        continue;
      }
      assertTrue(
          Modifier.isSynchronized(modifiers),
          method.getName() + " must synchronize to guard RocksDB native handles against close");
    }
  }

  @Test
  void matchesInMemoryAfterApplyAndRestart(@TempDir Path dir) throws IOException {
    InMemoryIndex heap = new InMemoryIndex();
    applyCanonicalChain(heap);

    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      applyCanonicalChain(rocks);
      assertSameIndex(heap, rocks);
    }

    try (RocksDbIndex reopened = RocksDbIndex.open(dir)) {
      assertSameIndex(heap, reopened);
    }
  }

  @Test
  void restartQueriesAssetStoredUnderPinnedLegacyPolicyThenNameKey(@TempDir Path dir)
      throws Exception {
    byte[] legacyKey =
        HexFormat.of()
            .parseHex("0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a" + "4245414e");
    com.zw3rk.bean.kalxas.model.AssetId legacyAsset =
        IndexCodecs.assetIdFromKey(legacyKey);
    assertEquals(KalxasFixtures.asset(BEAN), legacyAsset);
    assertArrayEquals(legacyKey, IndexCodecs.assetKey(legacyAsset));

    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      rocks.apply(sameBlockTwoMintsTwoHolders());
    }
    mutateDb(
        dir,
        (db, cf) -> db.put(cf.get("assetSupply"), legacyKey, BigInteger.valueOf(12).toByteArray()));

    try (RocksDbIndex reopened = RocksDbIndex.open(dir)) {
      assertEquals(BigInteger.valueOf(12), reopened.assetSupply(legacyAsset));
      assertEquals(2, reopened.matchesByAsset(legacyAsset).size());
      assertEquals(400L, reopened.assetFirstMintSlot(legacyAsset).orElseThrow());
    }
  }

  @Test
  void sameBlockAssetDeltasAccumulateBeforeWriteBatchCommit(@TempDir Path dir) throws IOException {
    IngestBlock block = sameBlockTwoMintsTwoHolders();
    InMemoryIndex expected = new InMemoryIndex();
    expected.apply(block);

    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      rocks.apply(block);
      assertSameIndex(expected, rocks);
      assertEquals(
          BigInteger.valueOf(12),
          rocks.assetSupply(KalxasFixtures.asset(BEAN)),
          "same-block mints sum");
      assertEquals(
          2,
          AssetAnalytics.leaderboard(rocks, AssetAnalytics.Ranking.MOST_HOLDERS, 1)
              .get(0)
              .holderCount(),
          "same-block new holders are counted");
    }

    try (RocksDbIndex reopened = RocksDbIndex.open(dir)) {
      assertSameIndex(expected, reopened);
    }
  }

  @Test
  void rollbackRestoresSameBlockAssetDeltasFromJournal(@TempDir Path dir) throws IOException {
    IngestBlock block = sameBlockTwoMintsTwoHolders();
    InMemoryIndex expected = new InMemoryIndex();
    expected.apply(block);
    expected.rollbackToOrigin();

    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      rocks.apply(block);
      rocks.rollbackToOrigin();
      assertSameIndex(expected, rocks);
      assertEquals(
          BigInteger.ZERO,
          rocks.assetSupply(KalxasFixtures.asset(BEAN)),
          "same-block supply rollback");
      assertTrue(
          AssetAnalytics.leaderboard(rocks, AssetAnalytics.Ranking.MOST_HOLDERS, 10).isEmpty(),
          "same-block holder-count rollback");
    }
  }

  @Test
  void sameBlockAssetDeltasAccumulateByAddressBeforeWriteBatchCommit(@TempDir Path dir)
      throws IOException {
    IngestBlock block = sameBlockTwoMintsSameHolder();
    InMemoryIndex expected = new InMemoryIndex();
    expected.apply(block);

    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      rocks.apply(block);
      assertSameIndex(expected, rocks);
      assertEquals(
          BigInteger.valueOf(12),
          rocks.assetSupply(KalxasFixtures.asset(BEAN)),
          "same-block mints sum");
      assertEquals(
          Map.of(hex(ADDR_A), BigInteger.valueOf(12)),
          AssetAnalytics.holders(rocks, KalxasFixtures.asset(BEAN)),
          "same-address quantities sum before holder-count projection update");
      assertEquals(
          1,
          AssetAnalytics.leaderboard(rocks, AssetAnalytics.Ranking.MOST_HOLDERS, 1)
              .get(0)
              .holderCount(),
          "same-address outputs are one holder");
    }

    try (RocksDbIndex reopened = RocksDbIndex.open(dir)) {
      assertSameIndex(expected, reopened);
      assertEquals(
          Map.of(hex(ADDR_A), BigInteger.valueOf(12)),
          AssetAnalytics.holders(reopened, KalxasFixtures.asset(BEAN)));
    }
  }

  @Test
  void sameBlockCreateThenSpendSeesPendingOutput(@TempDir Path dir) throws IOException {
    IngestBlock block = sameBlockCreateThenSpend();
    InMemoryIndex expected = new InMemoryIndex();
    expected.apply(block);

    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      rocks.apply(block);
      assertSameIndex(expected, rocks);
      assertFalse(rocks.getMatch(new OutputRef(Fixtures.txId(0x50), 0)).orElseThrow().isUnspent());
      assertTrue(rocks.getMatch(new OutputRef(Fixtures.txId(0x51), 0)).orElseThrow().isUnspent());
      assertEquals(
          1,
          AssetAnalytics.leaderboard(rocks, AssetAnalytics.Ranking.MOST_HOLDERS, 1)
              .get(0)
              .holderCount());
    }
  }

  @Test
  void settledBackfillReopensAndLiveRollbackStopsAtSettledTip(@TempDir Path dir) throws Exception {
    InMemoryIndex settled = new InMemoryIndex();
    settled.apply(blockA());
    settled.apply(blockB());

    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      rocks.applySettled(blockA());
      rocks.applySettled(blockB());
      rocks.finishSettledBackfill();
      assertSameIndex(settled, rocks);
    }

    assertTrue(rollbackJournalSlots(dir).isEmpty(), "settled backfill skips rollback journals");
    assertEquals(0, rollbackOrderCount(dir));

    try (RocksDbIndex reopened = RocksDbIndex.open(dir)) {
      assertSameIndex(settled, reopened);

      InMemoryIndex withLive = new InMemoryIndex();
      withLive.apply(blockA());
      withLive.apply(blockB());
      withLive.apply(blockC());
      reopened.apply(blockC());
      assertSameIndex(withLive, reopened);

      reopened.rollbackTo(B);
      assertSameIndex(settled, reopened);
      assertThrows(IllegalArgumentException.class, () -> reopened.rollbackTo(A));
    }
  }

  @Test
  void settledBackfillRebuildsHolderProjectionOnFinish(@TempDir Path dir) throws IOException {
    IngestBlock block = sameBlockCreateThenSpend();
    InMemoryIndex expected = new InMemoryIndex();
    expected.apply(block);

    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      rocks.applySettled(block);
      rocks.finishSettledBackfill();

      assertEquals(expected.allMatches(), rocks.allMatches());
      assertFalse(rocks.getMatch(new OutputRef(Fixtures.txId(0x50), 0)).orElseThrow().isUnspent());
      assertTrue(rocks.getMatch(new OutputRef(Fixtures.txId(0x51), 0)).orElseThrow().isUnspent());
      assertEquals(
          1,
          AssetAnalytics.leaderboard(rocks, AssetAnalytics.Ranking.MOST_HOLDERS, 1)
              .get(0)
              .holderCount());
    }

    try (RocksDbIndex reopened = RocksDbIndex.open(dir)) {
      assertEquals(expected.allMatches(), reopened.allMatches());
      assertEquals(
          1,
          AssetAnalytics.leaderboard(reopened, AssetAnalytics.Ranking.MOST_HOLDERS, 1)
              .get(0)
              .holderCount());
    }
  }

  @Test
  void leaderboardTieAtLimitMatchesInMemoryAssetIdOrdering(@TempDir Path dir) throws IOException {
    AssetId low = Fixtures.asset(0x01, "TIE");
    AssetId mid = Fixtures.asset(0x02, "TIE");
    AssetId high = Fixtures.asset(0x03, "TIE");
    IngestBlock block = equalRankAssets(low, mid, high);
    InMemoryIndex expected = new InMemoryIndex();
    expected.apply(block);

    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      rocks.apply(block);
      assertSameIndex(expected, rocks);
      assertTieAtLimitOrder(rocks, high, mid);
    }

    try (RocksDbIndex reopened = RocksDbIndex.open(dir)) {
      assertSameIndex(expected, reopened);
      assertTieAtLimitOrder(reopened, high, mid);
    }
  }

  @Test
  void newestLeaderboardExcludesBurnedAssetAcrossBackends(@TempDir Path dir) throws IOException {
    AssetId burned = Fixtures.asset(0x0C, "BURN");
    List<IngestBlock> blocks = burnedNewestFixture(burned);
    InMemoryIndex expected = new InMemoryIndex();
    blocks.forEach(expected::apply);

    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      blocks.forEach(rocks::apply);
      assertSameIndex(expected, rocks);
      assertEquals(List.of(KalxasFixtures.asset(BEAN)), newestAssets(rocks));
    }

    try (RocksDbIndex reopened = RocksDbIndex.open(dir)) {
      assertSameIndex(expected, reopened);
      assertEquals(List.of(KalxasFixtures.asset(BEAN)), newestAssets(reopened));
    }
  }

  @Test
  void concurrentCloseIsIdempotentAndReopenable(@TempDir Path dir) throws Exception {
    IngestBlock block = sameBlockTwoMintsTwoHolders();
    InMemoryIndex expected = new InMemoryIndex();
    expected.apply(block);

    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      rocks.apply(block);
      int workers = 8;
      ExecutorService pool = Executors.newFixedThreadPool(workers);
      CountDownLatch ready = new CountDownLatch(workers);
      CountDownLatch start = new CountDownLatch(1);
      List<Future<?>> closes = new ArrayList<>();
      try {
        for (int i = 0; i < workers; i++) {
          closes.add(
              pool.submit(
                  () -> {
                    ready.countDown();
                    start.await();
                    rocks.close();
                    return null;
                  }));
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS), "close workers ready");
        start.countDown();
        for (Future<?> close : closes) {
          close.get(5, TimeUnit.SECONDS);
        }
      } finally {
        start.countDown();
        pool.shutdownNow();
      }
    }

    try (RocksDbIndex reopened = RocksDbIndex.open(dir)) {
      assertSameIndex(expected, reopened);
    }
  }

  @Test
  void concurrentMixedReadsAndCloseDoNotUseFreedNativeHandles(@TempDir Path dir) throws Exception {
    IngestBlock block = sameBlockTwoMintsTwoHolders();
    InMemoryIndex expected = new InMemoryIndex();
    expected.apply(block);

    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      rocks.apply(block);
      int readers = 12;
      int closers = 3;
      ExecutorService pool = Executors.newFixedThreadPool(readers + closers);
      CountDownLatch ready = new CountDownLatch(readers + closers);
      CountDownLatch start = new CountDownLatch(1);
      List<Future<?>> tasks = new ArrayList<>();
      try {
        for (int i = 0; i < readers; i++) {
          final int readerId = i;
          tasks.add(
              pool.submit(
                  () -> {
                    ready.countDown();
                    start.await();
                    for (int n = 0; n < 2_000; n++) {
                      try {
                        mixedRocksDbRead(rocks, readerId + n);
                      } catch (IllegalStateException closed) {
                        assertEquals("RocksDB index is closed", closed.getMessage());
                        return null;
                      }
                    }
                    return null;
                  }));
        }
        for (int i = 0; i < closers; i++) {
          tasks.add(
              pool.submit(
                  () -> {
                    ready.countDown();
                    start.await();
                    rocks.close();
                    return null;
                  }));
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS), "read/close workers ready");
        start.countDown();
        for (Future<?> task : tasks) {
          task.get(30, TimeUnit.SECONDS);
        }
      } finally {
        start.countDown();
        pool.shutdownNow();
      }
    }

    try (RocksDbIndex reopened = RocksDbIndex.open(dir)) {
      assertSameIndex(expected, reopened);
    }
  }

  @Test
  void missingSupplyProjectionMarkerRebuildsFromMintHistory(@TempDir Path dir) throws Exception {
    IngestBlock block = sameBlockTwoMintsTwoHolders();
    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      rocks.apply(block);
    }

    mutateDb(
        dir,
        (db, cf) -> {
          db.put(
              cf.get("assetSupply"),
              IndexCodecs.assetKey(KalxasFixtures.asset(BEAN)),
              BigInteger.valueOf(7).toByteArray());
          db.delete(cf.get("meta"), utf8("supplyProjectionVersion"));
        });

    try (RocksDbIndex reopened = RocksDbIndex.open(dir)) {
      assertEquals(BigInteger.valueOf(12), reopened.assetSupply(KalxasFixtures.asset(BEAN)));
      reopened.rollbackToOrigin();
      assertEquals(BigInteger.ZERO, reopened.assetSupply(KalxasFixtures.asset(BEAN)));
      assertTrue(
          AssetAnalytics.leaderboard(reopened, AssetAnalytics.Ranking.TOP_SUPPLY, 10).isEmpty());
    }
  }

  @Test
  void missingHolderProjectionMarkerRebuildsFromMatches(@TempDir Path dir) throws Exception {
    IngestBlock block = sameBlockTwoMintsTwoHolders();
    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      rocks.apply(block);
    }

    mutateDb(
        dir,
        (db, cf) -> {
          db.put(
              cf.get("assetHolderCount"),
              IndexCodecs.assetKey(KalxasFixtures.asset(BEAN)),
              longBytes(99));
          db.delete(cf.get("meta"), utf8("holderProjectionVersion"));
        });

    try (RocksDbIndex reopened = RocksDbIndex.open(dir)) {
      assertEquals(
          2,
          AssetAnalytics.leaderboard(reopened, AssetAnalytics.Ranking.MOST_HOLDERS, 1)
              .get(0)
              .holderCount());
      reopened.rollbackToOrigin();
      assertTrue(
          AssetAnalytics.leaderboard(reopened, AssetAnalytics.Ranking.MOST_HOLDERS, 10).isEmpty());
    }
  }

  @Test
  void seededReopenWithCurrentHolderProjectionDoesNotRebuild(@TempDir Path dir) throws IOException {
    IngestBlock block = sameBlockTwoMintsTwoHolders();
    InMemoryIndex expected = new InMemoryIndex();
    expected.apply(block);

    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      rocks.apply(block);
    }

    try (RocksDbIndex reopened = RocksDbIndex.open(dir)) {
      assertFalse(
          reopened.startupTimings().holderProjectionRebuilt(),
          "current holder projection state must avoid seeded-reopen rebuild");
      assertSameIndex(expected, reopened);
    }
  }

  @Test
  void staleHolderProjectionTipTriggersRebuild(@TempDir Path dir) throws Exception {
    IngestBlock block = sameBlockTwoMintsTwoHolders();
    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      rocks.apply(block);
    }

    mutateDb(
        dir,
        (db, cf) -> {
          db.put(
              cf.get("assetHolderCount"),
              IndexCodecs.assetKey(KalxasFixtures.asset(BEAN)),
              longBytes(99));
          db.put(cf.get("meta"), utf8("holderProjectionTip"), new byte[] {0});
        });

    try (RocksDbIndex reopened = RocksDbIndex.open(dir)) {
      assertTrue(
          reopened.startupTimings().holderProjectionRebuilt(),
          "stale holder projection tip must force rebuild");
      assertEquals(
          2,
          AssetAnalytics.leaderboard(reopened, AssetAnalytics.Ranking.MOST_HOLDERS, 1)
              .get(0)
              .holderCount());
    }
  }

  @Test
  void staleHolderProjectionMatchCountTriggersRebuild(@TempDir Path dir) throws Exception {
    IngestBlock block = sameBlockTwoMintsTwoHolders();
    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      rocks.apply(block);
    }

    mutateDb(
        dir,
        (db, cf) -> {
          db.put(
              cf.get("assetHolderCount"),
              IndexCodecs.assetKey(KalxasFixtures.asset(BEAN)),
              longBytes(99));
          db.put(cf.get("meta"), utf8("holderProjectionMatchCount"), longBytes(0));
        });

    try (RocksDbIndex reopened = RocksDbIndex.open(dir)) {
      assertTrue(
          reopened.startupTimings().holderProjectionRebuilt(),
          "stale holder projection match count must force rebuild");
      assertEquals(
          2,
          AssetAnalytics.leaderboard(reopened, AssetAnalytics.Ranking.MOST_HOLDERS, 1)
              .get(0)
              .holderCount());
    }
  }

  @Test
  void rollbackPersistsCurrentHolderProjectionState(@TempDir Path dir) throws Exception {
    IngestBlock block = sameBlockTwoMintsTwoHolders();
    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      rocks.apply(block);
      rocks.rollbackToOrigin();
    }

    try (RocksDbIndex reopened = RocksDbIndex.open(dir)) {
      assertFalse(
          reopened.startupTimings().holderProjectionRebuilt(),
          "rollback should update holder projection state for the new tip");
      assertTrue(
          AssetAnalytics.leaderboard(reopened, AssetAnalytics.Ranking.MOST_HOLDERS, 10).isEmpty());
    }
  }

  @Test
  void rollbackAfterRestartMatchesInMemory(@TempDir Path dir) throws IOException {
    InMemoryIndex heap = new InMemoryIndex();
    applyCanonicalChain(heap);

    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      applyCanonicalChain(rocks);
    }

    heap.rollbackTo(A);
    try (RocksDbIndex reopened = RocksDbIndex.open(dir)) {
      reopened.rollbackTo(A);
      assertSameIndex(heap, reopened);
      assertTrue(
          reopened.getMatch(new OutputRef(Fixtures.txId(0x10), 0)).orElseThrow().isUnspent());
      assertTrue(reopened.getMatch(new OutputRef(Fixtures.txId(0x20), 0)).isEmpty());
      assertTrue(reopened.tx(Fixtures.txId(0x20)).isEmpty());
      assertTrue(reopened.metadata(B.slot()).isEmpty());
    }
  }

  @Test
  void rollbackThenReorgDoesNotLeakStaleRows(@TempDir Path dir) throws IOException {
    InMemoryIndex heap = new InMemoryIndex();
    applyCanonicalChain(heap);
    heap.rollbackTo(A);
    heap.apply(blockBPrime());

    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      applyCanonicalChain(rocks);
      rocks.rollbackTo(A);
      rocks.apply(blockBPrime());

      assertSameIndex(heap, rocks);
      assertTrue(rocks.getMatch(new OutputRef(Fixtures.txId(0x20), 0)).isEmpty());
      assertTrue(rocks.getMatch(new OutputRef(Fixtures.txId(0x30), 0)).isEmpty());
      assertTrue(rocks.spentBy(Fixtures.txId(0x20)).isEmpty());
      assertTrue(rocks.metadata(B.slot()).isEmpty());
      assertTrue(rocks.tx(Fixtures.txId(0x20)).isEmpty());
      assertFalse(rocks.getMatch(new OutputRef(Fixtures.txId(0x10), 0)).orElseThrow().isUnspent());
      assertTrue(rocks.getMatch(new OutputRef(Fixtures.txId(0x21), 0)).isPresent());
    }
  }

  @Test
  void rollbackBelowRetainedWindowFailsClosed(@TempDir Path dir) throws IOException {
    try (RocksDbIndex rocks = RocksDbIndex.open(dir, 2)) {
      for (int n = 1; n <= 4; n++) {
        rocks.apply(emptyBlock(n));
      }
      rocks.rollbackTo(Fixtures.point(200, 2));
      assertThrows(IllegalArgumentException.class, () -> rocks.rollbackTo(Fixtures.point(100, 1)));
    }
  }

  @Test
  void rollbackJournalRetentionStaysBoundedByPersistedOrder(@TempDir Path dir) throws Exception {
    try (RocksDbIndex rocks = RocksDbIndex.open(dir, 2)) {
      for (int n = 1; n <= 5; n++) {
        rocks.apply(emptyBlock(n));
      }
    }

    assertEquals(List.of(400L, 500L), rollbackJournalSlots(dir));
    assertEquals(2, rollbackOrderCount(dir));

    try (RocksDbIndex rocks = RocksDbIndex.open(dir, 2)) {
      assertThrows(IllegalArgumentException.class, () -> rocks.rollbackTo(Fixtures.point(200, 2)));
    }
  }

  @Test
  void missingRollbackOrderMetadataIsRebuiltFromRetainedJournal(@TempDir Path dir)
      throws Exception {
    try (RocksDbIndex rocks = RocksDbIndex.open(dir, 2)) {
      for (int n = 1; n <= 4; n++) {
        rocks.apply(emptyBlock(n));
      }
    }
    deleteRollbackOrderMetadata(dir);

    try (RocksDbIndex reopened = RocksDbIndex.open(dir, 2)) {
      assertEquals(Optional.of(Fixtures.point(400, 4)), reopened.tip());
    }
    assertEquals(2, rollbackOrderCount(dir));

    try (RocksDbIndex reopened = RocksDbIndex.open(dir, 2)) {
      reopened.rollbackTo(Fixtures.point(200, 2));
      assertEquals(Optional.of(Fixtures.point(200, 2)), reopened.tip());
    }
  }

  @Test
  void rejectsMissingBackendMarker(@TempDir Path dir) throws Exception {
    try (RocksDbIndex ignored = RocksDbIndex.open(dir)) {
      // initialize metadata
    }

    mutateDb(dir, (db, cf) -> db.delete(cf.get("meta"), utf8("backend")));

    assertThrows(IllegalStateException.class, () -> RocksDbIndex.open(dir));
  }

  @Test
  void rejectsUnsupportedSchemaVersion(@TempDir Path dir) throws Exception {
    try (RocksDbIndex ignored = RocksDbIndex.open(dir)) {
      // initialize metadata
    }

    mutateDb(dir, (db, cf) -> db.put(cf.get("meta"), utf8("schema"), intBytes(999)));

    assertThrows(IllegalStateException.class, () -> RocksDbIndex.open(dir));
  }

  @Test
  void settledTipWithoutJournalEntryReopensAsRollbackBoundary(@TempDir Path dir) throws Exception {
    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      rocks.applySettled(blockA());
      rocks.finishSettledBackfill();
    }

    try (RocksDbIndex reopened = RocksDbIndex.open(dir)) {
      assertEquals(Optional.of(A), reopened.tip());
      assertThrows(IllegalArgumentException.class, reopened::rollbackToOrigin);
    }
  }

  private static void applyCanonicalChain(LiveIndex index) {
    index.apply(blockA());
    index.apply(blockB());
    index.apply(blockC());
  }

  private static IngestBlock blockA() {
    WitnessSet.PlutusScript script =
        Fixtures.plutusScript(WitnessSet.PlutusScript.Language.V2, 0x55);
    WitnessSet witnesses =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(script),
            List.of(),
            List.of(WITNESS_DATUM),
            List.of());
    Transaction create =
        Fixtures.tx(
            0x10,
            List.of(),
            List.of(
                Fixtures.datumOut(
                    ADDR_A, 1_000_000L, new Transaction.Output.OutputDatum(null, INLINE_DATUM)),
                Fixtures.assetOut(ADDR_B, 2_000_000L, FIVE_BEAN)));
    return new IngestBlock(
        A, 1, List.of(Fixtures.btx(create, witnesses, new byte[] {(byte) 0xA1, 0x01}, true)));
  }

  private static IngestBlock blockB() {
    WitnessSet witnesses =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(new Redeemer(Redeemer.Tag.SPEND, 0, new byte[0], REDEEMER, 0L, 0L)));
    Transaction spendAndMint =
        Fixtures.txMint(
            0x20,
            List.of(Fixtures.input(0x10, 0)),
            List.of(Fixtures.assetOut(ADDR_A, 3_000_000L, FIVE_BEAN)),
            FIVE_BEAN);
    return new IngestBlock(
        B, 2, List.of(Fixtures.btx(spendAndMint, witnesses, new byte[] {(byte) 0xA1, 0x02}, true)));
  }

  private static IngestBlock blockC() {
    Transaction create = Fixtures.tx(0x30, List.of(), List.of(Fixtures.adaOut(ADDR_C, 4_000_000L)));
    return new IngestBlock(
        C,
        3,
        List.of(Fixtures.btx(create, Fixtures.emptyWits(), new byte[] {(byte) 0xA1, 0x03}, true)));
  }

  private static IngestBlock blockBPrime() {
    Transaction create =
        Fixtures.tx(
            0x21, List.of(Fixtures.input(0x10, 0)), List.of(Fixtures.adaOut(ADDR_B, 7_000_000L)));
    return new IngestBlock(
        B_PRIME,
        2,
        List.of(Fixtures.btx(create, Fixtures.emptyWits(), new byte[] {(byte) 0xA1, 0x21}, true)));
  }

  private static IngestBlock sameBlockTwoMintsTwoHolders() {
    Transaction first =
        Fixtures.txMint(
            0x40,
            List.of(),
            List.of(Fixtures.assetOut(ADDR_A, 1_000_000L, Fixtures.oneAsset(BEAN, 5))),
            Fixtures.oneAsset(BEAN, 5));
    Transaction second =
        Fixtures.txMint(
            0x41,
            List.of(),
            List.of(Fixtures.assetOut(ADDR_B, 1_000_000L, Fixtures.oneAsset(BEAN, 7))),
            Fixtures.oneAsset(BEAN, 7));
    return new IngestBlock(
        Fixtures.point(400, 0xD4), 4, List.of(Fixtures.btx(first), Fixtures.btx(second)));
  }

  private static IngestBlock sameBlockTwoMintsSameHolder() {
    Transaction first =
        Fixtures.txMint(
            0x44,
            List.of(),
            List.of(Fixtures.assetOut(ADDR_A, 1_000_000L, Fixtures.oneAsset(BEAN, 5))),
            Fixtures.oneAsset(BEAN, 5));
    Transaction second =
        Fixtures.txMint(
            0x45,
            List.of(),
            List.of(Fixtures.assetOut(ADDR_A, 1_000_000L, Fixtures.oneAsset(BEAN, 7))),
            Fixtures.oneAsset(BEAN, 7));
    return new IngestBlock(
        Fixtures.point(410, 0xD5), 4, List.of(Fixtures.btx(first), Fixtures.btx(second)));
  }

  private static IngestBlock sameBlockCreateThenSpend() {
    Transaction create =
        Fixtures.txMint(
            0x50,
            List.of(),
            List.of(Fixtures.assetOut(ADDR_A, 1_000_000L, Fixtures.oneAsset(BEAN, 5))),
            Fixtures.oneAsset(BEAN, 5));
    Transaction spend =
        Fixtures.tx(
            0x51,
            List.of(Fixtures.input(0x50, 0)),
            List.of(Fixtures.assetOut(ADDR_B, 1_000_000L, Fixtures.oneAsset(BEAN, 5))));
    return new IngestBlock(
        Fixtures.point(500, 0xE5), 5, List.of(Fixtures.btx(create), Fixtures.btx(spend)));
  }

  private static IngestBlock equalRankAssets(AssetId low, AssetId mid, AssetId high) {
    Transaction lowMint =
        Fixtures.txMint(
            0x70,
            List.of(),
            List.of(Fixtures.assetOut(ADDR_A, 1_000_000L, Fixtures.oneAsset(low, 5))),
            Fixtures.oneAsset(low, 5));
    Transaction midMint =
        Fixtures.txMint(
            0x71,
            List.of(),
            List.of(Fixtures.assetOut(ADDR_B, 1_000_000L, Fixtures.oneAsset(mid, 5))),
            Fixtures.oneAsset(mid, 5));
    Transaction highMint =
        Fixtures.txMint(
            0x72,
            List.of(),
            List.of(Fixtures.assetOut(ADDR_C, 1_000_000L, Fixtures.oneAsset(high, 5))),
            Fixtures.oneAsset(high, 5));
    return new IngestBlock(
        Fixtures.point(600, 0xF6),
        6,
        List.of(Fixtures.btx(lowMint), Fixtures.btx(midMint), Fixtures.btx(highMint)));
  }

  private static List<IngestBlock> burnedNewestFixture(AssetId burned) {
    IngestBlock oldLive =
        new IngestBlock(
            A,
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x60,
                        List.of(),
                        List.of(Fixtures.assetOut(ADDR_A, 1_000_000L, Fixtures.oneAsset(BEAN, 5))),
                        Fixtures.oneAsset(BEAN, 5)))));
    IngestBlock newerBurned =
        new IngestBlock(
            B,
            2,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x61,
                        List.of(),
                        List.of(
                            Fixtures.assetOut(ADDR_B, 1_000_000L, Fixtures.oneAsset(burned, 7))),
                        Fixtures.oneAsset(burned, 7)))));
    IngestBlock burn =
        new IngestBlock(
            C,
            3,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x62,
                        List.of(Fixtures.input(0x61, 0)),
                        List.of(Fixtures.adaOut(ADDR_B, 1_000_000L)),
                        Fixtures.oneAsset(burned, -7)))));
    return List.of(oldLive, newerBurned, burn);
  }

  private static IngestBlock emptyBlock(int n) {
    return new IngestBlock(Fixtures.point(n * 100L, n), n, List.of());
  }

  private static void assertTieAtLimitOrder(QueryIndex index, AssetId high, AssetId mid) {
    assertEquals(
        List.of(KalxasFixtures.asset(high), KalxasFixtures.asset(mid)),
        AssetAnalytics.leaderboard(index, AssetAnalytics.Ranking.TOP_SUPPLY, 2).stream()
            .map(AssetAnalytics.RankedToken::asset)
            .toList(),
        "top supply tie at limit");
    assertEquals(
        List.of(KalxasFixtures.asset(high), KalxasFixtures.asset(mid)),
        AssetAnalytics.leaderboard(index, AssetAnalytics.Ranking.NEWEST, 2).stream()
            .map(AssetAnalytics.RankedToken::asset)
            .toList(),
        "newest tie at limit");
    assertEquals(
        List.of(KalxasFixtures.asset(high), KalxasFixtures.asset(mid)),
        AssetAnalytics.leaderboard(index, AssetAnalytics.Ranking.MOST_HOLDERS, 2).stream()
            .map(AssetAnalytics.RankedToken::asset)
            .toList(),
        "holder-count tie at limit");
  }

  private static List<com.zw3rk.bean.kalxas.model.AssetId> newestAssets(QueryIndex index) {
    return AssetAnalytics.leaderboard(index, AssetAnalytics.Ranking.NEWEST, 10).stream()
        .map(AssetAnalytics.RankedToken::asset)
        .toList();
  }

  private static void mixedRocksDbRead(RocksDbIndex rocks, int iteration) {
    switch (Math.floorMod(iteration, 10)) {
      case 0 -> rocks.tip();
      case 1 -> rocks.matchCount();
      case 2 -> rocks.getMatch(new OutputRef(Fixtures.txId(0x40), 0));
      case 3 -> rocks.matchesByAddress(ADDR_A);
      case 4 -> rocks.matchesByPolicy(BEAN.policyId());
      case 5 -> rocks.metadata(400);
      case 6 -> rocks.assetSupply(KalxasFixtures.asset(BEAN));
      case 7 -> rocks.outputsBySlotRange(0, 1_000, null, 10);
      case 8 -> rocks.allMatches();
      default -> AssetAnalytics.leaderboard(rocks, AssetAnalytics.Ranking.MOST_HOLDERS, 10);
    }
  }

  private static void assertSameIndex(InMemoryIndex expected, QueryIndex actual) {
    assertEquals(expected.tip(), actual.tip(), "tip");
    assertEquals(expected.matchCount(), actual.matchCount(), "matchCount");
    assertEquals(asSet(expected.allMatches()), asSet(actual.allMatches()), "allMatches");
    assertEquals(asSet(expected.mintedAssets()), asSet(actual.mintedAssets()), "mintedAssets");
    assertEquals(
        AssetAnalytics.leaderboard(expected, AssetAnalytics.Ranking.TOP_SUPPLY, 10),
        AssetAnalytics.leaderboard(actual, AssetAnalytics.Ranking.TOP_SUPPLY, 10),
        "topSupply");
    assertEquals(
        AssetAnalytics.leaderboard(expected, AssetAnalytics.Ranking.NEWEST, 10),
        AssetAnalytics.leaderboard(actual, AssetAnalytics.Ranking.NEWEST, 10),
        "newest");
    assertEquals(
        AssetAnalytics.leaderboard(expected, AssetAnalytics.Ranking.MOST_HOLDERS, 10),
        AssetAnalytics.leaderboard(actual, AssetAnalytics.Ranking.MOST_HOLDERS, 10),
        "mostHolders");

    Set<OutputRef> refs =
        Set.of(
            new OutputRef(Fixtures.txId(0x10), 0),
            new OutputRef(Fixtures.txId(0x10), 1),
            new OutputRef(Fixtures.txId(0x20), 0),
            new OutputRef(Fixtures.txId(0x21), 0),
            new OutputRef(Fixtures.txId(0x30), 0));
    for (OutputRef ref : refs) {
      assertEquals(expected.getMatch(ref), actual.getMatch(ref), "getMatch " + ref);
    }

    for (byte[] address : List.of(ADDR_A, ADDR_B, ADDR_C)) {
      assertEquals(
          asSet(expected.matchesByAddress(address)),
          asSet(actual.matchesByAddress(address)),
          "byAddress");
    }
    for (var credential :
        List.of(
            com.zw3rk.bean.ledger.conway.Credential.keyHash(Fixtures.hash28(0x01)),
            com.zw3rk.bean.ledger.conway.Credential.keyHash(Fixtures.hash28(0x03)),
            com.zw3rk.bean.ledger.conway.Credential.keyHash(Fixtures.hash28(0x05)))) {
      assertEquals(
          asSet(expected.matchesByPaymentCredential(credential)),
          asSet(actual.matchesByPaymentCredential(credential)),
          "byPaymentCredential");
    }
    for (var credential :
        List.of(
            com.zw3rk.bean.ledger.conway.Credential.keyHash(Fixtures.hash28(0x02)),
            com.zw3rk.bean.ledger.conway.Credential.keyHash(Fixtures.hash28(0x04)),
            com.zw3rk.bean.ledger.conway.Credential.keyHash(Fixtures.hash28(0x06)))) {
      assertEquals(
          asSet(expected.matchesByStakeCredential(credential)),
          asSet(actual.matchesByStakeCredential(credential)),
          "byStakeCredential");
    }

    assertEquals(
        asSet(expected.matchesByAsset(KalxasFixtures.asset(BEAN))),
        asSet(actual.matchesByAsset(KalxasFixtures.asset(BEAN))),
        "byAsset");
    assertEquals(
        asSet(expected.matchesByPolicy(BEAN.policyId())),
        asSet(actual.matchesByPolicy(BEAN.policyId())),
        "byPolicy");

    for (int txFill : List.of(0x10, 0x20, 0x21, 0x30)) {
      byte[] txId = Fixtures.txId(txFill);
      assertEquals(asSet(expected.createdBy(txId)), asSet(actual.createdBy(txId)), "createdBy");
      assertEquals(asSet(expected.spentBy(txId)), asSet(actual.spentBy(txId)), "spentBy");
      assertEquals(expected.tx(txId), actual.tx(txId), "tx");
    }

    assertEquals(expected.metadata(A.slot()), actual.metadata(A.slot()), "metadata A");
    assertEquals(expected.metadata(B.slot()), actual.metadata(B.slot()), "metadata B");
    assertEquals(expected.metadata(C.slot()), actual.metadata(C.slot()), "metadata C");
    assertEquals(expected.metadata(B_PRIME.slot()), actual.metadata(B_PRIME.slot()), "metadata B'");

    assertDatumEquals(
        expected.datum(Blake2b.hash256(INLINE_DATUM)), actual.datum(Blake2b.hash256(INLINE_DATUM)));
    assertDatumEquals(
        expected.datum(Blake2b.hash256(WITNESS_DATUM)),
        actual.datum(Blake2b.hash256(WITNESS_DATUM)));
    WitnessSet.PlutusScript script =
        Fixtures.plutusScript(WitnessSet.PlutusScript.Language.V2, 0x55);
    assertEquals(
        expected.script(script.scriptHash()), actual.script(script.scriptHash()), "script");

    assertEquals(
        expected.assetSupply(KalxasFixtures.asset(BEAN)),
        actual.assetSupply(KalxasFixtures.asset(BEAN)),
        "assetSupply");
    assertEquals(
        expected.assetFirstMintSlot(KalxasFixtures.asset(BEAN)),
        actual.assetFirstMintSlot(KalxasFixtures.asset(BEAN)),
        "assetFirstMintSlot");

    for (MetadataEntry entry : expected.metadata(A.slot())) {
      assertTrue(actual.metadata(A.slot()).contains(entry));
    }
  }

  private static <T> Set<T> asSet(List<T> values) {
    return new HashSet<>(values);
  }

  private static void assertDatumEquals(Optional<byte[]> expected, Optional<byte[]> actual) {
    assertEquals(expected.isPresent(), actual.isPresent(), "datum presence");
    if (expected.isPresent()) {
      assertArrayEquals(expected.orElseThrow(), actual.orElseThrow(), "datum bytes");
    }
  }

  private static void mutateDb(Path dir, RocksDbMutation mutation) throws RocksDBException {
    RocksDB.loadLibrary();
    List<ColumnFamilyHandle> handles = new ArrayList<>();
    try (DBOptions dbOptions = new DBOptions().setCreateIfMissing(false);
        ColumnFamilyOptions cfOptions = new ColumnFamilyOptions()) {
      List<ColumnFamilyDescriptor> descriptors = new ArrayList<>();
      descriptors.add(new ColumnFamilyDescriptor(RocksDB.DEFAULT_COLUMN_FAMILY, cfOptions));
      for (String name : CF_NAMES) {
        descriptors.add(new ColumnFamilyDescriptor(utf8(name), cfOptions));
      }
      RocksDB db = RocksDB.open(dbOptions, dir.toString(), descriptors, handles);
      try {
        Map<String, ColumnFamilyHandle> byName = new LinkedHashMap<>();
        for (int i = 0; i < CF_NAMES.size(); i++) {
          byName.put(CF_NAMES.get(i), handles.get(i + 1));
        }
        mutation.apply(db, byName);
      } finally {
        for (ColumnFamilyHandle handle : handles) {
          handle.close();
        }
        db.close();
      }
    }
  }

  private static byte[] pointKey(IndexPoint point) {
    return ByteBuffer.allocate(Long.BYTES + IndexPoint.HASH_LEN)
        .putLong(point.slot())
        .put(point.hash())
        .array();
  }

  private static List<Long> rollbackJournalSlots(Path dir) throws RocksDBException {
    List<Long> slots = new ArrayList<>();
    mutateDb(
        dir,
        (db, cf) -> {
          try (RocksIterator it = db.newIterator(cf.get("rollbackJournal"))) {
            for (it.seekToFirst(); it.isValid(); it.next()) {
              slots.add(ByteBuffer.wrap(it.key()).getLong());
            }
            it.status();
          }
        });
    return slots;
  }

  private static int rollbackOrderCount(Path dir) throws RocksDBException {
    List<Integer> counts = new ArrayList<>();
    mutateDb(
        dir,
        (db, cf) -> {
          byte[] count = db.get(cf.get("meta"), utf8("rollbackOrderCount"));
          counts.add(count == null ? -1 : ByteBuffer.wrap(count).getInt());
        });
    return counts.get(0);
  }

  private static void deleteRollbackOrderMetadata(Path dir) throws RocksDBException {
    mutateDb(
        dir,
        (db, cf) -> {
          ColumnFamilyHandle meta = cf.get("meta");
          db.delete(meta, utf8("rollbackOrderHead"));
          db.delete(meta, utf8("rollbackOrderNext"));
          db.delete(meta, utf8("rollbackOrderCount"));
          byte[] prefix = utf8("rollbackOrder:");
          List<byte[]> keys = new ArrayList<>();
          try (RocksIterator it = db.newIterator(meta)) {
            for (it.seek(prefix); it.isValid() && startsWith(it.key(), prefix); it.next()) {
              keys.add(it.key());
            }
            it.status();
          }
          for (byte[] key : keys) {
            db.delete(meta, key);
          }
        });
  }

  private static boolean startsWith(byte[] bytes, byte[] prefix) {
    if (bytes.length < prefix.length) {
      return false;
    }
    for (int i = 0; i < prefix.length; i++) {
      if (bytes[i] != prefix[i]) {
        return false;
      }
    }
    return true;
  }

  private static byte[] intBytes(int value) {
    return ByteBuffer.allocate(Integer.BYTES).putInt(value).array();
  }

  private static byte[] longBytes(long value) {
    return ByteBuffer.allocate(Long.BYTES).putLong(value).array();
  }

  private static byte[] utf8(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }

  @FunctionalInterface
  private interface RocksDbMutation {
    void apply(RocksDB db, Map<String, ColumnFamilyHandle> cf) throws RocksDBException;
  }

  private static final List<String> CF_NAMES =
      List.of(
          "meta",
          "matches",
          "spentAt",
          "byAddress",
          "byPaymentCred",
          "byStakeCred",
          "byAsset",
          "byPolicy",
          "byCreatingTx",
          "bySpendingTx",
          "txById",
          "datumByHash",
          "scriptByHash",
          "metadataBySlot",
          "assetSupply",
          "assetFirstMint",
          "mintHistory",
          "accountUpdates",
          "bySlot",
          "blockProto",
          "rollbackJournal",
          "assetAddressQty",
          "assetHolderCount",
          "assetMetadata");
}
