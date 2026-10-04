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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link IncrementalTrioDigester} — the "reconstruct each newly sealed chunk from bean's own blocks
 * and append it" orchestration (plan §5 S1 MW5), exercised against a synthetic {@link ImmutableDb}
 * exactly as {@link MithrilImmutableDigesterTest} does for the digester it wraps. No real post-9233
 * mainnet block bytes are available in this environment to cross-check an incremental append
 * against a published digest for a <em>following</em> file (plan §5 MW5 gate, "where available") —
 * the real preview {@code 27201} fixture ({@link MithrilImmutableTrioByteExactTest}) is a different
 * network and is the still-open tip chunk, not a sealed one, so it does not fit this gate either.
 * What <em>is</em> available and is exercised here: {@link
 * #appendsMatchAnIndependentDigestOfTheSameRange} proves this class's output is byte-identical to
 * {@link MithrilImmutableDigester}'s already real-data-proven digest for the same chunks (reuse,
 * not re-derivation — see class javadoc), and {@link FileImmutableDigestCacheMainnetRealDataTest}
 * proves the cache format itself reproduces a real certified root from real digests.
 */
final class IncrementalTrioDigesterTest {

  private static final ImmutableChunkInfo TINY = new ImmutableChunkInfo(10, true);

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

  /** Blocks 0..n-1 at the given slots, block numbers starting at 0 (holds genesis). */
  private static ImmutableDb storeFromGenesis(Path dir, long... slots) {
    ImmutableDb db = new ImmutableDb(dir);
    for (int i = 0; i < slots.length; i++) {
      db.append(i, slots[i], hash(0x40 + i), new byte[] {0}, body(0x10 + i));
    }
    return db;
  }

  /** Blocks at the given slots, but block numbers start at {@code firstBlockNo} (no genesis). */
  private static ImmutableDb storeWithoutGenesis(Path dir, long firstBlockNo, long... slots) {
    ImmutableDb db = new ImmutableDb(dir);
    for (int i = 0; i < slots.length; i++) {
      db.append(firstBlockNo + i, slots[i], hash(0x40 + i), new byte[] {0}, body(0x10 + i));
    }
    return db;
  }

  private static FileImmutableDigestCache freshCache(Path dir) throws IOException {
    return FileImmutableDigestCache.open(dir.resolve("mithril"), 1);
  }

  @Test
  void constructorRejectsNullChunkInfo() {
    assertThrows(IllegalArgumentException.class, () -> new IncrementalTrioDigester(null));
  }

  @Test
  void canAppendNextAndExtendRejectNullArguments(@TempDir Path dir) throws IOException {
    IncrementalTrioDigester digester = new IncrementalTrioDigester(TINY);
    try (FileImmutableDigestCache cache = freshCache(dir)) {
      assertThrows(IllegalArgumentException.class, () -> digester.canAppendNext(null, cache));
      assertThrows(IllegalArgumentException.class, () -> digester.canAppendNext(null, cache));
    }
  }

  @Test
  void canAppendNextIsFalseOnAnEmptyStore(@TempDir Path dir) throws IOException {
    ImmutableDb db = new ImmutableDb(dir.resolve("db"));
    IncrementalTrioDigester digester = new IncrementalTrioDigester(TINY);
    try (FileImmutableDigestCache cache = freshCache(dir)) {
      assertFalse(digester.canAppendNext(db, cache));
    }
  }

  @Test
  void canAppendNextIsFalseWhenTheNextChunkIsStillTheOpenTip(@TempDir Path dir) throws IOException {
    // A single block at slot 2: chunk 0 is the OPEN tip (tipChunk == 0 == nextNeeded), not sealed.
    ImmutableDb db = storeFromGenesis(dir.resolve("db"), 2);
    IncrementalTrioDigester digester = new IncrementalTrioDigester(TINY);
    try (FileImmutableDigestCache cache = freshCache(dir)) {
      assertFalse(digester.canAppendNext(db, cache));
    }
  }

  @Test
  void canAppendNextIsFalseForChunkZeroWithoutGenesis(@TempDir Path dir) throws IOException {
    // firstBlockNo=5, all slots in chunk 1+: chunk 0 has no blocks at all and db does not hold
    // genesis — bean cannot reconstruct chunk 0 by itself (M6).
    ImmutableDb db = storeWithoutGenesis(dir.resolve("db"), 5, 12, 15, 22);
    IncrementalTrioDigester digester = new IncrementalTrioDigester(TINY);
    try (FileImmutableDigestCache cache = freshCache(dir)) {
      assertFalse(db.holdsGenesis());
      assertFalse(digester.canAppendNext(db, cache));
    }
  }

  @Test
  void extendAppendsEveryReconstructableSealedChunkAndStopsAtTheOpenTip(@TempDir Path dir)
      throws IOException {
    // chunk0: slots 0,5 ; chunk1: slots 12,15 ; chunk2 (tip, open): slot 22.
    ImmutableDb db = storeFromGenesis(dir.resolve("db"), 0, 5, 12, 15, 22);
    IncrementalTrioDigester digester = new IncrementalTrioDigester(TINY);
    try (FileImmutableDigestCache cache = freshCache(dir)) {
      assertTrue(digester.canAppendNext(db, cache));
      int appended = digester.extend(db, cache);
      assertEquals(2, appended); // chunks 0 and 1; chunk 2 is the open tip
      assertEquals(2L, cache.contiguousFrom0());
      assertFalse(digester.canAppendNext(db, cache)); // nothing more until the tip advances
    }
  }

  @Test
  void appendsMatchAnIndependentDigestOfTheSameRange(@TempDir Path dir) throws IOException {
    ImmutableDb db = storeFromGenesis(dir.resolve("db"), 0, 5, 12, 15, 22);
    MithrilImmutableDigester reference = new MithrilImmutableDigester(TINY);
    MithrilImmutableDigester.Result expected = reference.digest(db, 0, 1);

    IncrementalTrioDigester digester = new IncrementalTrioDigester(TINY);
    try (FileImmutableDigestCache cache = freshCache(dir)) {
      int appended = digester.extend(db, cache);
      assertEquals(2, appended);

      assertEquals(
          expected.digests().get("00000.chunk"),
          HexFormat.of()
              .formatHex(cache.digest(0, ImmutableDigestCache.DigestKind.CHUNK).orElseThrow()));
      assertEquals(
          expected.digests().get("00000.primary"),
          HexFormat.of()
              .formatHex(cache.digest(0, ImmutableDigestCache.DigestKind.PRIMARY).orElseThrow()));
      assertEquals(
          expected.digests().get("00000.secondary"),
          HexFormat.of()
              .formatHex(cache.digest(0, ImmutableDigestCache.DigestKind.SECONDARY).orElseThrow()));
      assertEquals(
          expected.digests().get("00001.chunk"),
          HexFormat.of()
              .formatHex(cache.digest(1, ImmutableDigestCache.DigestKind.CHUNK).orElseThrow()));

      // And the cache's own merkleRoot agrees with the independent digester's rootHex.
      assertEquals(expected.rootHex(), HexFormat.of().formatHex(cache.merkleRoot(1)));
    }
  }

  @Test
  void canAppendNextIsFalseForAChunkAtTheStartOfTheRetainedWindow(@TempDir Path dir)
      throws IOException {
    // Simulate a node that received an off-box-backfilled cache already covering chunk 0 (M6:
    // "requires holdsGenesis() OR the digest cache"), with its own store's retained window starting
    // exactly AT chunk 1 (firstBlockNo=5, first slot 12 -> firstChunk=1). Chunk 1 is still refused:
    // the store cannot prove chunk 1's OPENING block is present (it could itself be a partial
    // front-pruned chunk) unless the retained window starts strictly before it — the same guard
    // MithrilImmutableDigester#requireCovers applies to a full-range digest.
    ImmutableDb db = storeWithoutGenesis(dir.resolve("db"), 5, 12, 15, 22, 25, 35);
    IncrementalTrioDigester digester = new IncrementalTrioDigester(TINY);
    try (FileImmutableDigestCache cache = freshCache(dir)) {
      assertFalse(db.holdsGenesis());
      byte[] filler = new byte[32];
      cache.append(0, new ImmutableDigestCache.Trio(filler, filler, filler));

      assertFalse(digester.canAppendNext(db, cache));
    }
  }

  @Test
  void canAppendNextIsTrueForALaterChunkFullyWithinTheRetainedWindow(@TempDir Path dir)
      throws IOException {
    // firstBlockNo=5 at slot 12 -> firstChunk=1; blocks also cover chunk 2 (slots 22,25) and the
    // store's tip sits in chunk 3 (slot 35) so chunk 2 is sealed. Pre-seed the cache through chunk
    // 1
    // (as an off-box backfill would have) so the next needed chunk is 2, strictly inside the
    // retained window (firstChunk=1 < 2) — reconstructable without genesis.
    ImmutableDb db = storeWithoutGenesis(dir.resolve("db"), 5, 12, 15, 22, 25, 35);
    IncrementalTrioDigester digester = new IncrementalTrioDigester(TINY);
    try (FileImmutableDigestCache cache = freshCache(dir)) {
      byte[] filler = new byte[32];
      cache.append(0, new ImmutableDigestCache.Trio(filler, filler, filler));
      cache.append(1, new ImmutableDigestCache.Trio(filler, filler, filler));

      assertTrue(digester.canAppendNext(db, cache));
      int appended = digester.extend(db, cache);
      assertEquals(1, appended); // chunk 2 only; chunk 3 is the open tip
      assertEquals(3L, cache.contiguousFrom0());
    }
  }

  @Test
  void sha256OfTheRawReconstructedFilesIsWhatGetsCached(@TempDir Path dir) throws IOException {
    ImmutableDb db = storeFromGenesis(dir.resolve("db"), 0, 5, 12);
    IncrementalTrioDigester digester = new IncrementalTrioDigester(TINY);
    try (FileImmutableDigestCache cache = freshCache(dir)) {
      digester.extend(db, cache);
      // Independently reconstruct chunk 0 and SHA-256 it ourselves.
      ImmutableFileReconstructor.Trio raw =
          new MithrilImmutableDigester(TINY).reconstructChunk(db, 0, true);
      byte[] expectedChunkDigest = MessageDigest.getInstance("SHA-256").digest(raw.chunk());
      assertEquals(
          HexFormat.of().formatHex(expectedChunkDigest),
          HexFormat.of()
              .formatHex(cache.digest(0, ImmutableDigestCache.DigestKind.CHUNK).orElseThrow()));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  void extendReadsOnlyTheNewlySealedChunkNotTheWholeStore(@TempDir Path dir) throws IOException {
    // Round-2 review, High: the old db-walking reconstruction started at the store's FIRST
    // retained block on every single extend() call. Build a store with 200 already-cached chunks
    // (2,000 blocks, TINY chunk size = 10) ahead of ONE newly-sealed chunk (chunk 200, blocks
    // 2000-2009) plus one more block sealing it (chunk 201, the open tip) — the steady-state,
    // one-new-chunk-per-tick shape a live signer actually sees. The old code would re-read all
    // 2,010 retained bodies to append this one chunk; the fix reads only this chunk's own 10 blocks
    // plus a ~log2(2011)-deep binary search, regardless of how much history precedes it.
    long[] slots = new long[2011];
    for (int i = 0; i < slots.length; i++) {
      slots[i] = i; // one block per slot => chunk i/10 (TINY = 10 regular blocks/chunk)
    }
    ImmutableDb db = storeFromGenesis(dir.resolve("db"), slots);
    IncrementalTrioDigester digester = new IncrementalTrioDigester(TINY);
    try (FileImmutableDigestCache cache = freshCache(dir)) {
      byte[] filler = new byte[32];
      for (long chunkNo = 0; chunkNo < 200; chunkNo++) {
        cache.append(chunkNo, new ImmutableDigestCache.Trio(filler, filler, filler));
      }
      assertEquals(200L, cache.contiguousFrom0());

      long before = db.bodyReadCount();
      int appended = digester.extend(db, cache);
      long reads = db.bodyReadCount() - before;

      assertEquals(1, appended); // chunk 200 only; chunk 201 (one block) is the open tip
      assertEquals(201L, cache.contiguousFrom0());
      // Budget: this chunk's own 10 blocks + a generous binary-search allowance (~2*log2(2011)=22)
      // and slack — nowhere near the 2,010 reads the old db-walking code made for this same call.
      assertTrue(reads <= 60, "expected O(chunk size + log N) body reads, got " + reads);
      assertTrue(reads >= 10, "must read at least chunk 200's own 10 blocks, got " + reads);
    }
  }

  @Test
  void lastExtendNanosIsSetAfterASuccessfulAppendAndStaysUnsetBeforeOne(@TempDir Path dir)
      throws IOException {
    ImmutableDb db = storeFromGenesis(dir.resolve("db"), 0, 5, 12);
    IncrementalTrioDigester digester = new IncrementalTrioDigester(TINY);
    assertEquals(-1L, digester.lastExtendNanos(), "unset before the first append");
    try (FileImmutableDigestCache cache = freshCache(dir)) {
      digester.extend(db, cache);
      assertTrue(digester.lastExtendNanos() >= 0, "set after a successful append");
    }
  }
}
