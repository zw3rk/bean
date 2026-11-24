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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The epoch probe writes the fold's UTxO at each boundary a batch crosses, and leaves the fold
 * exactly as one {@link MultiEraReplay#applyBlocks} call over the whole batch would.
 */
final class EpochLedgerProbeTest {

  private static List<byte[]> previewAlonzoBlocks() throws IOException {
    try (InputStream in =
        EpochLedgerProbeTest.class.getResourceAsStream("/immutable/preview-alonzo-head.cbor")) {
      List<byte[]> blocks = new ArrayList<>();
      for (ImmutableChunk.Block b : ImmutableChunk.blocks(in.readAllBytes())) {
        blocks.add(b.raw());
      }
      return blocks;
    }
  }

  @Test
  void writesTheUtxoAtTheBoundaryAndFoldsAsOneBatchWould(@TempDir Path dir) throws IOException {
    List<byte[]> blocks = previewAlonzoBlocks();
    List<ChainStore.Meta> metas;
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      metas = new ChainStore(new MultiEraReplay(2_000_000L), db).decodeBatch(blocks).metas();
    }
    assertEquals(3, metas.size());
    long s0 = metas.get(0).slot();
    long s2 = metas.get(2).slot();
    assertTrue(s2 > s0, "the fixture's blocks advance in slot");
    // An epoch that ends between the second and the third block: one boundary in the batch.
    long epochLength = metas.get(2).slot();
    assertTrue(metas.get(1).slot() < epochLength);
    Path out = dir.resolve("epochs.tsv");
    EpochLedgerProbe probe = new EpochLedgerProbe(out, EpochSchedule.fromGenesis(epochLength));

    MultiEraReplay probed = new MultiEraReplay(2_000_000L);
    probe.apply(probed, blocks, metas);

    MultiEraReplay firstTwo = new MultiEraReplay(2_000_000L);
    firstTwo.applyBlocks(blocks.subList(0, 2));
    MultiEraReplay whole = new MultiEraReplay(2_000_000L);
    whole.applyBlocks(blocks);

    List<String> lines = Files.readAllLines(out);
    assertEquals(2, lines.size(), "a header and one row: the batch crosses one boundary");
    String[] row = lines.get(1).split("\t");
    long[] atBoundary = firstTwo.utxoCountAndLovelace();
    assertEquals("0", row[0], "the row is for the epoch that ended");
    assertEquals("2", row[2], "two blocks in that epoch");
    assertEquals(Long.toString(atBoundary[0]), row[5], "the UTxO count after its last block");
    assertEquals(Long.toString(atBoundary[1]), row[6], "the UTxO lovelace after its last block");
    assertArrayEquals(whole.utxoCountAndLovelace(), probed.utxoCountAndLovelace());
    assertEquals(whole.txApplied(), probed.txApplied());
    assertEquals(whole.witnessViolations(), probed.witnessViolations());
    assertEquals(whole.danglingInputs(), probed.danglingInputs());
  }

  @Test
  void offByDefaultWritesNothing(@TempDir Path dir) throws IOException {
    EpochLedgerProbe probe = EpochLedgerProbe.fromProperty();
    assertFalse(probe.enabled(), "no -D" + EpochLedgerProbe.PROPERTY + " given");
    List<byte[]> blocks = previewAlonzoBlocks();
    MultiEraReplay probed = new MultiEraReplay(2_000_000L);
    probe.apply(probed, blocks, List.of());
    MultiEraReplay whole = new MultiEraReplay(2_000_000L);
    whole.applyBlocks(blocks);
    assertArrayEquals(whole.utxoCountAndLovelace(), probed.utxoCountAndLovelace());
    try (var files = Files.list(dir)) {
      assertEquals(0, files.count());
    }
  }
}
