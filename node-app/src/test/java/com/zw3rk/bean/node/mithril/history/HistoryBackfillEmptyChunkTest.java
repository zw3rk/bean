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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.node.mithril.FileImmutableDigestCache;
import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import com.zw3rk.bean.node.mithril.TxRangeRootStoreFile;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A certified chunk that holds no block (a skipped immutable chunk, as on preprod) is accepted as
 * the empty-file trio and the hash chain continues across it.
 *
 * <p>Rule: the immutable DB writes one chunk file per chunk number whether or not a block landed in
 * it; an empty chunk is a 0-byte .chunk and .secondary plus a sealed .primary of all-zero offsets
 * (ouroboros-consensus ImmutableDB Impl/Index/Primary.hs, not ledger; the same trio
 * IncrementalTrioDigester.extend builds). No cardano-ledger rule applies (a8202cd7f3 and
 * conway-1.22.1.0 do not model the chunk layout).
 */
final class HistoryBackfillEmptyChunkTest {

  private static final int MAGIC = 764_824_073;

  /** Chunk 0 = real blocks, chunk 1 = skipped (empty), chunk 2 = the real blocks that follow. */
  private static ImmutableChunkSource withEmptyMiddle(
      SyntheticChunkSource real, ImmutableFileReconstructor.Trio empty, Map<String, String> out) {
    for (var e : real.digests().entrySet()) {
      String name = e.getKey();
      out.put(name.startsWith("00001") ? "00002" + name.substring(5) : name, e.getValue());
    }
    out.put("00001.chunk", SyntheticChunkSource.sha256Hex(empty.chunk()));
    out.put("00001.primary", SyntheticChunkSource.sha256Hex(empty.primary()));
    out.put("00001.secondary", SyntheticChunkSource.sha256Hex(empty.secondary()));
    return chunkNo -> chunkNo == 1 ? empty : real.fetch(chunkNo == 2 ? 1 : chunkNo);
  }

  private static ImmutableFileReconstructor.Trio emptyTrio() {
    return new ImmutableFileReconstructor.Trio(
        new byte[0],
        ImmutableFileReconstructor.primaryBytes(List.of(), MAINNET, true),
        new byte[0]);
  }

  @Test
  void aCertifiedEmptyChunkIsAcceptedAndTheChainContinuesAcrossIt(@TempDir Path dir)
      throws Exception {
    List<DecodedBlock> all =
        HistoryFixtures.decode(HistoryFixtures.resource("history/byron-6310-6335.chunk"), MAINNET);
    SyntheticChunkSource real =
        new SyntheticChunkSource(
            MAINNET, Map.of(0L, all.subList(0, 11), 1L, all.subList(11, all.size())));
    Map<String, String> digests = new HashMap<>();
    ImmutableChunkSource source = withEmptyMiddle(real, emptyTrio(), digests);
    try (TxRangeRootStoreFile ranges = TxRangeRootStoreFile.open(dir, MAGIC);
        FileImmutableDigestCache cache = FileImmutableDigestCache.open(dir, MAGIC)) {
      HistoryBackfillRunner.Result r =
          new HistoryBackfillRunner(
                  source,
                  digests,
                  ranges,
                  cache,
                  dir.resolve("backfill.cursor"),
                  all.get(0).prevHash(),
                  MAINNET)
              .run(0, 2);
      assertEquals(3, r.chunksProcessed());
      assertEquals(3, cache.contiguousFrom0());
    }
  }

  /** A skipped chunk whose files are not the empty trio is still refused byte-exactly. */
  @Test
  void anEmptyChunkWithANonZeroSecondaryIsStillRefused(@TempDir Path dir) throws Exception {
    List<DecodedBlock> all =
        HistoryFixtures.decode(HistoryFixtures.resource("history/byron-6310-6335.chunk"), MAINNET);
    SyntheticChunkSource real =
        new SyntheticChunkSource(
            MAINNET, Map.of(0L, all.subList(0, 11), 1L, all.subList(11, all.size())));
    ImmutableFileReconstructor.Trio bad =
        new ImmutableFileReconstructor.Trio(
            new byte[0], emptyTrio().primary(), new byte[] {1, 2, 3});
    Map<String, String> digests = new HashMap<>();
    ImmutableChunkSource source = withEmptyMiddle(real, bad, digests);
    try (TxRangeRootStoreFile ranges = TxRangeRootStoreFile.open(dir, MAGIC);
        FileImmutableDigestCache cache = FileImmutableDigestCache.open(dir, MAGIC)) {
      HistoryBackfillRunner runner =
          new HistoryBackfillRunner(
              source,
              digests,
              ranges,
              cache,
              dir.resolve("backfill.cursor"),
              all.get(0).prevHash(),
              MAINNET);
      assertThrows(IOException.class, () -> runner.run(0, 2));
    }
  }
}
