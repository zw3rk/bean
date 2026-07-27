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
package com.zw3rk.bean.index.http;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.AssetMetadataProjection;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.index.cnt.Cip26Registry;
import com.zw3rk.bean.index.cnt.Cip26SignedMappings;
import com.zw3rk.bean.index.cnt.Cip26TokenRegistrySource;
import com.zw3rk.bean.index.cnt.Cip67;
import com.zw3rk.bean.index.cnt.OffChainTokenMetadata;
import com.zw3rk.bean.index.cnt.OffChainTokenMetadataSource;
import com.zw3rk.bean.index.http.scan.ScanAssetApi;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The cardanoscan asset {@code metadata} field: on-chain CIP-25 (mint-time label-721 snapshot, from
 * the {@link AssetMetadataProjection}), CIP-68 (live reference-NFT datum), and the optional CIP-26
 * off-chain seam. Rollback-aware, and the field stays {@code null}-stubbed when the asset carries
 * no metadata. Synthetic ground truth — no oracle, no network (rules 4/8; CLAUDE.md synthetic
 * pattern).
 */
final class ScanAssetMetadataTest {

  private final byte[] addrB = Fixtures.baseAddress(0x03, 0x04);
  private final AssetId bean = Fixtures.asset(0x0A, "BEAN");

  /** Alonzo+ (#6.259) aux carrying a CIP-25 (label 721) v2 map for {@code id} → {name, image}. */
  private static byte[] aux721(AssetId id, String name, String image) {
    return new CborWriter()
        .writeTag(259)
        .writeMapHeader(1)
        .writeUInt(0)
        .writeMapHeader(1)
        .writeUInt(721)
        .writeMapHeader(1)
        .writeBytes(id.policyId())
        .writeMapHeader(1)
        .writeBytes(id.assetName())
        .writeMapHeader(2)
        .writeText("name")
        .writeText(name)
        .writeText("image")
        .writeText(image)
        .toByteArray();
  }

  /** CIP-68 reference-NFT inline datum {@code #6.121([{name,image}, version, extra])}. */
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

  /** One block minting 7 BEAN into addrB, carrying the CIP-25 label-721 metadata for BEAN. */
  private IngestBlock beanMintBlock(
      long slot, int hashFill, int txFill, String name, String image) {
    Transaction tx =
        Fixtures.txMint(
            txFill,
            List.of(),
            List.of(Fixtures.assetOut(addrB, 2_000_000L, Fixtures.oneAsset(bean, 7))),
            Fixtures.oneAsset(bean, 7));
    BlockTransaction btx = Fixtures.btx(tx, Fixtures.emptyWits(), aux721(bean, name, image), true);
    return new IngestBlock(Fixtures.point(slot, hashFill), 1, List.of(btx));
  }

  // ---- CIP-25 (on-chain, mint-time snapshot) ---------------------------------------------------

  @Test
  void servesCip25MetadataOfAMintedAsset() {
    InMemoryIndex index = new InMemoryIndex();
    AssetMetadataProjection meta = new AssetMetadataProjection();
    IngestBlock block = beanMintBlock(100, 0xA1, 0x10, "BeanNFT #1", "ipfs://QmHash");
    index.apply(block);
    meta.apply(block);

    String asset =
        new ScanAssetApi(index, meta, OffChainTokenMetadataSource.NONE)
            .asset(KalxasFixtures.asset(bean));
    assertTrue(asset.contains("\"metadata\":{"), asset); // no longer null-stubbed
    assertTrue(asset.contains("\"name\":\"BeanNFT #1\""), asset);
    assertTrue(asset.contains("\"image\":\"ipfs://QmHash\""), asset);
    assertTrue(asset.contains("\"source\":\"cip25\""), asset);
  }

  @Test
  void metadataIsRollbackAware() {
    InMemoryIndex index = new InMemoryIndex();
    AssetMetadataProjection meta = new AssetMetadataProjection();
    // A settled empty block, then the mint block — so both can roll back to the settled point.
    IndexPoint settled = Fixtures.point(50, 0xA0);
    index.apply(new IngestBlock(settled, 0, List.of()));
    meta.apply(new IngestBlock(settled, 0, List.of()));
    IngestBlock mint = beanMintBlock(100, 0xA1, 0x10, "BeanNFT #1", "ipfs://QmHash");
    index.apply(mint);
    meta.apply(mint);
    assertTrue(
        new ScanAssetApi(index, meta, OffChainTokenMetadataSource.NONE)
            .asset(KalxasFixtures.asset(bean))
            .contains("\"name\":\"BeanNFT #1\""));

    // Roll back the mint: the metadata is gone, the field falls back to its null stub.
    index.rollbackTo(settled);
    meta.rollbackTo(settled);
    String after =
        new ScanAssetApi(index, meta, OffChainTokenMetadataSource.NONE)
            .asset(KalxasFixtures.asset(bean));
    assertTrue(after.contains("\"metadata\":null"), after);
  }

  // ---- CIP-68 (live reference-NFT datum) -------------------------------------------------------

  @Test
  void servesCip68MetadataViaReferenceNftDatum() {
    byte[] policy = Fixtures.hash28(0xAA);
    byte[] inner = "Bean".getBytes(StandardCharsets.UTF_8);
    AssetId refNft = new AssetId(policy, Cip67.withLabel(Cip67.LABEL_REFERENCE_NFT, inner));
    AssetId userToken = new AssetId(policy, Cip67.withLabel(Cip67.LABEL_NFT, inner));

    // A UTxO (at a script address) holds the reference NFT with the CIP-68 inline datum.
    Transaction.Output out =
        new Transaction.Output(
            Fixtures.baseAddress(0x10, 0x11),
            new Transaction.Value(2_000_000L, new MultiAsset(Map.of(refNft, BigInteger.ONE))),
            0,
            0,
            null,
            new Transaction.Output.OutputDatum(null, cip68Datum("Bean #1", "ipfs://QmRef")));
    Transaction tx = new Transaction(Fixtures.txId(0x21), List.of(), List.of(out), 0L);
    BlockTransaction btx = Fixtures.btx(tx, Fixtures.emptyWits(), null, true);

    InMemoryIndex index = new InMemoryIndex();
    index.apply(new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of(btx)));

    // Query the user token — the metadata resolves live via its reference NFT (no projection
    // needed).
    String asset =
        new ScanAssetApi(index, null, OffChainTokenMetadataSource.NONE)
            .asset(KalxasFixtures.asset(userToken));
    assertTrue(asset.contains("\"name\":\"Bean #1\""), asset);
    assertTrue(asset.contains("\"image\":\"ipfs://QmRef\""), asset);
    assertTrue(asset.contains("\"source\":\"cip68\""), asset);
  }

  // ---- CIP-26 off-chain seam -------------------------------------------------------------------

  @Test
  void offChainSourceLayersTickerDecimalsAndLogo() {
    InMemoryIndex index = new InMemoryIndex();
    AssetMetadataProjection meta = new AssetMetadataProjection();
    IngestBlock block = beanMintBlock(100, 0xA1, 0x10, "Bean", "ipfs://QmHash");
    index.apply(block);
    meta.apply(block);

    // A pluggable CIP-26 registry mirror: supplies ticker/decimals/logo the on-chain metadata
    // lacks.
    OffChainTokenMetadataSource registry =
        asset ->
            asset.equals(bean)
                ? Optional.of(
                    new OffChainTokenMetadata(
                        "Bean Token", "BEAN", null, 6, "https://bean.io", "iVBORw0"))
                : Optional.empty();

    String asset =
        new ScanAssetApi(index, meta, registry).asset(KalxasFixtures.asset(bean));
    assertTrue(asset.contains("\"name\":\"Bean\""), asset); // on-chain name wins over off-chain
    assertTrue(asset.contains("\"ticker\":\"BEAN\""), asset); // off-chain fills ticker
    assertTrue(asset.contains("\"decimals\":6"), asset); // off-chain fills decimals (a number)
    assertTrue(asset.contains("\"logo\":\"iVBORw0\""), asset); // off-chain logo
    assertTrue(asset.contains("\"source\":\"cip25+cip26\""), asset);
  }

  @Test
  void wiredCip26RegistrySourceSurfacesVerifiedOffChainFields(@TempDir Path mirror)
      throws IOException {
    InMemoryIndex index = new InMemoryIndex();
    AssetMetadataProjection meta = new AssetMetadataProjection();
    IngestBlock block = beanMintBlock(100, 0xA1, 0x10, "Bean", "ipfs://QmHash");
    index.apply(block);
    meta.apply(block);

    // A REAL signature-verifying CIP-26 mirror-dir source (task #79), not a test lambda: it
    // supplies
    // the off-chain ticker/decimals/logo the on-chain metadata lacks, and only because the
    // mapping's
    // signatures verify over the ported canonicalization.
    byte[] sk = Cip26SignedMappings.seed(0x5C);
    String subject = Cip26Registry.subjectOf(KalxasFixtures.asset(bean));
    String json =
        Cip26SignedMappings.mapping(
            subject,
            sk,
            Cip26SignedMappings.text("ticker", "BEAN", 0),
            Cip26SignedMappings.decimals(6, 0),
            Cip26SignedMappings.logo(new byte[] {(byte) 0x89, 'P', 'N', 'G'}, 0));
    Files.createDirectories(mirror.resolve("mappings"));
    Files.writeString(mirror.resolve("mappings").resolve(subject + ".json"), json);

    String asset =
        new ScanAssetApi(index, meta, Cip26TokenRegistrySource.forMirrorDir(mirror))
            .asset(KalxasFixtures.asset(bean));
    assertTrue(asset.contains("\"name\":\"Bean\""), asset); // on-chain name wins over off-chain
    assertTrue(asset.contains("\"ticker\":\"BEAN\""), asset); // off-chain fills ticker
    assertTrue(asset.contains("\"decimals\":6"), asset); // off-chain fills decimals
    assertTrue(asset.contains("\"source\":\"cip25+cip26\""), asset);
  }

  // ---- negative / stub parity ------------------------------------------------------------------

  @Test
  void assetWithoutMetadataStaysNullStubbed() {
    // Mint BEAN but carry NO auxiliary data → no CIP-25, no CIP-68, no off-chain → null metadata.
    Transaction tx =
        Fixtures.txMint(
            0x10,
            List.of(),
            List.of(Fixtures.assetOut(addrB, 2_000_000L, Fixtures.oneAsset(bean, 7))),
            Fixtures.oneAsset(bean, 7));
    InMemoryIndex index = new InMemoryIndex();
    AssetMetadataProjection meta = new AssetMetadataProjection();
    IngestBlock block = new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of(Fixtures.btx(tx)));
    index.apply(block);
    meta.apply(block);

    String asset =
        new ScanAssetApi(index, meta, OffChainTokenMetadataSource.NONE)
            .asset(KalxasFixtures.asset(bean));
    assertTrue(asset.contains("\"metadata\":null"), asset);
  }

  @Test
  void defaultConstructorServesNullMetadata() {
    // The legacy single-arg constructor (no projection / off-chain) — the field stays null.
    InMemoryIndex index = new InMemoryIndex();
    IngestBlock block = beanMintBlock(100, 0xA1, 0x10, "Bean", "ipfs://x");
    index.apply(block);
    assertTrue(
        new ScanAssetApi(index)
            .asset(KalxasFixtures.asset(bean))
            .contains("\"metadata\":null"));
  }
}
