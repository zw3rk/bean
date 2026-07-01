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
package com.zw3rk.bean.index.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.IndexPoint;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.ColumnFamilyDescriptor;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.ColumnFamilyOptions;
import org.rocksdb.DBOptions;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;

final class RocksDbLeiosIndexTest {

  @Test
  void matchesInMemoryAndPersistsAfterReopen(@TempDir Path dir) throws Exception {
    InMemoryLeiosIndex expected = new InMemoryLeiosIndex();
    applySample(expected);

    try (RocksDbLeiosIndex rocks = RocksDbLeiosIndex.open(dir)) {
      applySample(rocks);
      assertSameLeiosIndex(expected, rocks);
    }

    try (RocksDbLeiosIndex reopened = RocksDbLeiosIndex.open(dir)) {
      assertSameLeiosIndex(expected, reopened);
    }
  }

  @Test
  void duplicateDeliveryIsIdempotentAcrossReopen(@TempDir Path dir) throws Exception {
    byte[] eb = filled(32, 0x31);
    byte[] tx = filled(32, 0x32);
    LeiosVote vote = new LeiosVote(eb, new byte[] {0x01}, 11, new byte[] {0x02}, new byte[0]);

    try (RocksDbLeiosIndex rocks = RocksDbLeiosIndex.open(dir)) {
      rocks.putEb(new LeiosEb(eb, 10, 10, 1, 50, new byte[] {0x01}));
      rocks.putEb(new LeiosEb(eb, 20, 20, 9, 99, new byte[] {0x02}));
      rocks.putEbTxs(new LeiosEbTxRefs(eb, List.of(tx)));
      rocks.putEbTxs(new LeiosEbTxRefs(eb, List.of(filled(32, 0x33))));
      rocks.putVotes(List.of(vote, vote));
      assertEquals(1, rocks.stats().ebCount());
      assertEquals(1, rocks.stats().voteCount());
      assertEquals(1, rocks.stats().ebTxRefCount());
    }

    try (RocksDbLeiosIndex reopened = RocksDbLeiosIndex.open(dir)) {
      assertEquals(10, reopened.ebByHash(eb).orElseThrow().slot(), "first EB wins");
      assertEquals(new LeiosEbTxRefs(eb, List.of(tx)), reopened.ebTxRefs(eb).orElseThrow());
      assertEquals(List.of(vote), reopened.votesByEb(eb));
    }
  }

  @Test
  void batchedDistinctVotesUpdateCountAndKeepVoterOrdering(@TempDir Path dir) throws Exception {
    byte[] eb = filled(32, 0x35);
    LeiosVote highVoter = new LeiosVote(eb, new byte[] {0x02}, 11, new byte[0], new byte[0]);
    LeiosVote lowVoter = new LeiosVote(eb, new byte[] {0x01}, 11, new byte[0], new byte[0]);

    try (RocksDbLeiosIndex rocks = RocksDbLeiosIndex.open(dir)) {
      rocks.putEb(new LeiosEb(eb, 10, 10, 2, 100, new byte[0]));
      rocks.putVotes(List.of(highVoter, lowVoter));

      assertEquals(2, rocks.stats().voteCount());
      assertEquals(List.of(lowVoter, highVoter), rocks.votesByEb(eb));
    }

    try (RocksDbLeiosIndex reopened = RocksDbLeiosIndex.open(dir)) {
      assertEquals(2, reopened.stats().voteCount());
      assertEquals(List.of(lowVoter, highVoter), reopened.votesByEb(eb));
    }
  }

  @Test
  void duplicateVoteAdvancesHighWaterWithoutIncrementingCount(@TempDir Path dir) throws Exception {
    byte[] eb = filled(32, 0x36);
    LeiosVote first = new LeiosVote(eb, new byte[] {0x01}, 11, new byte[0], new byte[0]);
    LeiosVote duplicateAtLaterSlot =
        new LeiosVote(eb, new byte[] {0x01}, 99, new byte[] {0x02}, new byte[0]);

    try (RocksDbLeiosIndex rocks = RocksDbLeiosIndex.open(dir)) {
      rocks.putVotes(List.of(first));
      rocks.putVotes(List.of(duplicateAtLaterSlot));

      assertEquals(List.of(first), rocks.votesByEb(eb));
      assertEquals(1, rocks.stats().voteCount());
      assertEquals(99, rocks.stats().highWaterSlot());
    }

    try (RocksDbLeiosIndex reopened = RocksDbLeiosIndex.open(dir)) {
      assertEquals(List.of(first), reopened.votesByEb(eb));
      assertEquals(1, reopened.stats().voteCount());
      assertEquals(99, reopened.stats().highWaterSlot());
    }
  }

  @Test
  void voterParticipationUsesVoteSlotIndexAndDoesNotRequireEbInRange(@TempDir Path dir)
      throws Exception {
    byte[] ebOutsideRange = filled(32, 0x37);
    byte[] ebMissing = filled(32, 0x38);
    byte[] ebInsideRange = filled(32, 0x39);
    byte[] voter1 = new byte[] {0x01};
    byte[] voter2 = new byte[] {0x02};
    byte[] voter3 = new byte[] {0x03};
    List<VoterParticipation> expected =
        List.of(new VoterParticipation(voter1, 1), new VoterParticipation(voter2, 1));

    try (RocksDbLeiosIndex rocks = RocksDbLeiosIndex.open(dir)) {
      rocks.putEb(new LeiosEb(ebOutsideRange, 5, 5, 0, 0, new byte[0]));
      rocks.putEb(new LeiosEb(ebInsideRange, 55, 55, 0, 0, new byte[0]));
      rocks.putVotes(
          List.of(
              new LeiosVote(ebOutsideRange, voter1, 50, new byte[0], new byte[0]),
              new LeiosVote(ebMissing, voter2, 60, new byte[0], new byte[0]),
              new LeiosVote(ebInsideRange, voter3, 70, new byte[0], new byte[0])));

      assertEquals(expected, rocks.voterParticipation(50, 60));
      assertTrue(rocks.voterParticipation(5, 5).isEmpty(), "EB slot alone does not count");
    }

    try (RocksDbLeiosIndex reopened = RocksDbLeiosIndex.open(dir)) {
      assertEquals(expected, reopened.voterParticipation(50, 60));
      assertTrue(reopened.voterParticipation(5, 5).isEmpty());
    }
  }

  @Test
  void pruneBeforeSlotDeletesOffChainRowsButKeepsRbCerts(@TempDir Path dir) throws Exception {
    InMemoryLeiosIndex expected = new InMemoryLeiosIndex();
    RocksDbLeiosIndex rocks = RocksDbLeiosIndex.open(dir);
    try (rocks) {
      byte[] oldEb = filled(32, 0x41);
      byte[] keptEb = filled(32, 0x42);
      LeiosRbCert rb =
          new LeiosRbCert(
              new IndexPoint(5, filled(32, 0x61)),
              1,
              Optional.of(new byte[] {0x01}),
              Optional.empty());

      putPruneFixture(expected, oldEb, keptEb, rb);
      putPruneFixture(rocks, oldEb, keptEb, rb);
      expected.pruneBeforeSlot(20);
      rocks.pruneBeforeSlot(20);

      assertSameLeiosIndex(expected, rocks);
      assertTrue(rocks.ebByHash(oldEb).isEmpty());
      assertEquals(List.of(rb), rocks.rbCertsInRange(0, 100));
    }

    try (RocksDbLeiosIndex reopened = RocksDbLeiosIndex.open(dir)) {
      assertSameLeiosIndex(expected, reopened);
    }
  }

  @Test
  void rollbackRemovesRbCertRowsStrictlyAfterTarget(@TempDir Path dir) throws Exception {
    InMemoryLeiosIndex expected = new InMemoryLeiosIndex();
    IndexPoint p1 = new IndexPoint(10, filled(32, 0x71));
    IndexPoint p2 = new IndexPoint(20, filled(32, 0x72));
    IndexPoint p3 = new IndexPoint(20, filled(32, 0x73));
    LeiosRbCert c1 = new LeiosRbCert(p1, 1, Optional.of(new byte[] {0x01}), Optional.empty());
    LeiosRbCert c2 = new LeiosRbCert(p2, 2, Optional.of(new byte[] {0x02}), Optional.empty());
    LeiosRbCert c3 = new LeiosRbCert(p3, 3, Optional.empty(), Optional.of(new byte[] {0x03}));

    try (RocksDbLeiosIndex rocks = RocksDbLeiosIndex.open(dir)) {
      for (LeiosIndex index : List.of(expected, rocks)) {
        index.putRbCert(c1);
        index.putRbCert(c2);
        index.putRbCert(c3);
        index.rollbackTo(p2);
      }
      assertSameLeiosIndex(expected, rocks);
      assertTrue(rocks.rbCertByBlockHash(p3.hash()).isEmpty());
    }

    try (RocksDbLeiosIndex reopened = RocksDbLeiosIndex.open(dir)) {
      assertSameLeiosIndex(expected, reopened);
    }
  }

  @Test
  void rollbackRemovesSameSlotRbCertRowsWhoseHashSortsBeforeTarget(@TempDir Path dir)
      throws Exception {
    InMemoryLeiosIndex expected = new InMemoryLeiosIndex();
    IndexPoint before = new IndexPoint(10, filled(32, 0x70));
    IndexPoint staleLower = new IndexPoint(20, filled(32, 0x71));
    IndexPoint target = new IndexPoint(20, filled(32, 0x72));
    IndexPoint future = new IndexPoint(21, filled(32, 0x74));
    LeiosRbCert cBefore =
        new LeiosRbCert(before, 1, Optional.of(new byte[] {0x01}), Optional.empty());
    LeiosRbCert cStaleLower =
        new LeiosRbCert(staleLower, 2, Optional.of(new byte[] {0x02}), Optional.empty());
    LeiosRbCert cTarget =
        new LeiosRbCert(target, 3, Optional.empty(), Optional.of(new byte[] {0x03}));
    LeiosRbCert cFuture =
        new LeiosRbCert(future, 4, Optional.empty(), Optional.of(new byte[] {0x04}));

    try (RocksDbLeiosIndex rocks = RocksDbLeiosIndex.open(dir)) {
      for (LeiosIndex index : List.of(expected, rocks)) {
        index.putRbCert(cBefore);
        index.putRbCert(cStaleLower);
        index.putRbCert(cTarget);
        index.putRbCert(cFuture);
        index.rollbackTo(target);
      }
      assertSameLeiosIndex(expected, rocks);
      assertEquals(List.of(cBefore, cTarget), rocks.rbCertsInRange(0, 100));
      assertTrue(rocks.rbCertByBlockHash(staleLower.hash()).isEmpty());
      assertTrue(rocks.rbCertByBlockHash(future.hash()).isEmpty());
      assertEquals(2, rocks.stats().rbCertCount());
    }

    try (RocksDbLeiosIndex reopened = RocksDbLeiosIndex.open(dir)) {
      assertSameLeiosIndex(expected, reopened);
      assertTrue(reopened.rbCertByBlockHash(staleLower.hash()).isEmpty());
      assertTrue(reopened.rbCertByBlockHash(future.hash()).isEmpty());
    }
  }

  @Test
  void rollbackToOriginRemovesAllRbCertRows(@TempDir Path dir) throws Exception {
    IndexPoint p1 = new IndexPoint(10, filled(32, 0x74));
    IndexPoint p2 = new IndexPoint(20, filled(32, 0x75));

    try (RocksDbLeiosIndex rocks = RocksDbLeiosIndex.open(dir)) {
      rocks.putRbCert(new LeiosRbCert(p1, 1, Optional.of(new byte[] {0x01}), Optional.empty()));
      rocks.putRbCert(new LeiosRbCert(p2, 2, Optional.empty(), Optional.of(new byte[] {0x02})));
      rocks.rollbackToOrigin();

      assertTrue(rocks.rbCertsInRange(0, 100).isEmpty());
      assertEquals(0, rocks.stats().rbCertCount());
    }

    try (RocksDbLeiosIndex reopened = RocksDbLeiosIndex.open(dir)) {
      assertTrue(reopened.rbCertsInRange(0, 100).isEmpty());
      assertEquals(0, reopened.stats().rbCertCount());
    }
  }

  @Test
  void rejectsSchemaMismatch(@TempDir Path dir) throws Exception {
    try (RocksDbLeiosIndex ignored = RocksDbLeiosIndex.open(dir)) {
      // initialize metadata
    }

    mutateDb(dir, (db, cf) -> db.put(cf.get("meta"), utf8("schema"), intBytes(999)));

    assertThrows(IllegalStateException.class, () -> RocksDbLeiosIndex.open(dir));
  }

  @Test
  void rejectsBackendMarkerMismatch(@TempDir Path dir) throws Exception {
    try (RocksDbLeiosIndex ignored = RocksDbLeiosIndex.open(dir)) {
      // initialize metadata
    }

    mutateDb(
        dir,
        (db, cf) ->
            db.put(
                cf.get("meta"),
                utf8("backend"),
                "canonical-rocksdb".getBytes(StandardCharsets.UTF_8)));

    assertThrows(IllegalStateException.class, () -> RocksDbLeiosIndex.open(dir));
  }

  @Test
  void rejectsNonEmptyDirectoryWithoutLeiosMarker(@TempDir Path dir) throws Exception {
    Files.writeString(dir.resolve("CURRENT"), "canonical-rocksdb");

    assertThrows(IllegalArgumentException.class, () -> RocksDbLeiosIndex.open(dir));
  }

  @Test
  void closeIsIdempotentAndReopenable(@TempDir Path dir) throws Exception {
    RocksDbLeiosIndex rocks = RocksDbLeiosIndex.open(dir);
    rocks.putEb(new LeiosEb(filled(32, 0x66), 1, 1, 0, 0, new byte[0]));

    rocks.close();
    rocks.close();

    assertThrows(IllegalStateException.class, rocks::stats);
    try (RocksDbLeiosIndex reopened = RocksDbLeiosIndex.open(dir)) {
      assertEquals(1, reopened.stats().ebCount());
    }
  }

  private static void applySample(LeiosIndex index) {
    byte[] eb1 = filled(32, 0x11);
    byte[] eb2 = filled(32, 0x12);
    byte[] tx1 = filled(32, 0x21);
    byte[] tx2 = filled(32, 0x22);
    IndexPoint p1 = new IndexPoint(150, filled(32, 0x51));
    IndexPoint p2 = new IndexPoint(200, filled(32, 0x52));

    index.putEb(new LeiosEb(eb2, 100, 100, 0, 0, new byte[] {0x02}));
    index.putEb(new LeiosEb(eb1, 100, 100, 2, 80, new byte[] {0x01}));
    index.putEbTxs(new LeiosEbTxRefs(eb1, List.of(tx1, tx2)));
    index.putVotes(
        List.of(
            new LeiosVote(eb1, new byte[] {0x02}, 101, new byte[] {0x20}, new byte[0]),
            new LeiosVote(eb1, new byte[] {0x01}, 101, new byte[] {0x10}, new byte[0]),
            new LeiosVote(eb2, new byte[] {0x01}, 102, new byte[] {0x11}, new byte[0])));
    index.putDecodeRate(new LeiosDecodeRate(eb1, 1, 2));
    index.putRbCert(new LeiosRbCert(p1, 7, Optional.of(new byte[] {0x01, 0x02}), Optional.empty()));
    index.putRbCert(new LeiosRbCert(p2, 8, Optional.empty(), Optional.of(new byte[] {0x03})));
    index.updateFollowerStatus(
        new LeiosFollowerStatus(true, "connected", 200, 1234, Optional.of("reconnected")));
  }

  private static void putPruneFixture(
      LeiosIndex index, byte[] oldEb, byte[] keptEb, LeiosRbCert rb) {
    index.putEb(new LeiosEb(oldEb, 10, 10, 1, 20, new byte[0]));
    index.putEb(new LeiosEb(keptEb, 20, 20, 0, 0, new byte[0]));
    index.putEbTxs(new LeiosEbTxRefs(oldEb, List.of(filled(32, 0x51))));
    index.putVotes(
        List.of(
            new LeiosVote(oldEb, new byte[] {0x01}, 11, new byte[0], new byte[0]),
            new LeiosVote(keptEb, new byte[] {0x02}, 12, new byte[0], new byte[0])));
    index.putDecodeRate(new LeiosDecodeRate(oldEb, 0, 1));
    index.putRbCert(rb);
  }

  private static void assertSameLeiosIndex(LeiosIndex expected, LeiosIndex actual) {
    byte[] eb1 = filled(32, 0x11);
    byte[] eb2 = filled(32, 0x12);
    byte[] oldEb = filled(32, 0x41);
    byte[] keptEb = filled(32, 0x42);

    assertEquals(expected.stats(), actual.stats());
    assertEquals(expected.followerStatus(), actual.followerStatus());
    for (byte[] ebHash : List.of(eb1, eb2, oldEb, keptEb)) {
      assertEquals(expected.ebByHash(ebHash), actual.ebByHash(ebHash));
      assertEquals(expected.votesByEb(ebHash), actual.votesByEb(ebHash));
      assertEquals(expected.ebTxRefs(ebHash), actual.ebTxRefs(ebHash));
      assertEquals(expected.decodeRate(ebHash), actual.decodeRate(ebHash));
    }
    assertEquals(expected.ebsAtSlot(10), actual.ebsAtSlot(10));
    assertEquals(expected.ebsAtSlot(20), actual.ebsAtSlot(20));
    assertEquals(expected.ebsAtSlot(100), actual.ebsAtSlot(100));
    assertEquals(expected.ebsInRange(0, 1_000), actual.ebsInRange(0, 1_000));
    assertEquals(expected.voterParticipation(0, 1_000), actual.voterParticipation(0, 1_000));
    assertEquals(expected.rbCertsInRange(0, 1_000), actual.rbCertsInRange(0, 1_000));
    for (LeiosRbCert cert : expected.rbCertsInRange(0, 1_000)) {
      assertEquals(
          expected.rbCertByBlockHash(cert.point().hash()),
          actual.rbCertByBlockHash(cert.point().hash()));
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

  private static byte[] filled(int len, int value) {
    byte[] out = new byte[len];
    java.util.Arrays.fill(out, (byte) value);
    return out;
  }

  private static byte[] intBytes(int value) {
    return ByteBuffer.allocate(Integer.BYTES).putInt(value).array();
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
          "ebByHash",
          "ebBySlot",
          "txRefsByEb",
          "votesByEb",
          "votesBySlot",
          "decodeRates",
          "rbCertByBlockHash",
          "rbCertByPoint",
          "status");
}
