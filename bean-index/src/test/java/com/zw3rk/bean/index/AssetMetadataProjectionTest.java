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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.cnt.Cip25Metadata;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The per-asset on-chain CIP-25 metadata index: folding a minting tx's label-721 metadata indexes
 * it by assetId; only assets the tx actually mints (positive quantity) are recorded (latest-mint-
 * wins + anti-spoofing); a burn or an un-minted asset contributes nothing; rollback removes a
 * rolled-back block's metadata (ADR-0011; rules 4/8).
 */
final class AssetMetadataProjectionTest {

  private final AssetId bean = Fixtures.asset(0x0A, "BEAN");
  private final AssetId ghost = Fixtures.asset(0x0B, "GHOST");

  /** Alonzo+ (#6.259) aux carrying a CIP-25 (label 721) v2 map for {@code id} → {name, image}. */
  private static byte[] aux721(AssetId id, String name, String image) {
    return new CborWriter()
        .writeTag(259)
        .writeMapHeader(1)
        .writeUInt(0) // key 0 => transaction metadata
        .writeMapHeader(1)
        .writeUInt(721) // CIP-25 label
        .writeMapHeader(1)
        .writeBytes(id.policyId()) // v2: policy key is a byte string
        .writeMapHeader(1)
        .writeBytes(id.assetName()) // v2: asset-name key is a byte string
        .writeMapHeader(2)
        .writeText("name")
        .writeText(name)
        .writeText("image")
        .writeText(image)
        .toByteArray();
  }

  /** A block-transaction that mints {@code mint} and carries {@code aux}. */
  private static BlockTransaction mintTx(int txFill, MultiAsset mint, byte[] aux) {
    Transaction tx = Fixtures.txMint(txFill, List.of(), List.of(), mint);
    return Fixtures.btx(tx, Fixtures.emptyWits(), aux, true);
  }

  // ---- positive --------------------------------------------------------------------------------

  @Test
  void indexesCip25MetadataOfAMintedAsset() {
    AssetMetadataProjection meta = new AssetMetadataProjection();
    meta.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                mintTx(0x10, Fixtures.oneAsset(bean, 1), aux721(bean, "Bean #1", "ipfs://Q")))));

    assertEquals(1, meta.size());
    Cip25Metadata md = meta.cip25(KalxasFixtures.asset(bean)).orElseThrow();
    assertEquals("Bean #1", md.name());
    assertEquals("ipfs://Q", md.image());
    assertTrue(
        meta.cip25(KalxasFixtures.asset(ghost)).isEmpty(), "an asset never minted has no metadata");
  }

  @Test
  void indexedCip25MetadataCarriesMintProvenance() {
    AssetMetadataProjection meta = new AssetMetadataProjection();
    BlockTransaction btx =
        mintTx(0x10, Fixtures.oneAsset(bean, 1), aux721(bean, "Bean #1", "ipfs://Q"));
    meta.apply(new IngestBlock(Fixtures.point(100, 0xA1), 7, List.of(btx)));

    AssetMetadataProjection.Cip25Record record =
        meta.cip25Record(KalxasFixtures.asset(bean)).orElseThrow();
    assertEquals("Bean #1", record.metadata().name());
    assertEquals(100L, record.slotNo());
    assertEquals(7L, record.blockNo());
    assertArrayEquals(btx.tx().txId(), record.txId());
  }

  @Test
  void phaseTwoInvalidTransactionRetainsPriorDeclaredMintMetadataSemantics() {
    AssetMetadataProjection meta = new AssetMetadataProjection();
    Transaction tx = Fixtures.txMint(0x10, List.of(), List.of(), Fixtures.oneAsset(bean, 1));
    BlockTransaction invalid =
        Fixtures.btx(tx, Fixtures.emptyWits(), aux721(bean, "declared", "ipfs://declared"), false);

    meta.apply(new IngestBlock(Fixtures.point(100, 0xA1), 7, List.of(invalid)));

    assertEquals(
        "declared",
        meta.cip25(KalxasFixtures.asset(bean)).orElseThrow().name(),
        "the ownership migration must not change the historical declared-body fold");
  }

  @Test
  void latestPositiveMintWins() {
    AssetMetadataProjection meta = new AssetMetadataProjection();
    meta.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(mintTx(0x10, Fixtures.oneAsset(bean, 1), aux721(bean, "old", "ipfs://old")))));
    meta.apply(
        new IngestBlock(
            Fixtures.point(200, 0xA2),
            2,
            List.of(mintTx(0x11, Fixtures.oneAsset(bean, 1), aux721(bean, "new", "ipfs://new")))));

    assertEquals(
        "new", meta.cip25(KalxasFixtures.asset(bean)).orElseThrow().name(), "the latest mint wins");
  }

  // ---- negative --------------------------------------------------------------------------------

  @Test
  void metadataForAnUnmintedAssetIsNotRecorded() {
    // The tx mints BEAN but its 721 map advertises metadata for GHOST (a policy it does not mint).
    AssetMetadataProjection meta = new AssetMetadataProjection();
    meta.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                mintTx(0x10, Fixtures.oneAsset(bean, 1), aux721(ghost, "spoof", "ipfs://evil")))));

    assertTrue(
        meta.cip25(KalxasFixtures.asset(ghost)).isEmpty(),
        "no metadata injected for an un-minted asset");
    assertEquals(0, meta.size());
  }

  @Test
  void aBurnDoesNotUpdateMetadata() {
    AssetMetadataProjection meta = new AssetMetadataProjection();
    // A burn: negative mint quantity, still carrying a 721 map → must not record.
    MultiAsset burn = new MultiAsset(Map.of(bean, BigInteger.valueOf(-1)));
    meta.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(mintTx(0x10, burn, aux721(bean, "should-not-stick", "ipfs://x")))));

    assertTrue(
        meta.cip25(KalxasFixtures.asset(bean)).isEmpty(),
        "a burn (negative quantity) never updates metadata");
  }

  @Test
  void txWithoutAuxContributesNothing() {
    AssetMetadataProjection meta = new AssetMetadataProjection();
    meta.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1), 1, List.of(mintTx(0x10, Fixtures.oneAsset(bean, 1), null))));
    assertEquals(0, meta.size());
    assertTrue(meta.cip25(KalxasFixtures.asset(bean)).isEmpty());
  }

  // ---- rollback --------------------------------------------------------------------------------

  @Test
  void rollbackRemovesTheRolledBackBlocksMetadata() {
    AssetMetadataProjection meta = new AssetMetadataProjection();
    IndexPoint p1 = Fixtures.point(100, 0xA1);
    meta.apply(
        new IngestBlock(
            p1,
            1,
            List.of(mintTx(0x10, Fixtures.oneAsset(bean, 1), aux721(bean, "v1", "ipfs://1")))));
    meta.apply(
        new IngestBlock(
            Fixtures.point(200, 0xA2),
            2,
            List.of(mintTx(0x11, Fixtures.oneAsset(bean, 1), aux721(bean, "v2", "ipfs://2")))));
    assertEquals("v2", meta.cip25(KalxasFixtures.asset(bean)).orElseThrow().name());

    // Roll back the second block: the earlier mint's metadata must be restored (inverse-op
    // journal).
    meta.rollbackTo(p1);
    assertEquals(
        "v1",
        meta.cip25(KalxasFixtures.asset(bean)).orElseThrow().name(),
        "prior metadata restored on rollback");
    assertEquals(p1, meta.tip().orElseThrow());

    meta.rollbackToOrigin();
    assertEquals(0, meta.size());
    assertTrue(meta.cip25(KalxasFixtures.asset(bean)).isEmpty());
    assertTrue(meta.tip().isEmpty());
  }

  @Test
  void rolledBackMintRemovesAFreshMetadata() {
    AssetMetadataProjection meta = new AssetMetadataProjection();
    IndexPoint p1 = Fixtures.point(100, 0xA1);
    meta.apply(new IngestBlock(p1, 1, List.of())); // an empty settled block to roll back to
    meta.apply(
        new IngestBlock(
            Fixtures.point(200, 0xA2),
            2,
            List.of(mintTx(0x11, Fixtures.oneAsset(bean, 1), aux721(bean, "Bean", "ipfs://b")))));
    assertTrue(meta.cip25(KalxasFixtures.asset(bean)).isPresent());

    meta.rollbackTo(p1);
    assertTrue(
        meta.cip25(KalxasFixtures.asset(bean)).isEmpty(), "a rolled-back mint's metadata is gone");
  }

  @Test
  void rejectsNonMonotonicApply() {
    AssetMetadataProjection meta = new AssetMetadataProjection();
    IndexPoint p = Fixtures.point(100, 0xA1);
    meta.apply(
        new IngestBlock(
            p,
            1,
            List.of(mintTx(0x10, Fixtures.oneAsset(bean, 1), aux721(bean, "x", "ipfs://x")))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            meta.apply(
                new IngestBlock(
                    p,
                    1,
                    List.of(
                        mintTx(
                            0x11, Fixtures.oneAsset(ghost, 1), aux721(ghost, "y", "ipfs://y"))))));
    assertFalse(meta.cip25(KalxasFixtures.asset(ghost)).isPresent());
  }
}
