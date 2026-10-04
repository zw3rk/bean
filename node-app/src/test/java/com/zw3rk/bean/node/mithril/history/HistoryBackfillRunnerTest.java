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
package com.zw3rk.bean.node.mithril.history;

import static com.zw3rk.bean.node.mithril.history.HistoryFixtures.MAINNET;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.crypto.Blake2s;
import com.zw3rk.bean.node.mithril.FileImmutableDigestCache;
import com.zw3rk.bean.node.mithril.ImmutableDigestCache;
import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import com.zw3rk.bean.node.mithril.MithrilMmr;
import com.zw3rk.bean.node.mithril.TxRangeRootStoreFile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link HistoryBackfillRunner} on small real mainnet excerpts (see {@link HistoryFixtures}),
 * through the canonical {@link TxRangeRootStoreFile} / {@link FileImmutableDigestCache}. No
 * network.
 *
 * <p>Two real facts drive the data: mainnet range [3300,3315) holds exactly one transaction (its
 * root is the raw 64-byte leaf), and range [6315,6330) holds two (blocks 6316 and 6327). Splitting
 * the second excerpt into two "chunks" at block 6321 puts the range across a chunk boundary, the
 * case a resume must not get wrong.
 */
final class HistoryBackfillRunnerTest {

  private static final int MAGIC = 764_824_073;

  private static final String TX_3314 =
      "6497b33b10fa2619c6efbd9f874ecd1c91badb10bf70850732aab45b90524d9e";
  private static final String TX_6316 =
      "dbc87d198fc9f6067c8e65f89da60a944e1ef52f0c539d980ebbc95f3dc71b65";
  private static final String TX_6327 =
      "ac439284933ba4a2bc81e5e8995c4a0c0a39256884d905e74ffcdf7ba9b257e7";

  private static List<DecodedBlock> excerpt(String name) throws IOException {
    return HistoryFixtures.decode(HistoryFixtures.resource("history/" + name), MAINNET);
  }

  /** Blocks of the excerpt starting at blockNo {@code first}, as chunks cut at {@code cut}. */
  private static SyntheticChunkSource twoChunks(List<DecodedBlock> all, int cutIndex) {
    return new SyntheticChunkSource(
        MAINNET, Map.of(0L, all.subList(0, cutIndex), 1L, all.subList(cutIndex, all.size())));
  }

  private static byte[] masterLeaf(long start, byte[] root) {
    return Blake2s.hash256((start + "-" + (start + 15)).getBytes(StandardCharsets.US_ASCII), root);
  }

  private static byte[] ascii(String hex) {
    return hex.getBytes(StandardCharsets.US_ASCII);
  }

  private static HistoryBackfillRunner runner(
      SyntheticChunkSource source,
      TxRangeRootStoreFile ranges,
      ImmutableDigestCache digests,
      Path dir,
      byte[] genesis) {
    return new HistoryBackfillRunner(
        source,
        source.digests(),
        ranges,
        digests,
        dir.resolve("backfill.cursor"),
        genesis,
        MAINNET);
  }

  /** A single-transaction range is a real mainnet case; the backfill must run through it. */
  @Test
  void aRealSingleTransactionRangeIsStoredAsItsRawLeafAndTheRunCompletes(@TempDir Path dir)
      throws Exception {
    List<DecodedBlock> all = excerpt("byron-3299-3340.chunk"); // blocks 3299..3340
    SyntheticChunkSource source = twoChunks(all, 22); // chunk 0 = 3299..3320
    try (TxRangeRootStoreFile ranges = TxRangeRootStoreFile.open(dir, MAGIC);
        FileImmutableDigestCache digests = FileImmutableDigestCache.open(dir, MAGIC)) {
      HistoryBackfillRunner.Result r =
          runner(source, ranges, digests, dir, all.get(0).prevHash()).run(0, 1);
      assertEquals(2, r.chunksProcessed());
      assertEquals(2, digests.contiguousFrom0());
      assertEquals(3330, ranges.settledEnd(), "[3330,3345) is still open");
      // Windows [0,3300) are empty; [3300,3315) is the one leaf; [3315,3330) is empty again.
      assertArrayEquals(masterLeaf(3300, ascii(TX_3314)), ranges.rootWithTail(List.of()));
    }
  }

  /** The range [6315,6330) straddles the chunk 0 / chunk 1 cut; a fresh process resumes it. */
  @Test
  void resumeAcrossANonAlignedChunkBoundaryKeepsTheStraddlingRangeIntact(@TempDir Path dir)
      throws Exception {
    List<DecodedBlock> all = excerpt("byron-6310-6335.chunk"); // blocks 6310..6335
    SyntheticChunkSource source = twoChunks(all, 11); // chunk 0 = 6310..6320
    byte[] genesis = all.get(0).prevHash();
    try (TxRangeRootStoreFile ranges = TxRangeRootStoreFile.open(dir, MAGIC);
        FileImmutableDigestCache digests = FileImmutableDigestCache.open(dir, MAGIC)) {
      runner(source, ranges, digests, dir, genesis).run(0, 0); // first span only
      assertEquals(6315, ranges.settledEnd(), "the straddling range is open");
    }
    // A new process: reopen both stores, new runner, same cursor.
    try (TxRangeRootStoreFile ranges = TxRangeRootStoreFile.open(dir, MAGIC);
        FileImmutableDigestCache digests = FileImmutableDigestCache.open(dir, MAGIC)) {
      HistoryBackfillRunner.Result r = runner(source, ranges, digests, dir, genesis).run(0, 1);
      assertEquals(1, r.chunksProcessed(), "resumes at chunk 1");
      assertEquals(6330, ranges.settledEnd());
      byte[] all2 = MithrilMmr.computeRoot(List.of(ascii(TX_6316), ascii(TX_6327)));
      assertArrayEquals(
          masterLeaf(6315, all2),
          ranges.rootWithTail(List.of()),
          "the straddling range must hold BOTH transactions");
    }
  }

  /** A crash after the store appends but before the cursor save must be resumable. */
  @Test
  void aStaleCursorAfterAStoreAppendResumesIdempotently(@TempDir Path dir) throws Exception {
    List<DecodedBlock> all = excerpt("byron-6310-6335.chunk");
    SyntheticChunkSource source = twoChunks(all, 11);
    byte[] genesis = all.get(0).prevHash();
    Path cursor = dir.resolve("backfill.cursor");
    byte[] afterChunk0;
    byte[] expected;
    try (TxRangeRootStoreFile ranges = TxRangeRootStoreFile.open(dir, MAGIC);
        FileImmutableDigestCache digests = FileImmutableDigestCache.open(dir, MAGIC)) {
      HistoryBackfillRunner runner = runner(source, ranges, digests, dir, genesis);
      runner.run(0, 0);
      afterChunk0 = Files.readAllBytes(cursor);
      runner.run(0, 1);
      expected = ranges.rootWithTail(List.of());
    }
    Files.write(cursor, afterChunk0); // the crash: stores are ahead of the cursor
    try (TxRangeRootStoreFile ranges = TxRangeRootStoreFile.open(dir, MAGIC);
        FileImmutableDigestCache digests = FileImmutableDigestCache.open(dir, MAGIC)) {
      runner(source, ranges, digests, dir, genesis).run(0, 1);
      assertEquals(6330, ranges.settledEnd());
      assertEquals(2, digests.contiguousFrom0());
      assertArrayEquals(expected, ranges.rootWithTail(List.of()));
    }
  }

  @Test
  void aCursorAheadOfTheRangeStoreFailsClosed(@TempDir Path dir) throws Exception {
    List<DecodedBlock> all = excerpt("byron-6310-6335.chunk");
    SyntheticChunkSource source = twoChunks(all, 11);
    byte[] genesis = all.get(0).prevHash();
    try (TxRangeRootStoreFile ranges = TxRangeRootStoreFile.open(dir, MAGIC);
        FileImmutableDigestCache digests = FileImmutableDigestCache.open(dir, MAGIC)) {
      runner(source, ranges, digests, dir, genesis).run(0, 0);
    }
    Path other = dir.resolve("other");
    Files.createDirectories(other);
    Files.copy(dir.resolve("backfill.cursor"), other.resolve("backfill.cursor"));
    try (TxRangeRootStoreFile ranges = TxRangeRootStoreFile.open(other, MAGIC);
        FileImmutableDigestCache digests = FileImmutableDigestCache.open(other, MAGIC)) {
      HistoryBackfillRunner runner = runner(source, ranges, digests, other, genesis);
      assertThrows(
          IOException.class, () -> runner.run(0, 1), "lost store data must not be guessed");
    }
  }

  @Test
  void rejectsAChunkThatDoesNotMatchTheCertifiedDigest(@TempDir Path dir) throws Exception {
    List<DecodedBlock> all = excerpt("byron-6310-6335.chunk");
    SyntheticChunkSource real = twoChunks(all, 11);
    ImmutableChunkSource tampered =
        chunkNo -> {
          ImmutableFileReconstructor.Trio t = real.fetch(chunkNo);
          byte[] secondary = t.secondary();
          secondary[0] ^= 0xFF;
          return new ImmutableFileReconstructor.Trio(t.chunk(), t.primary(), secondary);
        };
    try (TxRangeRootStoreFile ranges = TxRangeRootStoreFile.open(dir, MAGIC);
        FileImmutableDigestCache digests = FileImmutableDigestCache.open(dir, MAGIC)) {
      HistoryBackfillRunner runner =
          new HistoryBackfillRunner(
              tampered,
              real.digests(),
              ranges,
              digests,
              dir.resolve("backfill.cursor"),
              all.get(0).prevHash(),
              MAINNET);
      assertThrows(IllegalStateException.class, () -> runner.run(0, 0));
    }
  }

  @Test
  void rejectsAFirstChunkThatDoesNotLinkToTheConfiguredGenesisHash(@TempDir Path dir)
      throws Exception {
    List<DecodedBlock> all = excerpt("byron-6310-6335.chunk");
    SyntheticChunkSource source = twoChunks(all, 11);
    try (TxRangeRootStoreFile ranges = TxRangeRootStoreFile.open(dir, MAGIC);
        FileImmutableDigestCache digests = FileImmutableDigestCache.open(dir, MAGIC)) {
      HistoryBackfillRunner runner =
          runner(source, ranges, digests, dir, GenesisAnchors.forNetwork("mainnet").orElseThrow());
      IOException e = assertThrows(IOException.class, () -> runner.run(0, 0));
      assertEquals(true, e.getMessage().contains("hash-chain break"), e.getMessage());
    }
  }

  @Test
  void diskPreflightAbortsBeforeDownloadingAnythingForAnUnreasonablyLargeSpan(@TempDir Path dir)
      throws Exception {
    ImmutableChunkSource neverCalled =
        chunkNo -> {
          fail("disk pre-flight must abort before any fetch is attempted");
          throw new IOException("unreachable");
        };
    try (TxRangeRootStoreFile ranges = TxRangeRootStoreFile.open(dir, MAGIC);
        FileImmutableDigestCache digests = FileImmutableDigestCache.open(dir, MAGIC)) {
      HistoryBackfillRunner runner =
          new HistoryBackfillRunner(
              neverCalled,
              Map.of(),
              ranges,
              digests,
              dir.resolve("backfill.cursor"),
              new byte[32],
              MAINNET);
      assertThrows(IOException.class, () -> runner.run(0, 1_000_000));
    }
  }
}
