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

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * <b>Plan §5 MW3 gate:</b> the real mainnet range {@code [14022495,14022510)} and the Byron range
 * {@code [1500000,1500015)} reproduce the published Mithril sub-roots, using bean's own {@link
 * VolatileTxTail} (leaf ordering + {@link MithrilMmr}) and {@link TxRangeRootStoreFile} (the
 * master-map leaf), not a re-run of the research scripts.
 *
 * <h2>Provenance</h2>
 *
 * <ul>
 *   <li>Mainnet range: 55 transaction hashes fetched read-only from Koios 2026-10-04 ({@code
 *       koios-block-txs-14022495-14022509.json}, this class's {@code mithril/ctx-real-data} test
 *       resource, copied verbatim from {@code
 *       $G/data/mithril/koios-block-txs-14022495-14022509.json}); the expected sub-root, master
 *       leaf and master root below were independently computed and verified against the
 *       aggregator's own Merkle proof and a real certificate by the plan's research (DRAFT §1.3,
 *       {@code ctx_range_check.py}) and reproduced again for this test ({@code mmr_check_lib.py}'s
 *       model, byte-for-byte).
 *   <li>Byron range: 10 transaction hashes from the same Koios fetch, extended by the plan's
 *       independent review to the Byron era (REVIEW §1.1, {@code byron_range_check.py}); verified
 *       against a live mainnet certificate for beacon {@code (659, 14022689)}.
 * </ul>
 *
 * <p>This test does <b>not</b> attempt the full 927,755-leaf master root (that needs the whole
 * chain's history — {@code HistoryBackfill}, MW4); it reproduces the one sub-root each published
 * proof names, plus (via {@link TxRangeRootStoreFile#mapLeafFor}) the one master-map leaf that
 * range contributes, both independently verifiable facts about real mainnet data.
 *
 * <p><b>Round-2 note:</b> this no longer drives a real, persisted {@link TxRangeRootStoreFile}
 * through {@link TxRangeRootStoreFile#append} for these ranges: the frozen interface's v2 append
 * contract (round-2 architect decision item 1) requires {@code start == settledEnd()} exactly, so a
 * fresh store could only reach a mainnet-scale {@code start} like 14,022,495 by replaying ~934,833
 * {@code appendEmpty} windows first — not what this test is for. {@link
 * TxRangeRootStoreFile#mapLeafFor} isolates the exact same leaf formula {@link
 * TxRangeRootStoreFile#append} uses internally without that replay; {@code
 * TxRangeRootStoreFileTest} separately covers the stateful append/checkpoint/peaks machinery.
 */
final class CtxRealDataVectorTest {

  private record Tx(long blockHeight, String txHashHex) {}

  private static List<Tx> loadKoiosTxs(String resourcePath) throws IOException {
    String json;
    try (InputStream in = CtxRealDataVectorTest.class.getResourceAsStream(resourcePath)) {
      if (in == null) {
        throw new IOException("test resource not found: " + resourcePath);
      }
      json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    Object parsed = DiagnosticsJson.parse(json);
    if (!(parsed instanceof List<?> list)) {
      throw new IOException(resourcePath + " is not a JSON array");
    }
    List<Tx> txs = new ArrayList<>();
    for (Object o : list) {
      @SuppressWarnings("unchecked")
      Map<String, Object> row = (Map<String, Object>) o;
      long blockHeight = ((Number) row.get("block_height")).longValue();
      String txHash = (String) row.get("tx_hash");
      txs.add(new Tx(blockHeight, txHash));
    }
    return txs;
  }

  /**
   * Group Koios (block_height, tx_hash) rows into {@link BlockSource}s for {@link VolatileTxTail}.
   */
  private static List<BlockSource> toBlockSources(List<Tx> txs, long rangeStart, long rangeEnd) {
    Map<Long, List<byte[]>> byBlock = new java.util.TreeMap<>();
    HexFormat hex = HexFormat.of();
    for (Tx t : txs) {
      if (t.blockHeight() < rangeStart || t.blockHeight() >= rangeEnd) {
        continue;
      }
      byBlock
          .computeIfAbsent(t.blockHeight(), k -> new ArrayList<>())
          .add(hex.parseHex(t.txHashHex()));
    }
    List<BlockSource> sources = new ArrayList<>();
    for (Map.Entry<Long, List<byte[]>> e : byBlock.entrySet()) {
      sources.add(
          new BlockSource(
              e.getKey(),
              0,
              SyntheticHash.of(e.getKey()),
              SyntheticHash.of(e.getKey() - 1),
              e.getValue(),
              new byte[] {0}));
    }
    return sources;
  }

  /** A stable, unique 32-byte filler per block number — BlockSource needs a hash/prevHash shape. */
  private static final class SyntheticHash {
    static byte[] of(long blockNo) {
      byte[] h = new byte[32];
      java.nio.ByteBuffer.wrap(h).putLong(24, blockNo);
      return h;
    }
  }

  @Test
  void mainnetRangeReproducesThePublishedSubRootAndMasterLeaf() throws IOException {
    List<Tx> txs = loadKoiosTxs("/mithril/ctx-real-data/koios-block-txs-14022495-14022509.json");
    List<BlockSource> blocks = toBlockSources(txs, 14022495, 14022510);

    List<byte[]> leaves = VolatileTxTail.leavesFor(blocks);
    assertEquals(55, leaves.size(), "the published proof covers exactly 55 transactions");
    byte[] subRoot = MithrilMmr.computeRoot(leaves);

    // DRAFT §1.3 / ctx_range_check.py, verified against mainnet-proof-ctx-...json + the
    // aggregator's own sub-proof root for range [14022495,14022510).
    assertEquals(
        "40a7ca56798b3c7f40a0024fc59395d0ee0fb70ff3ad502574c38648e4112be7",
        HexFormat.of().formatHex(subRoot));

    // The master-map leaf TxRangeRootStoreFile#append would compute for this one range must equal
    // the published master leaf at MMR position 1855486 (mainnet-proof-ctx-...json, DRAFT §1.3).
    byte[] masterLeaf = TxRangeRootStoreFile.mapLeafFor(14022495, subRoot);
    assertEquals(
        "b67b84bd262b00c876da0d50831a504194c0e888fa3ab366ea303b5634082d38",
        HexFormat.of().formatHex(masterLeaf));
  }

  @Test
  void byronRangeReproducesThePublishedSubRootAndMasterLeaf() throws IOException {
    List<Tx> txs = loadKoiosTxs("/mithril/ctx-real-data/koios-byron-block-txs-1500000.json");
    List<BlockSource> blocks = toBlockSources(txs, 1500000, 1500015);

    List<byte[]> leaves = VolatileTxTail.leavesFor(blocks);
    assertEquals(10, leaves.size(), "the Byron range [1500000,1500015) carries 10 transactions");
    byte[] subRoot = MithrilMmr.computeRoot(leaves);

    // REVIEW §1.1 / byron_range_check.py, verified against a live mainnet certificate for beacon
    // (659, 14022689) — the plan's independent extension of the mainnet check to Byron.
    assertEquals(
        "32793c8e82d1f36207e5b693f6141f36fab4b1ac28b45f3325432ea6a7424d86",
        HexFormat.of().formatHex(subRoot));

    byte[] masterLeaf = TxRangeRootStoreFile.mapLeafFor(1500000, subRoot);
    assertEquals(
        "8dc6c8495f81a4a4c4fbd759316369d8c4df497c3434f3460e0624e5dfdadb46",
        HexFormat.of().formatHex(masterLeaf));
  }
}
