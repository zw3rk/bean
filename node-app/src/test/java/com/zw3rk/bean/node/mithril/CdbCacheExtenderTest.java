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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.IncrementalTrioDigester.GateState;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Behaviour of {@link CdbCacheExtender} over a tiny-chunk store and a real file cache. */
final class CdbCacheExtenderTest {

  private static final ImmutableChunkInfo TINY = new ImmutableChunkInfo(10, true);
  private static final byte[] F = new byte[32];

  private static byte[] body(int seed) {
    return new byte[] {
      (byte) 0x82, 0x06, (byte) 0x82, 0x43, (byte) seed, (byte) (seed + 1), (byte) (seed + 2), 0x40
    };
  }

  private static byte[] hash(int seed) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) seed);
    return h;
  }

  private static ImmutableDb store(Path dir, long firstBlockNo, long... slots) {
    ImmutableDb db = new ImmutableDb(dir);
    for (int i = 0; i < slots.length; i++) {
      db.append(firstBlockNo + i, slots[i], hash(0x40 + i), new byte[] {0}, body(0x10 + i));
    }
    return db;
  }

  private static CdbCacheExtender extender(
      ImmutableDb db, CdbCacheExtender.CacheOpener opener, int max, List<String> warnings) {
    return new CdbCacheExtender(db, new IncrementalTrioDigester(TINY), opener, max, warnings::add);
  }

  @Test
  void eachTickAppendsAtMostTheBudgetOfSealedChunks(@TempDir Path dir) throws IOException {
    // chunks 0,1,2 sealed (tip slot 35 is in chunk 3)
    ImmutableDb db = store(dir.resolve("db"), 0, 0, 5, 12, 15, 22, 25, 35);
    FileImmutableDigestCache cache = FileImmutableDigestCache.open(dir.resolve("m"), 1);
    CdbCacheExtender one = extender(db, () -> cache, 1, new ArrayList<>());
    assertEquals(1, one.tick().appended());
    assertEquals(1L, cache.contiguousFrom0());
    assertEquals(1, one.tick().appended());
    CdbCacheExtender two = extender(db, () -> cache, 2, new ArrayList<>());
    CdbCacheExtender.Result r = two.tick();
    assertEquals(1, r.appended()); // only chunk 2 left
    assertEquals(3L, cache.contiguousFrom0());
    assertEquals(GateState.NEXT_CHUNK_UNSEALED, r.gate());
    assertEquals(0, two.tick().appended());
    cache.close();
  }

  @Test
  void aClosedChannelReopensTheCacheAndRetriesOnce(@TempDir Path dir) throws IOException {
    ImmutableDb db = store(dir.resolve("db"), 0, 0, 5, 12, 15, 22);
    FileImmutableDigestCache first = FileImmutableDigestCache.open(dir.resolve("m"), 1);
    first.close(); // what an interrupt during cache I/O leaves behind
    int[] opens = {0};
    CdbCacheExtender ex =
        extender(
            db,
            () -> {
              opens[0]++;
              return opens[0] == 1 ? first : FileImmutableDigestCache.open(dir.resolve("m"), 1);
            },
            1,
            new ArrayList<>());
    assertEquals(1, ex.tick().appended());
    assertEquals(2, opens[0]);
    assertEquals(1, ex.tick().appended());
    assertEquals(2, opens[0], "the reopened cache is kept");
    assertEquals(2L, FileImmutableDigestCache.open(dir.resolve("m"), 1).contiguousFrom0());
    // a reader going through the extender sees the live (reopened) cache, not the closed one
    assertEquals(2L, ex.contiguousFrom0());
    assertTrue(ex.digest(1, ImmutableDigestCache.DigestKind.CHUNK).isPresent());
    assertThrows(
        UnsupportedOperationException.class,
        () -> ex.append(2, new ImmutableDigestCache.Trio(F, F, F)));
  }

  @Test
  void aClosedChannelSeenOnTheReadPathIsDroppedSoTheNextReadReopens(@TempDir Path dir)
      throws IOException {
    ImmutableDb db = store(dir.resolve("db"), 0, 0, 5, 12, 15, 22);
    FileImmutableDigestCache[] first = {null};
    int[] opens = {0};
    CdbCacheExtender ex =
        extender(
            db,
            () -> {
              opens[0]++;
              FileImmutableDigestCache c = FileImmutableDigestCache.open(dir.resolve("m"), 1);
              if (first[0] == null) {
                first[0] = c;
              }
              return c;
            },
            1,
            new ArrayList<>());
    ex.tick();
    ex.tick();
    assertEquals(1, opens[0]);
    first[0].close(); // what an interrupt during a read leaves behind
    assertThrows(RuntimeException.class, () -> ex.merkleRoot(0));
    assertEquals(1, opens[0], "the failing read itself does not reopen");
    assertEquals(32, ex.merkleRoot(0).length);
    assertEquals(2, opens[0]);
    assertEquals(2L, ex.contiguousFrom0());
  }

  @Test
  void aClosedChannelOnTheDigestReadPathAlsoReopensOnTheNextCall(@TempDir Path dir)
      throws IOException {
    ImmutableDb db = store(dir.resolve("db"), 0, 0, 5, 12, 15, 22);
    FileImmutableDigestCache[] first = {null};
    int[] opens = {0};
    CdbCacheExtender ex =
        extender(
            db,
            () -> {
              opens[0]++;
              FileImmutableDigestCache c = FileImmutableDigestCache.open(dir.resolve("m"), 1);
              if (first[0] == null) {
                first[0] = c;
              }
              return c;
            },
            1,
            new ArrayList<>());
    ex.tick();
    first[0].close();
    assertThrows(RuntimeException.class, () -> ex.digest(0, ImmutableDigestCache.DigestKind.CHUNK));
    assertTrue(ex.digest(0, ImmutableDigestCache.DigestKind.CHUNK).isPresent());
    assertEquals(2, opens[0]);
  }

  @Test
  void anInterruptedTickDoesNotRetryAndTheNextTickReopens(@TempDir Path dir) throws IOException {
    ImmutableDb db = store(dir.resolve("db"), 0, 0, 5, 12, 15, 22);
    // an interrupt arrives during the cache write: the thread stays interrupted, the channel dies
    ImmutableDigestCache dying =
        new ImmutableDigestCache() {
          public Optional<byte[]> digest(long fileNo, DigestKind kind) {
            return Optional.empty();
          }

          public void append(long chunkNo, Trio trio) throws IOException {
            Thread.currentThread().interrupt();
            throw new java.nio.channels.ClosedByInterruptException();
          }

          public long contiguousFrom0() {
            return 0;
          }

          public byte[] merkleRoot(long upTo) {
            return F;
          }
        };
    int[] opens = {0};
    CdbCacheExtender ex =
        extender(
            db,
            () -> {
              opens[0]++;
              return opens[0] == 1 ? dying : FileImmutableDigestCache.open(dir.resolve("m"), 1);
            },
            1,
            new ArrayList<>());
    try {
      assertThrows(IOException.class, ex::tick);
    } finally {
      Thread.interrupted();
    }
    assertEquals(1, opens[0], "no reopen while the thread is still interrupted");
    assertEquals(1, ex.tick().appended());
    assertEquals(2, opens[0]);
  }

  @Test
  void anOtherIoErrorPropagatesWithoutReopening(@TempDir Path dir) throws IOException {
    ImmutableDb db = store(dir.resolve("db"), 0, 0, 5, 12, 15, 22);
    ImmutableDigestCache failing =
        new ImmutableDigestCache() {
          public Optional<byte[]> digest(long fileNo, DigestKind kind) {
            return Optional.empty();
          }

          public void append(long chunkNo, Trio trio) throws IOException {
            throw new IOException("disk full");
          }

          public long contiguousFrom0() {
            return 0;
          }

          public byte[] merkleRoot(long upTo) {
            return F;
          }
        };
    int[] opens = {0};
    CdbCacheExtender ex =
        extender(
            db,
            () -> {
              opens[0]++;
              return failing;
            },
            1,
            new ArrayList<>());
    IOException e = assertThrows(IOException.class, ex::tick);
    assertEquals("disk full", e.getMessage());
    assertEquals(1, opens[0]);
  }

  @Test
  void aPermanentWedgeIsLoggedOnceAtWarningWithTheBackfillHint(@TempDir Path dir)
      throws IOException {
    // store starts in chunk 1; the cache holds only chunk 0: the gate is closed for good
    ImmutableDb db = store(dir.resolve("db"), 5, 12, 15, 22, 25, 35);
    FileImmutableDigestCache cache = FileImmutableDigestCache.open(dir.resolve("m"), 1);
    cache.append(0, new ImmutableDigestCache.Trio(F, F, F));
    List<String> warnings = new ArrayList<>();
    CdbCacheExtender ex = extender(db, () -> cache, 2, warnings);
    CdbCacheExtender.Result r = ex.tick();
    assertEquals(0, r.appended());
    assertEquals(GateState.STORE_STARTS_AT_OR_AFTER_NEXT_CHUNK, r.gate());
    ex.tick();
    ex.tick();
    assertEquals(1, warnings.size(), warnings.toString());
    assertTrue(warnings.get(0).contains("backfill must include chunk 1"), warnings.get(0));
    cache.close();
  }

  @Test
  void anOrdinaryWaitForTheNextSealLogsNothing(@TempDir Path dir) throws IOException {
    ImmutableDb db = store(dir.resolve("db"), 0, 0, 5);
    FileImmutableDigestCache cache = FileImmutableDigestCache.open(dir.resolve("m"), 1);
    List<String> warnings = new ArrayList<>();
    CdbCacheExtender.Result r = extender(db, () -> cache, 1, warnings).tick();
    assertEquals(GateState.NEXT_CHUNK_UNSEALED, r.gate());
    assertTrue(warnings.isEmpty());
    cache.close();
  }

  @Test
  void theBudgetMustBeOneOrTwo(@TempDir Path dir) {
    ImmutableDb db = new ImmutableDb(dir.resolve("db"));
    for (int bad : new int[] {0, 3}) {
      assertThrows(
          IllegalArgumentException.class,
          () -> new CdbCacheExtender(db, new IncrementalTrioDigester(TINY), () -> null, bad));
    }
  }
}
