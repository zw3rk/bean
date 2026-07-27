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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.analytics.JsonEachRowSinks;
import com.zw3rk.bean.index.dex.SundaeSwapV3;
import com.zw3rk.bean.index.dex.SundaeSwapV3FixtureSupport;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The SundaeSwap V3 fast backfill must be byte-identical across its two off-heap candidate backends
 * (#97 — nothing stays LSM-only): the RocksDB read view's by-policy candidate scan ({@code
 * BY_POLICY} secondary) must yield the same candidate set + rows as the LSM's by-pool-NFT-prefix
 * scan ({@code byAsset}). The LSM is the correctness oracle; both fold the same chain, so the
 * narrowed streams and the emitted {@code dex_pool_state} / {@code dex_swap} rows must match
 * exactly.
 *
 * <p>This is the synthetic ground-truth gate (CLAUDE.md §"Synthetic ground truth"): a hand-built
 * corpus of pool-NFT + order outputs (spent and unspent) whose candidate set is known by
 * construction, plus a real captured scoop fixture folded into both real stores so a divergence
 * surfaces as a local assertion — no live node, no 487 GB LSM.
 */
final class SundaeV3FastBackfillRocksDbVsLsmTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final String NETWORK = "mainnet";

  // The pool-NFT label (CIP-67 222) is the 4 bytes of the pool-NFT asset-key prefix after the
  // policy.
  private static final byte[] POOL_POLICY = SundaeSwapV3.poolPolicy();
  private static final byte[] POOL_NFT_LABEL =
      Arrays.copyOfRange(
          SundaeSwapV3.poolNftAssetPrefix(), POOL_POLICY.length, POOL_POLICY.length + 4);

  /** A valid Sundae pool NFT asset: policy ‖ (label ‖ 28-byte pool id). */
  private static AssetId poolNft(int poolIdFill) {
    byte[] name = new byte[POOL_NFT_LABEL.length + 28];
    System.arraycopy(POOL_NFT_LABEL, 0, name, 0, POOL_NFT_LABEL.length);
    Arrays.fill(name, POOL_NFT_LABEL.length, name.length, (byte) poolIdFill);
    return new AssetId(POOL_POLICY.clone(), name);
  }

  @Test
  void poolCandidateScanIsByteIdenticalRocksDbVsLsm(@TempDir Path dir) throws IOException {
    // Corpus: three pool-NFT outputs (two unspent, one spent by a later tx) + two order outputs
    // (both spent). Every POOL_POLICY asset is a valid pool NFT, so the by-policy scan (RocksDB)
    // and
    // the by-pool-NFT-prefix scan (LSM) see the same candidate set by construction.
    AssetId p1 = poolNft(0x11);
    AssetId p2 = poolNft(0x22);
    AssetId p3 = poolNft(0x33);
    byte[] orderAddr = orderAddress();

    List<IngestBlock> corpus =
        List.of(
            mintBlock(100, 0xA1, 1, 0x10, p1, Fixtures.baseAddress(0x01, 0x02)),
            mintBlock(200, 0xA2, 2, 0x20, p2, Fixtures.baseAddress(0x03, 0x04)),
            mintBlock(300, 0xA3, 3, 0x30, p3, Fixtures.baseAddress(0x05, 0x06)),
            spendBlock(400, 0xA4, 4, 0x40, new OutputRef(Fixtures.txId(0x30), 0)),
            twoOrderBlock(500, 0xA5, 5, 0x50, orderAddr),
            spendTwoBlock(
                600,
                0xA6,
                6,
                0x60,
                new OutputRef(Fixtures.txId(0x50), 0),
                new OutputRef(Fixtures.txId(0x50), 1)));

    List<String> lsm;
    List<String> lsmByRefs;
    try (OffHeapIndex offHeap = foldOffHeap(dir.resolve("lsm"), corpus)) {
      lsm = new ArrayList<>();
      offHeap.forEachMatchByAssetPrefix(
          SundaeSwapV3.poolNftAssetPrefix(), m -> lsm.add(describe(m)));
      lsmByRefs = new ArrayList<>();
      offHeap.forEachMatchByRefs(orderRefs(0x50), m -> lsmByRefs.add(describe(m)));
    }

    List<String> rocks;
    List<String> rocksByRefs;
    try (RocksDbReadView view = foldRocksReadView(dir.resolve("rocks"), corpus)) {
      rocks = new ArrayList<>();
      view.forEachMatchByPolicy(SundaeSwapV3.poolPolicy(), m -> rocks.add(describe(m)));
      rocksByRefs = new ArrayList<>();
      view.forEachMatchByRefs(orderRefs(0x50), m -> rocksByRefs.add(describe(m)));
    }

    // Same candidate set, same ascending-refKey order, same spend state — the LSM is the oracle.
    assertEquals(lsm, rocks, "by-policy candidate scan must match the LSM by-pool-NFT-prefix scan");
    assertEquals(3, rocks.size(), "three pool candidates in the corpus");
    assertTrue(
        rocks.stream().anyMatch(d -> d.contains("spent=" + HEX.formatHex(Fixtures.txId(0x40)))),
        "the spent pool candidate carries its spend: " + rocks);
    assertTrue(rocks.stream().anyMatch(d -> d.contains("spent=none")), "unspent pools present");

    // The by-refs order-resolution accessor is identical too (drives dex_swap emission).
    assertEquals(lsmByRefs, rocksByRefs, "forEachMatchByRefs must match the LSM sort-merge");
    assertEquals(2, rocksByRefs.size(), "two order candidates resolved by ref");
  }

  @Test
  void fastBackfillRowsAreByteIdenticalRocksDbVsLsm(@TempDir Path dir) throws IOException {
    // A real captured scoop fixture, folded into both real stores: pool + order creation outputs
    // are
    // reconstructed at the fixture refs (Transaction carries an explicit id, so the created matches
    // land at exactly the refs the scoop consumes), then the real scoop block is folded so the
    // store
    // derives the spends and the new pool output. The export must emit identical rows on both.
    SundaeSwapV3FixtureSupport.Case c = SundaeSwapV3FixtureSupport.nightUsdm();
    List<IngestBlock> corpus = scoopCorpus(c);
    SundaeV3FastBackfill.BlockLookup lookup = blockLookup(corpus);

    Map<String, List<String>> lsm;
    try (OffHeapIndex offHeap = foldOffHeap(dir.resolve("lsm"), corpus)) {
      lsm = runExport(dir.resolve("lsm-out"), offHeap, lookup);
    }

    Map<String, List<String>> rocks;
    try (RocksDbReadView view = foldRocksReadView(dir.resolve("rocks"), corpus)) {
      rocks = runExport(dir.resolve("rocks-out"), view, lookup);
    }

    assertEquals(
        lsm.get("dex_pool_state"),
        rocks.get("dex_pool_state"),
        "dex_pool_state rows must be byte-identical (LSM is the oracle)");
    assertEquals(
        lsm.get("dex_swap"), rocks.get("dex_swap"), "dex_swap rows must be byte-identical");

    // Non-vacuous: the fixture yields at least one pool row and one swap row on both backends.
    assertFalse(rocks.get("dex_pool_state").isEmpty(), "a pool-state row is emitted");
    assertTrue(
        rocks.get("dex_pool_state").stream().anyMatch(l -> l.contains("\"dex\":\"SUNDAESWAP_V3\"")),
        rocks.get("dex_pool_state").toString());
    assertFalse(rocks.get("dex_swap").isEmpty(), "a swap row is emitted");
    assertTrue(
        rocks.get("dex_swap").stream()
            .anyMatch(l -> l.contains("\"order_ref\":\"" + c.order().ref().txIdHex())),
        rocks.get("dex_swap").toString());
  }

  // ---- export + fold helpers -------------------------------------------------------------------

  private static Map<String, List<String>> runExport(
      Path outDir, QueryIndex index, SundaeV3FastBackfill.BlockLookup lookup) throws IOException {
    try (JsonEachRowSinks.DirectorySink sink = new JsonEachRowSinks.DirectorySink(outDir)) {
      SundaeV3FastBackfill.export(NETWORK, index, lookup, sink);
    }
    Map<String, List<String>> out = new HashMap<>();
    out.put("dex_pool_state", readLines(outDir.resolve("dex_pool_state.jsonl")));
    out.put("dex_swap", readLines(outDir.resolve("dex_swap.jsonl")));
    return out;
  }

  private static List<String> readLines(Path file) throws IOException {
    if (!Files.exists(file)) {
      return List.of();
    }
    return Files.readAllLines(file, StandardCharsets.UTF_8).stream()
        .filter(l -> !l.isBlank())
        .sorted()
        .toList();
  }

  private static OffHeapIndex foldOffHeap(Path dir, List<IngestBlock> blocks) throws IOException {
    OffHeapIndex index = new OffHeapIndex(dir, 4096, 10);
    for (IngestBlock block : blocks) {
      index.apply(block);
    }
    index.compact();
    return index;
  }

  private static RocksDbReadView foldRocksReadView(Path dir, List<IngestBlock> blocks)
      throws IOException {
    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      for (IngestBlock block : blocks) {
        rocks.apply(block);
      }
    }
    return RocksDbReadView.openReadOnly(dir);
  }

  // ---- corpus builders -------------------------------------------------------------------------

  private static IngestBlock mintBlock(
      long slot, int hash, long blockNo, int txFill, AssetId poolNft, byte[] address) {
    Transaction tx =
        Fixtures.txMint(
            txFill,
            List.of(),
            List.of(Fixtures.assetOut(address, 2_000_000L, Fixtures.oneAsset(poolNft, 1))),
            Fixtures.oneAsset(poolNft, 1));
    return new IngestBlock(Fixtures.point(slot, hash), blockNo, List.of(Fixtures.btx(tx)));
  }

  private static IngestBlock spendBlock(
      long slot, int hash, long blockNo, int txFill, OutputRef spent) {
    Transaction tx =
        Fixtures.tx(
            txFill,
            List.of(new Transaction.Input(spent.txId(), spent.index())),
            List.of(Fixtures.adaOut(Fixtures.baseAddress(0x07, 0x08), 1_000_000L)));
    return new IngestBlock(Fixtures.point(slot, hash), blockNo, List.of(Fixtures.btx(tx)));
  }

  private static IngestBlock twoOrderBlock(
      long slot, int hash, long blockNo, int txFill, byte[] orderAddr) {
    Transaction tx =
        Fixtures.tx(
            txFill,
            List.of(),
            List.of(
                Fixtures.adaOut(orderAddr, 3_000_000L), Fixtures.adaOut(orderAddr, 4_000_000L)));
    return new IngestBlock(Fixtures.point(slot, hash), blockNo, List.of(Fixtures.btx(tx)));
  }

  private static IngestBlock spendTwoBlock(
      long slot, int hash, long blockNo, int txFill, OutputRef a, OutputRef b) {
    Transaction tx =
        Fixtures.tx(
            txFill,
            List.of(
                new Transaction.Input(a.txId(), a.index()),
                new Transaction.Input(b.txId(), b.index())),
            List.of(Fixtures.adaOut(Fixtures.baseAddress(0x09, 0x0A), 6_000_000L)));
    return new IngestBlock(Fixtures.point(slot, hash), blockNo, List.of(Fixtures.btx(tx)));
  }

  private static Set<OutputRef> orderRefs(int txFill) {
    return Set.of(new OutputRef(Fixtures.txId(txFill), 0), new OutputRef(Fixtures.txId(txFill), 1));
  }

  private static byte[] orderAddress() {
    byte[] cred =
        HexFormat.of().parseHex("fa6a58bbe2d0ff05534431c8e2f0ef2cbdc1602a8456e4b13c8f3077");
    byte[] address = new byte[29];
    address[0] = 0x71; // Shelley enterprise, script payment credential
    System.arraycopy(cred, 0, address, 1, cred.length);
    return address;
  }

  // Reconstruct the pool + order creation outputs at the fixture refs, then fold the real scoop.
  private static List<IngestBlock> scoopCorpus(SundaeSwapV3FixtureSupport.Case c) {
    IngestBlock poolCreate =
        createBlock(
            10,
            0xC0,
            1,
            c.pool().ref(),
            c.pool().match().address(),
            c.pool().match().coin(),
            KalxasFixtures.toLedger(c.pool().match().assets()),
            c.pool().inlineDatum());
    IngestBlock orderCreate =
        createBlock(
            20,
            0xC1,
            2,
            c.order().ref(),
            c.order().match().address(),
            c.order().match().coin(),
            KalxasFixtures.toLedger(c.order().match().assets()),
            c.order().inlineDatum());
    return List.of(poolCreate, orderCreate, c.block());
  }

  private static IngestBlock createBlock(
      long slot,
      int hash,
      long blockNo,
      OutputRef ref,
      byte[] address,
      long coin,
      MultiAsset assets,
      byte[] inlineDatum) {
    List<Transaction.Output> outputs = new ArrayList<>();
    for (long i = 0; i < ref.index(); i++) {
      outputs.add(Fixtures.adaOut(Fixtures.baseAddress(0xEE, 0xEF), 1_000_000L));
    }
    outputs.add(
        new Transaction.Output(
            address,
            new Transaction.Value(coin, assets),
            0,
            0,
            null,
            new Transaction.Output.OutputDatum(null, inlineDatum)));
    // Transaction carries an explicit id, so the created match lands at exactly `ref`.
    Transaction tx = new Transaction(ref.txId(), List.of(), outputs, 0L);
    return new IngestBlock(Fixtures.point(slot, hash), blockNo, List.of(Fixtures.btx(tx)));
  }

  private static SundaeV3FastBackfill.BlockLookup blockLookup(List<IngestBlock> corpus) {
    Map<Long, IngestBlock> byNo = new HashMap<>();
    Map<String, Long> noByHash = new HashMap<>();
    for (IngestBlock block : corpus) {
      byNo.put(block.blockNo(), block);
      noByHash.put(HEX.formatHex(block.point().hash()), block.blockNo());
    }
    return new SundaeV3FastBackfill.BlockLookup() {
      @Override
      public Optional<IngestBlock> block(long blockNo) {
        return Optional.ofNullable(byNo.get(blockNo));
      }

      @Override
      public OptionalLong blockNo(IndexPoint point) {
        Long n = noByHash.get(HEX.formatHex(point.hash()));
        return n == null ? OptionalLong.empty() : OptionalLong.of(n);
      }
    };
  }

  // ---- match descriptor (ref + coin + assets + address + datum + spend) ------------------------

  private static String describe(Match m) {
    Map<String, BigInteger> assets = new TreeMap<>();
    m.assets()
        .quantities()
        .forEach(
            (a, v) -> assets.put(HEX.formatHex(a.policyId()) + HEX.formatHex(a.assetName()), v));
    String datum;
    if (m.datum().inline() != null) {
      datum = "inline:" + HEX.formatHex(m.datum().inline());
    } else if (m.datum().hash() != null) {
      datum = "hash:" + HEX.formatHex(m.datum().hash());
    } else {
      datum = "none";
    }
    String spend = m.spent().map(s -> HEX.formatHex(s.spendingTxId())).orElse("none");
    return new StringBuilder()
        .append(m.ref().txIdHex())
        .append('#')
        .append(m.ref().index())
        .append("|coin=")
        .append(m.coin())
        .append("|assets=")
        .append(new LinkedHashMap<>(assets))
        .append("|addr=")
        .append(HEX.formatHex(m.address()))
        .append("|datum=")
        .append(datum)
        .append("|spent=")
        .append(spend)
        .toString();
  }
}
