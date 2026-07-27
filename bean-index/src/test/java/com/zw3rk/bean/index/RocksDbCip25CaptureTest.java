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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.AssetMetadataProjection.Cip25Record;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The {@code ASSET_CIP25} column family (#96, Phase 1): the RocksDB index captures a minted asset's
 * label-721 CIP-25 metadata on the ingest path (byte-identically to the export's {@link
 * AssetMetadataProjection#forEachMintedCip25} oracle) and serves it through {@link RocksDbReadView}
 * as a {@link Cip25RecordSource}. Positive, negative, latest-mint-wins, settled-backfill, and
 * reopen-fidelity coverage (rules 4/8).
 */
final class RocksDbCip25CaptureTest {

  private static final byte[] ADDR = Fixtures.baseAddress(0x01, 0x02);
  private static final AssetId BEAN = Fixtures.asset(0x0A, "BEAN");
  private static final AssetId GHOST = Fixtures.asset(0x0B, "GHOST");

  private static BlockTransaction mintTx(int fill, MultiAsset mint, byte[] aux) {
    Transaction tx =
        Fixtures.txMint(fill, List.of(), List.of(Fixtures.assetOut(ADDR, 2_000_000L, mint)), mint);
    return Fixtures.btx(tx, Fixtures.emptyWits(), aux, true);
  }

  private static IngestBlock block(long slot, int hashFill, long blockNo, BlockTransaction... txs) {
    return new IngestBlock(Fixtures.point(slot, hashFill), blockNo, List.of(txs));
  }

  // ---- positive --------------------------------------------------------------------------------

  @Test
  void applyCapturesCip25MetadataServedByTheReadView(@TempDir Path dir) throws IOException {
    Path store = dir.resolve("store");
    BlockTransaction mint =
        mintTx(0x10, Fixtures.oneAsset(BEAN, 1), Fixtures.aux721(BEAN, "Bean #1", "ipfs://Q"));
    try (RocksDbIndex rocks = RocksDbIndex.open(store)) {
      rocks.apply(block(100, 0xA1, 7, mint));
    }

    try (RocksDbReadView view = RocksDbReadView.openReadOnly(store)) {
      assertTrue(
          view.cip25ProjectionReady(), "a live-applied store has a current CIP-25 projection");
      Cip25Record record = view.cip25Record(KalxasFixtures.asset(BEAN)).orElseThrow();
      assertEquals("Bean #1", record.metadata().name());
      assertEquals("ipfs://Q", record.metadata().image());
      assertEquals(100L, record.slotNo());
      assertEquals(7L, record.blockNo());
      assertArrayEquals(mint.tx().txId(), record.txId());
      assertTrue(
          view.cip25Record(KalxasFixtures.asset(GHOST)).isEmpty(),
          "an asset never minted has no metadata");
    }
  }

  @Test
  void capturedRecordEqualsTheForEachMintedCip25Oracle(@TempDir Path dir) throws IOException {
    Path store = dir.resolve("store");
    Map<String, Object> props =
        Map.of(
            "name",
            "Rich",
            "image",
            "ipfs://img",
            "mediaType",
            "image/png",
            "description",
            "a rich bean",
            "ticker",
            "RICH",
            "decimals",
            BigInteger.valueOf(6),
            "url",
            "https://rich.io");
    byte[] aux = Fixtures.aux721(BEAN, props, false);
    IngestBlock b = block(100, 0xA1, 3, mintTx(0x10, Fixtures.oneAsset(BEAN, 1), aux));

    // Oracle: the on-heap projection folding the same block via forEachMintedCip25.
    AssetMetadataProjection oracle = new AssetMetadataProjection();
    oracle.apply(b);

    try (RocksDbIndex rocks = RocksDbIndex.open(store)) {
      rocks.apply(b);
    }
    try (RocksDbReadView view = RocksDbReadView.openReadOnly(store)) {
      Cip25Record fromCf = view.cip25Record(KalxasFixtures.asset(BEAN)).orElseThrow();
      Cip25Record fromOracle = oracle.cip25Record(KalxasFixtures.asset(BEAN)).orElseThrow();
      assertEquals(fromOracle.metadata().name(), fromCf.metadata().name());
      assertEquals(fromOracle.metadata().image(), fromCf.metadata().image());
      assertEquals(fromOracle.metadata().mediaType(), fromCf.metadata().mediaType());
      assertEquals(fromOracle.metadata().description(), fromCf.metadata().description());
      assertEquals(
          fromOracle.metadata().properties().get("ticker"),
          fromCf.metadata().properties().get("ticker"));
      assertEquals(
          fromOracle.metadata().properties().get("decimals"),
          fromCf.metadata().properties().get("decimals"));
      assertEquals(
          fromOracle.metadata().properties().get("url"), fromCf.metadata().properties().get("url"));
    }
  }

  @Test
  void latestPositiveMintWinsAcrossBlocks(@TempDir Path dir) throws IOException {
    Path store = dir.resolve("store");
    try (RocksDbIndex rocks = RocksDbIndex.open(store)) {
      rocks.apply(
          block(
              100,
              0xA1,
              1,
              mintTx(
                  0x10, Fixtures.oneAsset(BEAN, 1), Fixtures.aux721(BEAN, "old", "ipfs://old"))));
      rocks.apply(
          block(
              200,
              0xA2,
              2,
              mintTx(
                  0x11, Fixtures.oneAsset(BEAN, 1), Fixtures.aux721(BEAN, "new", "ipfs://new"))));
    }
    try (RocksDbReadView view = RocksDbReadView.openReadOnly(store)) {
      assertEquals(
          "new",
          view.cip25Record(KalxasFixtures.asset(BEAN)).orElseThrow().metadata().name());
    }
  }

  @Test
  void settledBackfillCapturesCip25AndReportsReady(@TempDir Path dir) throws IOException {
    Path store = dir.resolve("store");
    try (RocksDbIndex rocks = RocksDbIndex.open(store)) {
      rocks.applySettled(
          block(
              100,
              0xA1,
              1,
              mintTx(0x10, Fixtures.oneAsset(BEAN, 1), Fixtures.aux721(BEAN, "Bean", "ipfs://b"))));
      rocks.finishSettledBackfill();
    }
    try (RocksDbReadView view = RocksDbReadView.openReadOnly(store)) {
      assertTrue(view.cip25ProjectionReady(), "settled-backfilled store is CIP-25 ready");
      assertEquals(
          "Bean",
          view.cip25Record(KalxasFixtures.asset(BEAN)).orElseThrow().metadata().name());
    }
  }

  // ---- negative --------------------------------------------------------------------------------

  @Test
  void aBurnNeverWritesMetadata(@TempDir Path dir) throws IOException {
    Path store = dir.resolve("store");
    MultiAsset burn = new MultiAsset(Map.of(BEAN, BigInteger.valueOf(-1)));
    try (RocksDbIndex rocks = RocksDbIndex.open(store)) {
      rocks.apply(block(100, 0xA1, 1, mintTx(0x10, burn, Fixtures.aux721(BEAN, "no", "ipfs://x"))));
    }
    try (RocksDbReadView view = RocksDbReadView.openReadOnly(store)) {
      assertTrue(
          view.cip25Record(KalxasFixtures.asset(BEAN)).isEmpty(),
          "a burn (negative qty) never updates metadata");
    }
  }

  @Test
  void metadataForAnUnmintedAssetIsNotRecorded(@TempDir Path dir) throws IOException {
    Path store = dir.resolve("store");
    // The tx mints BEAN but the 721 map advertises metadata for GHOST (a policy it does not mint).
    try (RocksDbIndex rocks = RocksDbIndex.open(store)) {
      rocks.apply(
          block(
              100,
              0xA1,
              1,
              mintTx(
                  0x10, Fixtures.oneAsset(BEAN, 1), Fixtures.aux721(GHOST, "spoof", "ipfs://e"))));
    }
    try (RocksDbReadView view = RocksDbReadView.openReadOnly(store)) {
      assertTrue(
          view.cip25Record(KalxasFixtures.asset(GHOST)).isEmpty(),
          "no metadata injected for an un-minted asset");
      assertTrue(
          view.cip25Record(KalxasFixtures.asset(BEAN)).isEmpty(),
          "the minted asset carried no 721 entry");
    }
  }

  @Test
  void txWithoutAuxOrMalformedAuxWritesNothing(@TempDir Path dir) throws IOException {
    Path store = dir.resolve("store");
    try (RocksDbIndex rocks = RocksDbIndex.open(store)) {
      // no aux
      rocks.apply(block(100, 0xA1, 1, mintTx(0x10, Fixtures.oneAsset(BEAN, 1), null)));
      // malformed aux (truncated CBOR) must not crash and must record nothing
      rocks.apply(
          block(200, 0xA2, 2, mintTx(0x11, Fixtures.oneAsset(BEAN, 1), new byte[] {(byte) 0x9f})));
    }
    try (RocksDbReadView view = RocksDbReadView.openReadOnly(store)) {
      assertTrue(
          view.cip25Record(KalxasFixtures.asset(BEAN)).isEmpty(),
          "no aux / malformed aux writes no metadata");
    }
  }

  // ---- reopen fidelity -------------------------------------------------------------------------

  @Test
  void reopenPreservesTheCip25CfAndReadyMarker(@TempDir Path dir) throws IOException {
    Path store = dir.resolve("store");
    try (RocksDbIndex rocks = RocksDbIndex.open(store)) {
      rocks.applySettled(
          block(
              100,
              0xA1,
              1,
              mintTx(0x10, Fixtures.oneAsset(BEAN, 1), Fixtures.aux721(BEAN, "Bean", "ipfs://b"))));
      rocks.finishSettledBackfill();
    }
    // Reopen the writer (exercises the schema-6 open path), then read.
    try (RocksDbIndex reopened = RocksDbIndex.open(store)) {
      assertEquals(Fixtures.point(100, 0xA1), reopened.tip().orElseThrow());
    }
    try (RocksDbReadView view = RocksDbReadView.openReadOnly(store)) {
      assertTrue(view.cip25ProjectionReady(), "reopened store stays CIP-25 ready");
      assertEquals(
          "Bean",
          view.cip25Record(KalxasFixtures.asset(BEAN)).orElseThrow().metadata().name());
    }
  }
}
