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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.node.mithril.FileImmutableDigestCache;
import com.zw3rk.bean.node.mithril.TxRangeRootStoreFile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S3a fix B at the runner: one durable commit of the range store per chunk, parallel fetch, and
 * byte identity with the sequential per-append tool that wrote the stores before. Real mainnet
 * Byron blocks (see {@link HistoryFixtures}) cut into four chunks.
 */
final class HistoryBackfillBatchTest {

  private static final int MAGIC = 764_824_073;
  private static final String[] FILES = {
    "ctx-ranges.bin", "ctx-ranges.ckpt", "cdb-digests.bin", "cdb-digests.bin.crc", "backfill.cursor"
  };

  private static List<DecodedBlock> blocks() throws IOException {
    return HistoryFixtures.decode(
        HistoryFixtures.resource("history/byron-3299-3340.chunk"), MAINNET);
  }

  /** Four chunks cut at block indexes 11/22/33. */
  private static SyntheticChunkSource source(List<DecodedBlock> all) {
    return new SyntheticChunkSource(
        MAINNET,
        Map.of(
            0L, all.subList(0, 11),
            1L, all.subList(11, 22),
            2L, all.subList(22, 33),
            3L, all.subList(33, all.size())));
  }

  /** The tool as it was: per-append durability, one archive at a time. */
  private static void sequential(Path dir, SyntheticChunkSource src, byte[] genesis, long to)
      throws IOException {
    try (TxRangeRootStoreFile ranges = TxRangeRootStoreFile.open(dir, MAGIC);
        FileImmutableDigestCache digests = FileImmutableDigestCache.open(dir, MAGIC)) {
      new HistoryBackfillRunner(
              src, src.digests(), ranges, digests, dir.resolve("backfill.cursor"), genesis, MAINNET)
          .run(0, to);
    }
  }

  /** The tool now: batched store, one commit per chunk, 4 fetch threads. */
  private static void batched(Path dir, SyntheticChunkSource src, byte[] genesis, long to)
      throws IOException {
    try (TxRangeRootStoreFile ranges = TxRangeRootStoreFile.openBatched(dir, MAGIC);
        FileImmutableDigestCache digests = FileImmutableDigestCache.open(dir, MAGIC);
        PrefetchingChunkSource prefetch = new PrefetchingChunkSource(src, 4, 8, 1 << 28, to)) {
      new HistoryBackfillRunner(
              prefetch,
              src.digests(),
              ranges,
              digests,
              dir.resolve("backfill.cursor"),
              genesis,
              MAINNET)
          .withFetchSlots(4)
          .withDurableCommit(ranges::commit)
          .run(0, to);
    }
  }

  private static void assertSameStores(Path expected, Path actual, String why) throws IOException {
    for (String f : FILES) {
      assertArrayEquals(
          Files.readAllBytes(expected.resolve(f)),
          Files.readAllBytes(actual.resolve(f)),
          why + ": " + f);
    }
  }

  @Test
  void batchedParallelBuildIsByteIdenticalToTheSequentialPerAppendBuild(@TempDir Path dir)
      throws IOException {
    List<DecodedBlock> all = blocks();
    byte[] genesis = all.get(0).prevHash();
    sequential(dir.resolve("seq"), source(all), genesis, 3);
    batched(dir.resolve("bat"), source(all), genesis, 3);
    assertSameStores(dir.resolve("seq"), dir.resolve("bat"), "batched+parallel vs sequential");
  }

  @Test
  void aWorkDirBegunByThePerAppendToolResumesWithTheBatchedOne(@TempDir Path dir)
      throws IOException {
    List<DecodedBlock> all = blocks();
    byte[] genesis = all.get(0).prevHash();
    sequential(dir.resolve("seq"), source(all), genesis, 3);
    sequential(dir.resolve("mix"), source(all), genesis, 1); // the old tool stops after chunk 1
    batched(dir.resolve("mix"), source(all), genesis, 3); // the new one continues
    assertSameStores(dir.resolve("seq"), dir.resolve("mix"), "old tool then new tool");
  }

  /** The kill is an exception out of the commit step: before it, or after the store committed. */
  private static final class Kill extends IOException {
    Kill(String m) {
      super(m);
    }
  }

  @Test
  void aKillBeforeOrAfterAnyChunkCommitResumesToTheSameFiles(@TempDir Path dir) throws IOException {
    List<DecodedBlock> all = blocks();
    byte[] genesis = all.get(0).prevHash();
    sequential(dir.resolve("seq"), source(all), genesis, 3);
    for (int killChunk = 0; killChunk <= 3; killChunk++) {
      for (boolean afterCommit : new boolean[] {false, true}) {
        Path d = dir.resolve("kill" + killChunk + (afterCommit ? "a" : "b"));
        int[] calls = {0};
        int kc = killChunk;
        SyntheticChunkSource src = source(all);
        // Before-commit kill: the chunk's records are appended but not committed, the cursor is
        // one chunk behind. After-commit kill: the store committed, the cursor is one behind it.
        assertThrows(Kill.class, () -> runKilled(d, src, genesis, afterCommit, kc, calls));
        batched(d, source(all), genesis, 3); // a fresh process resumes
        assertSameStores(
            dir.resolve("seq"), d, "kill at chunk " + killChunk + " afterCommit=" + afterCommit);
      }
    }
  }

  private static void runKilled(
      Path d,
      SyntheticChunkSource src,
      byte[] genesis,
      boolean afterCommit,
      int killChunk,
      int[] calls)
      throws IOException {
    try (TxRangeRootStoreFile ranges = TxRangeRootStoreFile.openBatched(d, MAGIC);
        FileImmutableDigestCache digests = FileImmutableDigestCache.open(d, MAGIC)) {
      new HistoryBackfillRunner(
              src, src.digests(), ranges, digests, d.resolve("backfill.cursor"), genesis, MAINNET)
          .withDurableCommit(
              () -> {
                int n = calls[0]++;
                if (n == killChunk && !afterCommit) {
                  throw new Kill("killed before the commit of chunk " + n);
                }
                ranges.commit();
                if (n == killChunk) {
                  throw new Kill("killed after the commit of chunk " + n);
                }
              })
          .run(0, 3);
    }
  }
}
