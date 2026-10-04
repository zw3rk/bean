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
import static com.zw3rk.bean.node.mithril.history.HistoryFixtures.PREVIEW;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * {@link DecodedBlock} over small real excerpts of three eras (Byron, Shelley, Conway): hash-chain
 * linkage, block numbers, and the transaction hashes against an independent Koios oracle. The
 * segwit path serves 9,025 of mainnet's 9,233 chunks; before this class only Byron was exercised.
 * See {@link HistoryFixtures} for the excerpts' provenance.
 */
final class DecodedBlockRealExcerptTest {

  private static void assertLinkedAndConsecutive(List<DecodedBlock> blocks) {
    for (int i = 1; i < blocks.size(); i++) {
      assertArrayEquals(blocks.get(i - 1).hash(), blocks.get(i).prevHash(), "prevHash at " + i);
      assertEquals(blocks.get(i - 1).blockNo() + 1, blocks.get(i).blockNo(), "blockNo at " + i);
    }
  }

  private static void assertMatchesOracle(
      List<DecodedBlock> blocks, Map<String, Set<String>> oracle) {
    for (DecodedBlock b : blocks) {
      String hash = HexFormat.of().formatHex(b.hash());
      assertEquals(
          oracle.getOrDefault(hash, Set.of()),
          HistoryFixtures.hexSet(b.txHashes()),
          "txs of block " + b.blockNo() + " (" + hash + ")");
    }
  }

  @Test
  void byronExcerptLinksAndMatchesKoios() throws Exception {
    List<DecodedBlock> blocks =
        HistoryFixtures.decode(HistoryFixtures.resource("history/byron-3299-3340.chunk"), MAINNET);
    assertEquals(42, blocks.size());
    assertEquals(3299, blocks.get(0).blockNo());
    assertLinkedAndConsecutive(blocks);
    blocks.forEach(b -> assertFalse(b.isEbb()));
    Map<String, Set<String>> oracle = HistoryFixtures.oracle("byron");
    // Block 3314 carries the one transaction of range [3300,3315).
    assertEquals(1, blocks.get(3314 - 3299).txHashes().size());
    assertEquals(
        Set.of("6497b33b10fa2619c6efbd9f874ecd1c91badb10bf70850732aab45b90524d9e"),
        HistoryFixtures.hexSet(blocks.get(3314 - 3299).txHashes()));
    assertMatchesOracle(blocks.subList(3314 - 3299, 3315 - 3299), oracle);
  }

  @Test
  void byronTwoTransactionRangeExcerptMatchesKoios() throws Exception {
    List<DecodedBlock> blocks =
        HistoryFixtures.decode(HistoryFixtures.resource("history/byron-6310-6335.chunk"), MAINNET);
    assertLinkedAndConsecutive(blocks);
    Map<String, Set<String>> oracle = HistoryFixtures.oracle("byron");
    assertMatchesOracle(List.of(blocks.get(6316 - 6310), blocks.get(6327 - 6310)), oracle);
  }

  @Test
  void shelleyExcerptHasTheRightTagLinksAndMatchesKoios() throws Exception {
    List<DecodedBlock> blocks =
        HistoryFixtures.decode(
            HistoryFixtures.resource("history/shelley-209-first3.chunk"), MAINNET);
    assertEquals(3, blocks.size());
    blocks.forEach(b -> assertEquals(2, b.eraTag(), "Shelley is era tag 2"));
    assertEquals(List.of(9, 3, 8), blocks.stream().map(b -> b.txHashes().size()).toList());
    assertLinkedAndConsecutive(blocks);
    assertMatchesOracle(blocks, HistoryFixtures.oracle("shelley"));
  }

  @Test
  void conwayChunkLinksAndMatchesKoios() throws Exception {
    List<DecodedBlock> blocks =
        HistoryFixtures.decode(HistoryFixtures.resource("immutable/27201.chunk"), PREVIEW);
    assertEquals(List.of(1, 0, 1, 1, 0), blocks.stream().map(b -> b.txHashes().size()).toList());
    assertLinkedAndConsecutive(blocks);
    assertMatchesOracle(blocks, HistoryFixtures.oracle("conway"));
  }
}
