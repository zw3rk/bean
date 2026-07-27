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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.index.cnt.Cip26Entry;
import com.zw3rk.bean.index.cnt.Cip26Registry;
import com.zw3rk.bean.index.cnt.Cip67;
import com.zw3rk.bean.index.dex.DexTransactionContextTradeDecoders;
import com.zw3rk.bean.index.dex.WingRidersV2FixtureSupport;
import com.zw3rk.bean.index.projection.ProjectionContext;
import com.zw3rk.bean.index.projection.ProjectionRow;
import com.zw3rk.bean.index.projection.ProjectionSink;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Byte-identical cross-check (ADR-0039 §5, the synthetic ground-truth gate): both backends fold the
 * <em>same</em> chain, so the RocksDB-primary export must emit exactly the rows the LSM sort-merge
 * export emits — the LSM is the correctness oracle. This is CI-able with no 487 GB store: a small
 * synthetic corpus whose supply / first-mint / distinct-holder counts are hand-computable, injected
 * with the exact edge cases a real-chain divergence comes from (multi-address holders, spent-output
 * exclusion, burn-to-zero, CIP-25 vs CIP-26 vs CIP-68 metadata). The full-store frozen-tip diff on
 * the live {@code idx} RocksDB remains the production confirmation (out of scope for this local
 * pass).
 */
final class RocksDbVsLsmCntExportTest {

  private static final String NETWORK = "mainnet";

  private static final AssetId ALPHA = Fixtures.asset(0x0A, "ALPHA"); // CIP-25 metadata
  private static final AssetId DELTA = Fixtures.asset(0x0D, "DELTA"); // CIP-26 registry only
  private static final AssetId GAMMA = Fixtures.asset(0x0E, "GAMMA"); // two-address holder
  private static final AssetId OMEGA = Fixtures.asset(0x0F, "OMEGA"); // minted then fully burned
  private static final AssetId SPENDY = Fixtures.asset(0x11, "SPENDY"); // supply>0 but 0 holders

  // A CIP-68 user token whose reference NFT is minted with an inline datum ⇒ resolves from datum.
  private static final byte[] BEAN_POLICY = Fixtures.hash28(0xBB);
  private static final byte[] BEAN_INNER = "Bean".getBytes(StandardCharsets.UTF_8);
  private static final AssetId BEAN_REF =
      new AssetId(BEAN_POLICY, Cip67.withLabel(Cip67.LABEL_REFERENCE_NFT, BEAN_INNER));
  private static final AssetId BEAN_USER =
      new AssetId(BEAN_POLICY, Cip67.withLabel(Cip67.LABEL_NFT, BEAN_INNER));

  @Test
  void cntAssetRowsAreByteIdenticalRocksDbVsLsm(@TempDir Path dir) throws Exception {
    Cip26Registry cip26 = registry();
    List<IngestBlock> corpus = corpus();

    List<String> rocksRows;
    try (RocksDbReadView view = foldRocksReadView(dir.resolve("rocks"), corpus)) {
      assertTrue(view.holderProjectionReady(), "live fold ⇒ holder projection current");
      List<ProjectionRow> rows = new ArrayList<>();
      CntDexExportMain.writeCntRowsFromRocksDb(NETWORK, view, cip26, rows::add);
      rocksRows = sortedLines(rows);
    }

    List<String> lsmRows;
    try (OffHeapIndex offHeap = foldOffHeap(dir.resolve("lsm"), corpus)) {
      List<ProjectionRow> rows = new ArrayList<>();
      CntAssetSnapshotProjection.emitFromOffHeap(
          NETWORK, offHeap, cip26, rows::add, dir.resolve("lsm-cnt-work"));
      lsmRows = sortedLines(rows);
    }

    assertEquals(lsmRows, rocksRows, "cnt_asset rows must be byte-identical (LSM is the oracle)");

    // The corpus must actually exercise the edge cases, else identity proves nothing.
    assertTrue(
        rocksRows.stream().anyMatch(l -> policy(l, GAMMA) && l.contains("\"holder_count\":2")),
        "multi-address holder count: " + rocksRows);
    assertTrue(
        rocksRows.stream().anyMatch(l -> policy(l, SPENDY) && l.contains("\"holder_count\":0")),
        "spent-output asset has 0 holders but positive supply: " + rocksRows);
    assertFalse(
        rocksRows.stream().anyMatch(l -> policy(l, OMEGA)),
        "burned-to-zero asset is not emitted: " + rocksRows);
    assertTrue(
        rocksRows.stream().anyMatch(l -> policy(l, DELTA) && l.contains("\"ticker\":\"DLT\"")),
        "CIP-26 registry ticker present: " + rocksRows);
  }

  @Test
  void cntAssetRowsAreByteIdenticalViaCheckpoint(@TempDir Path dir) throws Exception {
    // ADR-0039 §5.2 B3 option (a): the export reads a FROZEN Checkpoint.createCheckpoint snapshot
    // (created on the live writer, opened read-only) — the tip-aligned exact-diff path. It must
    // emit the same rows as the LSM oracle at the same tip.
    Cip26Registry cip26 = registry();
    List<IngestBlock> corpus = corpus();

    List<String> rocksRows;
    try (RocksDbReadView view =
        foldRocksCheckpointView(dir.resolve("rocks"), dir.resolve("frozen"), corpus)) {
      assertTrue(view.mode() == RocksDbReadView.Mode.CHECKPOINT, "checkpoint mode");
      assertTrue(view.holderProjectionReady(), "checkpoint carries a current holder projection");
      List<ProjectionRow> rows = new ArrayList<>();
      CntDexExportMain.writeCntRowsFromRocksDb(NETWORK, view, cip26, rows::add);
      rocksRows = sortedLines(rows);
    }

    List<String> lsmRows;
    try (OffHeapIndex offHeap = foldOffHeap(dir.resolve("lsm"), corpus)) {
      List<ProjectionRow> rows = new ArrayList<>();
      CntAssetSnapshotProjection.emitFromOffHeap(
          NETWORK, offHeap, cip26, rows::add, dir.resolve("lsm-cnt-work"));
      lsmRows = sortedLines(rows);
    }

    assertEquals(
        lsmRows, rocksRows, "checkpoint-mode cnt_asset rows must be byte-identical (LSM oracle)");
  }

  @Test
  void cntAssetMetadataRowsAreByteIdenticalRocksDbVsLsm(@TempDir Path dir) throws Exception {
    Cip26Registry cip26 = registry();
    List<IngestBlock> corpus = corpus();

    // The CIP-25 spill is shared by both emit paths (as in production, built from the fold).
    List<String> rocksMeta;
    try (RocksDbReadView view = foldRocksReadView(dir.resolve("rocks"), corpus);
        OnDiskCip25Records spill = foldSpill(dir.resolve("rocks-cip25"), corpus)) {
      List<ProjectionRow> rows = new ArrayList<>();
      CntAssetMetadataSnapshotProjection.emitFromQueryIndex(
          ProjectionContext.of(NETWORK, view), spill, cip26, (ProjectionSink) rows::add);
      rocksMeta = sortedLines(rows);
    }

    List<String> lsmMeta;
    try (OffHeapIndex offHeap = foldOffHeap(dir.resolve("lsm"), corpus);
        OnDiskCip25Records spill = foldSpill(dir.resolve("lsm-cip25"), corpus)) {
      List<ProjectionRow> rows = new ArrayList<>();
      CntAssetMetadataSnapshotProjection.emitFromOffHeap(NETWORK, offHeap, spill, cip26, rows::add);
      lsmMeta = sortedLines(rows);
    }

    assertEquals(lsmMeta, rocksMeta, "cnt_asset_metadata rows must be byte-identical");

    // Cover CIP-25 (on-chain 721), CIP-26 (registry), and CIP-68 (reference-NFT datum) provenance.
    assertTrue(
        rocksMeta.stream().anyMatch(l -> policy(l, ALPHA) && l.contains("\"source\":\"cip25\"")),
        "CIP-25: " + rocksMeta);
    assertTrue(
        rocksMeta.stream().anyMatch(l -> policy(l, DELTA) && l.contains("\"source\":\"cip26\"")),
        "CIP-26: " + rocksMeta);
    assertTrue(
        rocksMeta.stream()
            .anyMatch(l -> policy(l, BEAN_USER) && l.contains("\"name_source\":\"cip68\"")),
        "CIP-68 reference resolution: " + rocksMeta);
  }

  @Test
  void dexPoolAndSwapRowsAreByteIdenticalAcrossContextIndex(@TempDir Path dir) throws Exception {
    WingRidersV2FixtureSupport.Case c = WingRidersV2FixtureSupport.adaWrt();
    // A from-genesis store already holds the pool creation; the export folds only the settled spend
    // (the scoop), so the DEX enricher must resolve the datum-hash pool from the CONTEXT index —
    // exercising the RocksDB read view's getMatch / matchesByAsset / datum against the LSM's.
    List<IngestBlock> context = List.of(c.beforeBlock(), c.afterBlock());
    List<IngestBlock> fold = List.of(c.afterBlock());

    List<String> rocksRows;
    try (RocksDbReadView view = foldRocksReadView(dir.resolve("rocks"), context)) {
      List<ProjectionRow> rows = new ArrayList<>();
      CntDexExportMain.exportDexRows(
          NETWORK,
          fold,
          view,
          DexTransactionContextTradeDecoders.none(),
          (ProjectionSink) rows::add,
          java.util.Optional.of(Dex.WINGRIDERS_V2));
      rocksRows = sortedLines(rows);
    }

    List<String> lsmRows;
    try (OffHeapIndex offHeap = foldOffHeap(dir.resolve("lsm"), context)) {
      List<ProjectionRow> rows = new ArrayList<>();
      CntDexExportMain.exportDexRows(
          NETWORK,
          fold,
          offHeap,
          DexTransactionContextTradeDecoders.none(),
          (ProjectionSink) rows::add,
          java.util.Optional.of(Dex.WINGRIDERS_V2));
      lsmRows = sortedLines(rows);
    }

    assertFalse(rocksRows.isEmpty(), "the datum-hash pool must resolve from the context index");
    assertEquals(
        lsmRows, rocksRows, "dex pool/swap rows must be byte-identical across the context");
    assertTrue(
        rocksRows.stream().anyMatch(l -> l.contains("\"dex\":\"WINGRIDERS_V2\"")), "" + rocksRows);
  }

  // ---- folding helpers -------------------------------------------------------------------------

  private static RocksDbReadView foldRocksReadView(Path dir, List<IngestBlock> blocks)
      throws java.io.IOException {
    try (RocksDbIndex rocks = RocksDbIndex.open(dir)) {
      for (IngestBlock block : blocks) {
        rocks.apply(block);
      }
    }
    return RocksDbReadView.openReadOnly(dir);
  }

  private static RocksDbReadView foldRocksCheckpointView(
      Path storeDir, Path checkpointDir, List<IngestBlock> blocks) throws java.io.IOException {
    try (RocksDbIndex rocks = RocksDbIndex.open(storeDir)) {
      for (IngestBlock block : blocks) {
        rocks.apply(block);
      }
      // Freeze the tip on the live writer handle (the node-side trigger), then open it read-only.
      rocks.checkpoint(checkpointDir);
    }
    return RocksDbReadView.openCheckpoint(checkpointDir);
  }

  private static OffHeapIndex foldOffHeap(Path dir, List<IngestBlock> blocks)
      throws java.io.IOException {
    OffHeapIndex index = new OffHeapIndex(dir, 4096, 10);
    for (IngestBlock block : blocks) {
      index.apply(block);
    }
    index.compact();
    return index;
  }

  private static OnDiskCip25Records foldSpill(Path dir, List<IngestBlock> blocks)
      throws java.io.IOException {
    OnDiskCip25Records spill = OnDiskCip25Records.create(dir);
    for (IngestBlock block : blocks) {
      spill.apply(block);
    }
    spill.seal();
    return spill;
  }

  private static Cip26Registry registry() {
    return new Cip26Registry()
        .register(
            new Cip26Entry(
                Cip26Registry.subjectOf(KalxasFixtures.asset(DELTA)),
                "Registry Delta",
                "DLT",
                4,
                "https://delta.example",
                "delta description",
                null));
  }

  // ---- corpus (hand-computable supply / holders / first-mint) ----------------------------------

  private static List<IngestBlock> corpus() {
    return List.of(
        cip25MintBlock(100, 0xA1, 1, ALPHA, 7, "Alpha", "AAA", 6),
        plainMintBlock(200, 0xA2, 2, DELTA, 9), // CIP-26-only
        gammaTwoHolderBlock(300, 0xA3, 3, GAMMA), // supply 10, holders 2
        plainMintBlock(400, 0xA4, 4, OMEGA, 5),
        burnBlock(500, 0xA5, 5, OMEGA, -5), // supply 0 ⇒ dropped
        spentAssetBlock(600, 0xA6, 6, SPENDY), // supply 1, holders 0
        cip68ReferenceBlock(700, 0xA7, 7, BEAN_REF, 0x71, "Reference Bean", "ipfs://QmRef"),
        plainMintBlock(800, 0xA8, 8, BEAN_USER, 1)); // CIP-68 user token
  }

  private static IngestBlock plainMintBlock(
      long slot, int hash, long blockNo, AssetId asset, long quantity) {
    return new IngestBlock(
        Fixtures.point(slot, hash),
        blockNo,
        List.of(
            Fixtures.btx(
                Fixtures.txMint(
                    hash,
                    List.of(),
                    List.of(
                        Fixtures.assetOut(
                            Fixtures.baseAddress(hash, hash + 1),
                            2_000_000L,
                            Fixtures.oneAsset(asset, quantity))),
                    Fixtures.oneAsset(asset, quantity)),
                Fixtures.emptyWits(),
                null,
                true)));
  }

  /** Mint 10 of {@code asset}, split 5/5 across two distinct addresses ⇒ holder count 2. */
  private static IngestBlock gammaTwoHolderBlock(long slot, int hash, long blockNo, AssetId asset) {
    Transaction tx =
        Fixtures.txMint(
            hash,
            List.of(),
            List.of(
                Fixtures.assetOut(
                    Fixtures.baseAddress(0x30, 0x31), 2_000_000L, Fixtures.oneAsset(asset, 5)),
                Fixtures.assetOut(
                    Fixtures.baseAddress(0x32, 0x33), 2_000_000L, Fixtures.oneAsset(asset, 5))),
            Fixtures.oneAsset(asset, 10));
    return new IngestBlock(Fixtures.point(slot, hash), blockNo, List.of(Fixtures.btx(tx)));
  }

  /** Mint 1 of {@code asset} then spend the only holding output ⇒ supply 1, holders 0. */
  private static IngestBlock spentAssetBlock(long slot, int hash, long blockNo, AssetId asset) {
    Transaction mint =
        Fixtures.txMint(
            hash,
            List.of(),
            List.of(
                Fixtures.assetOut(
                    Fixtures.baseAddress(hash, hash + 1), 2_000_000L, Fixtures.oneAsset(asset, 1))),
            Fixtures.oneAsset(asset, 1));
    Transaction spend =
        Fixtures.tx(hash + 0x40, List.of(new Transaction.Input(Fixtures.txId(hash), 0)), List.of());
    return new IngestBlock(
        Fixtures.point(slot, hash), blockNo, List.of(Fixtures.btx(mint), Fixtures.btx(spend)));
  }

  private static IngestBlock cip25MintBlock(
      long slot,
      int hash,
      long blockNo,
      AssetId asset,
      long quantity,
      String name,
      String ticker,
      int decimals) {
    return new IngestBlock(
        Fixtures.point(slot, hash),
        blockNo,
        List.of(
            Fixtures.btx(
                Fixtures.txMint(
                    hash,
                    List.of(),
                    List.of(
                        Fixtures.assetOut(
                            Fixtures.baseAddress(hash, hash + 1),
                            2_000_000L,
                            Fixtures.oneAsset(asset, quantity))),
                    Fixtures.oneAsset(asset, quantity)),
                Fixtures.emptyWits(),
                aux721(asset, name, ticker, decimals),
                true)));
  }

  private static IngestBlock burnBlock(
      long slot, int hash, long blockNo, AssetId asset, long quantity) {
    return new IngestBlock(
        Fixtures.point(slot, hash),
        blockNo,
        List.of(
            Fixtures.btx(
                Fixtures.txMint(hash, List.of(), List.of(), Fixtures.oneAsset(asset, quantity)))));
  }

  private static IngestBlock cip68ReferenceBlock(
      long slot, int hash, long blockNo, AssetId refNft, int txFill, String name, String image) {
    Transaction.Output out =
        new Transaction.Output(
            Fixtures.baseAddress(0x10, 0x11),
            new Transaction.Value(2_000_000L, new MultiAsset(Map.of(refNft, BigInteger.ONE))),
            0,
            0,
            null,
            new Transaction.Output.OutputDatum(null, cip68Datum(name, image)));
    Transaction tx =
        new Transaction(
            Fixtures.txId(txFill),
            List.of(),
            List.of(out),
            0L,
            0L,
            0L,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            Fixtures.oneAsset(refNft, 1));
    return new IngestBlock(
        Fixtures.point(slot, hash),
        blockNo,
        List.of(Fixtures.btx(tx, Fixtures.emptyWits(), null, true)));
  }

  private static byte[] aux721(AssetId asset, String name, String ticker, int decimals) {
    return new CborWriter()
        .writeTag(259)
        .writeMapHeader(1)
        .writeUInt(0)
        .writeMapHeader(1)
        .writeUInt(721)
        .writeMapHeader(1)
        .writeBytes(asset.policyId())
        .writeMapHeader(1)
        .writeBytes(asset.assetName())
        .writeMapHeader(3)
        .writeText("name")
        .writeText(name)
        .writeText("ticker")
        .writeText(ticker)
        .writeText("decimals")
        .writeUInt(decimals)
        .toByteArray();
  }

  private static byte[] cip68Datum(String name, String image) {
    return new CborWriter()
        .writeTag(121)
        .writeArrayHeader(3)
        .writeMapHeader(2)
        .writeBytes("name".getBytes(StandardCharsets.UTF_8))
        .writeBytes(name.getBytes(StandardCharsets.UTF_8))
        .writeBytes("image".getBytes(StandardCharsets.UTF_8))
        .writeBytes(image.getBytes(StandardCharsets.UTF_8))
        .writeUInt(1)
        .writeArrayHeader(0)
        .toByteArray();
  }

  // ---- assertion helpers -----------------------------------------------------------------------

  private static List<String> sortedLines(List<ProjectionRow> rows) {
    return rows.stream().map(ProjectionRow::jsonLine).sorted().toList();
  }

  private static boolean policy(String line, AssetId asset) {
    return line.contains(
            "\"policy_id\":\"" + java.util.HexFormat.of().formatHex(asset.policyId()) + "\"")
        && line.contains(
            "\"asset_name\":\"" + java.util.HexFormat.of().formatHex(asset.assetName()) + "\"");
  }
}
