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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.crypto.Blake2s;
import com.zw3rk.bean.node.mithril.FileImmutableDigestCache;
import com.zw3rk.bean.node.mithril.ImmutableBlock;
import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import com.zw3rk.bean.node.mithril.TxRangeRootStore;
import com.zw3rk.bean.node.mithril.TxRangeRootStoreFile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * LOCAL-ONLY gate over the two real mainnet Byron chunk trios 00000 and 00001 (about 35 MB, never
 * committed: plan section 8 item 9). It skips, reported as SKIPPED, unless {@code
 * -Dbean.evidence.dir=<dir>} points at a directory holding {@code mithril-history/} with {@code
 * 0000{0,1}.{chunk,primary,secondary}} and {@code digests-00000-00001.json} (the files the Mithril
 * CDN serves, verified against the certified {@code mainnet-e659-i9233} digest list). The committed
 * excerpt tests are the always-on gate; this one adds the full-chunk checks: the configured genesis
 * hash, the hash chain across the 00000 to 00001 handover, byte-exact reconstruction of the sealed
 * files (OQ-1a), and a complete run over both chunks through the single-transaction range.
 */
final class HistoryBackfillLocalGateTest {

  private static final int MAGIC = 764_824_073;

  private static Path evidence() {
    String dir = System.getProperty("bean.evidence.dir");
    Assumptions.assumeTrue(dir != null, "no -Dbean.evidence.dir");
    Path p = Path.of(dir, "mithril-history");
    Assumptions.assumeTrue(
        Files.isRegularFile(p.resolve("00001.secondary")), "no <evidence-dir>/mithril-history");
    return p;
  }

  private static ImmutableFileReconstructor.Trio trio(Path dir, String n) throws IOException {
    return new ImmutableFileReconstructor.Trio(
        Files.readAllBytes(dir.resolve(n + ".chunk")),
        Files.readAllBytes(dir.resolve(n + ".primary")),
        Files.readAllBytes(dir.resolve(n + ".secondary")));
  }

  private static List<DecodedBlock> decode(byte[] chunk) {
    return HistoryFixtures.decode(chunk, MAINNET);
  }

  @Test
  void genesisLinkHashChainAndSealedTrioByteExactOnTheRealChunks() throws Exception {
    Path dir = evidence();
    List<DecodedBlock> c0 = decode(trio(dir, "00000").chunk());
    List<DecodedBlock> c1 = decode(trio(dir, "00001").chunk());
    assertTrue(c0.get(0).isEbb());
    assertArrayEquals(GenesisAnchors.forNetwork("mainnet").orElseThrow(), c0.get(0).prevHash());
    for (List<DecodedBlock> chunk : List.of(c0, c1)) {
      for (int i = 1; i < chunk.size(); i++) {
        assertArrayEquals(chunk.get(i - 1).hash(), chunk.get(i).prevHash(), "link at " + i);
      }
    }
    assertArrayEquals(
        c0.get(c0.size() - 1).hash(), c1.get(0).prevHash(), "00000 to 00001 handover");
    for (String n : List.of("00000", "00001")) {
      ImmutableFileReconstructor.Trio real = trio(dir, n);
      List<ImmutableBlock> blocks = new ArrayList<>();
      for (ImmutableChunk.Block b : ImmutableChunk.blocks(real.chunk())) {
        blocks.add(DecodedBlock.decode(b.raw(), MAINNET).toImmutableBlock());
      }
      ImmutableFileReconstructor.Trio rebuilt =
          ImmutableFileReconstructor.reconstruct(blocks, MAINNET, true);
      assertArrayEquals(real.chunk(), rebuilt.chunk(), n + ".chunk");
      assertArrayEquals(real.primary(), rebuilt.primary(), n + ".primary");
      assertArrayEquals(real.secondary(), rebuilt.secondary(), n + ".secondary");
    }
  }

  @Test
  void aCompleteRunOverChunksZeroAndOneStoresTheSingleTransactionRange(@TempDir Path work)
      throws Exception {
    Path dir = evidence();
    ImmutableChunkSource source =
        n -> {
          if (n > 1) {
            throw new IOException("evidence has only chunks 0 and 1");
          }
          return trio(dir, "%05d".formatted(n));
        };
    try (TxRangeRootStoreFile ranges = TxRangeRootStoreFile.open(work, MAGIC);
        FileImmutableDigestCache digests = FileImmutableDigestCache.open(work, MAGIC)) {
      new HistoryBackfillRunner(
              source,
              DigestList.parse(Files.readAllBytes(dir.resolve("digests-00000-00001.json"))),
              ranges,
              digests,
              work.resolve("backfill.cursor"),
              GenesisAnchors.forNetwork("mainnet").orElseThrow(),
              MAINNET)
          .run(0, 1);
      assertEquals(2, digests.contiguousFrom0());
      assertTrue(ranges.settledEnd() > 3315, "ran through the single-transaction range");
      // [3300,3315) has one tx, so its peak is the master leaf over the raw 64-byte leaf.
      byte[] leaf =
          Blake2s.hash256(
              "3300-3315".getBytes(StandardCharsets.US_ASCII),
              "6497b33b10fa2619c6efbd9f874ecd1c91badb10bf70850732aab45b90524d9e"
                  .getBytes(StandardCharsets.US_ASCII));
      List<TxRangeRootStore.Peak> peaks = ranges.rebuildPeaksAt(3315);
      assertEquals(1, peaks.size());
      assertArrayEquals(leaf, peaks.get(0).root());
    }
  }
}
