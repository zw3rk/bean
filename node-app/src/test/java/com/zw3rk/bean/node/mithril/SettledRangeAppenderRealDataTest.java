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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.node.mithril.SettledRangeAppenderTest.FakeBlocks;
import com.zw3rk.bean.node.mithril.SettledRangeAppenderTest.FakeStore;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S2a gate: the ranges MW3's and S0b's real mainnet vectors use, fed through {@link
 * SettledRangeAppender} as settled blocks, reproduce the published sub-roots and master leaves —
 * including a run of empty windows and the single-transaction window (raw 64-byte root). Vectors:
 * {@code mithril/ctx-real-data/koios-*.json} (Koios, MW3) and {@code
 * mithril/vectors/ctx-range-single-leaf-3300-3315.json} (Koios + aggregator proof, S0b).
 */
final class SettledRangeAppenderRealDataTest {

  private static final HexFormat HEX = HexFormat.of();

  @SuppressWarnings("unchecked")
  private static Object json(String resource) throws IOException {
    try (InputStream in = SettledRangeAppenderRealDataTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IOException("missing test resource " + resource);
      }
      return DiagnosticsJson.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  /**
   * Koios rows (block_height, tx_hash) as settled blocks over [start, start+15), empties filled.
   */
  @SuppressWarnings("unchecked")
  private static FakeBlocks koiosWindow(String resource, long start) throws IOException {
    Map<Long, List<byte[]>> byBlock = new java.util.TreeMap<>();
    for (Object o : (List<Object>) json(resource)) {
      Map<String, Object> row = (Map<String, Object>) o;
      long height = ((Number) row.get("block_height")).longValue();
      if (height >= start && height < start + 15) {
        byBlock
            .computeIfAbsent(height, k -> new ArrayList<>())
            .add(HEX.parseHex((String) row.get("tx_hash")));
      }
    }
    FakeBlocks blocks = new FakeBlocks(start + 14);
    for (Map.Entry<Long, List<byte[]>> e : byBlock.entrySet()) {
      blocks.put(SettledRangeAppenderTest.blk(e.getKey(), e.getValue().toArray(new byte[0][])));
    }
    // a volatile block above the settled tip must stay unread
    blocks.put(SettledRangeAppenderTest.blk(start + 15, SettledRangeAppenderTest.tx(1)));
    return blocks.fillEmpty(start, start + 14);
  }

  private static void assertWindow(
      String resource, long start, String subRootHex, String masterLeafHex) throws IOException {
    FakeBlocks blocks = koiosWindow(resource, start);
    FakeStore store = new FakeStore(start); // handover from a backfilled store
    SettledRangeAppender.Result r = new SettledRangeAppender(store, blocks, 10, w -> {}).tick();
    assertEquals(1, r.appended());
    assertEquals(start + 15, store.settledEnd());
    byte[] root = store.roots.get(0).root();
    assertEquals(subRootHex, HEX.formatHex(root));
    assertEquals(masterLeafHex, HEX.formatHex(TxRangeRootStoreFile.mapLeafFor(start, root)));
  }

  @Test
  void mainnetRange14022495ReproducesTheSubRootAndMasterLeaf() throws IOException {
    assertWindow(
        "/mithril/ctx-real-data/koios-block-txs-14022495-14022509.json",
        14022495,
        "40a7ca56798b3c7f40a0024fc59395d0ee0fb70ff3ad502574c38648e4112be7",
        "b67b84bd262b00c876da0d50831a504194c0e888fa3ab366ea303b5634082d38");
  }

  @Test
  void byronRange1500000ReproducesTheSubRootAndMasterLeaf() throws IOException {
    assertWindow(
        "/mithril/ctx-real-data/koios-byron-block-txs-1500000.json",
        1500000,
        "32793c8e82d1f36207e5b693f6141f36fab4b1ac28b45f3325432ea6a7424d86",
        "8dc6c8495f81a4a4c4fbd759316369d8c4df497c3434f3460e0624e5dfdadb46");
  }

  /**
   * From an empty real {@link TxRangeRootStoreFile}: 220 empty windows (blocks 0-3299, as on
   * mainnet), then the single-transaction window [3300,3315) whose sub-root is the raw 64-byte tx
   * hex and whose master leaf and (one-leaf) master root are the published ones.
   */
  @Test
  @SuppressWarnings("unchecked")
  void emptyPrefixThenTheSingleTransactionWindowThroughARealStore(@TempDir Path dir)
      throws IOException {
    Map<String, Object> v =
        (Map<String, Object>) json("/mithril/vectors/ctx-range-single-leaf-3300-3315.json");
    byte[] txHash = HEX.parseHex((String) ((Map<String, Object>) v.get("tx")).get("tx_hash"));
    FakeBlocks blocks =
        new FakeBlocks(3314).put(SettledRangeAppenderTest.blk(3314, txHash)).fillEmpty(0, 3314);
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir, 764824073)) {
      SettledRangeAppender.Result r = new SettledRangeAppender(store, blocks, 1000, w -> {}).tick();
      assertEquals(220, r.empty());
      assertEquals(1, r.appended());
      assertEquals(SettledRangeAppender.State.CAUGHT_UP, r.state());
      assertEquals(3315, store.settledEnd());
      byte[] masterLeaf = HEX.parseHex((String) v.get("expected_master_leaf_hex"));
      assertArrayEquals(masterLeaf, store.rootWithTail(List.of())); // one-leaf MMR root = leaf
    }
  }
}
