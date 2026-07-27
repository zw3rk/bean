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
package com.zw3rk.bean.index.regression;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.AssetMetadataProjection;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.index.cnt.OffChainTokenMetadataSource;
import com.zw3rk.bean.index.http.scan.ScanAssetApi;
import com.zw3rk.bean.index.http.scan.ScanStubs;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for task #66 (cardanoscan asset {@code metadata}). The asset {@code metadata} field
 * was hard-null-stubbed ({@code ScanStubs.nul(o, "metadata")}) — CIP-25/68/26 was "a later pass".
 * On-chain CIP-25 (the mint-time label-721 snapshot, via the rollback-aware {@link
 * AssetMetadataProjection}) is now served by {@link ScanAssetApi}. This pins: (1) the reshaper
 * serves the parsed CIP-25 name/image instead of the old {@code "metadata":null}; (2) metadata for
 * an asset the tx does <em>not</em> mint is never served (the anti-spoofing guard); (3) the stub
 * registry still documents {@code asset.metadata} as a <em>partial</em> stub (on-chain served, the
 * CIP-26 off-chain registry a documented seam).
 */
final class Regression_66_AssetMetadataOnChainServe {

  private final byte[] addrB = Fixtures.baseAddress(0x03, 0x04);
  private final AssetId bean = Fixtures.asset(0x0A, "BEAN");
  private final AssetId ghost = Fixtures.asset(0x0B, "GHOST");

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

  /** A block minting 7 BEAN into addrB and carrying label-721 metadata described by {@code aux}. */
  private IngestBlock mintBlockWithAux(byte[] aux) {
    Transaction tx =
        Fixtures.txMint(
            0x10,
            List.of(),
            List.of(Fixtures.assetOut(addrB, 2_000_000L, Fixtures.oneAsset(bean, 7))),
            Fixtures.oneAsset(bean, 7));
    BlockTransaction btx = Fixtures.btx(tx, Fixtures.emptyWits(), aux, true);
    return new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of(btx));
  }

  @Test
  void cip25MetadataServedNotNullStubbed() {
    InMemoryIndex index = new InMemoryIndex();
    AssetMetadataProjection meta = new AssetMetadataProjection();
    IngestBlock block = mintBlockWithAux(aux721(bean, "BeanNFT #1", "ipfs://QmHash"));
    index.apply(block);
    meta.apply(block);

    String asset =
        new ScanAssetApi(index, meta, OffChainTokenMetadataSource.NONE)
            .asset(KalxasFixtures.asset(bean));
    // Old behavior: always "metadata":null. New: the parsed CIP-25 object.
    assertTrue(asset.contains("\"metadata\":{"), asset);
    assertTrue(asset.contains("\"name\":\"BeanNFT #1\""), asset);
    assertTrue(asset.contains("\"image\":\"ipfs://QmHash\""), asset);
  }

  @Test
  void metadataForAnUnmintedAssetIsNeverServed() {
    // The tx mints BEAN but its 721 map advertises GHOST metadata — must not be attributed to
    // GHOST.
    InMemoryIndex index = new InMemoryIndex();
    AssetMetadataProjection meta = new AssetMetadataProjection();
    IngestBlock block = mintBlockWithAux(aux721(ghost, "spoofed", "ipfs://evil"));
    index.apply(block);
    meta.apply(block);

    String asset =
        new ScanAssetApi(index, meta, OffChainTokenMetadataSource.NONE)
            .asset(KalxasFixtures.asset(ghost));
    assertTrue(asset.contains("\"metadata\":null"), asset);
  }

  @Test
  void stubRegistryStillDocumentsAssetMetadataAsPartial() {
    // The parity test asserts /_meta/stubs contains "asset.metadata"; keep it (now a partial stub).
    assertTrue(ScanStubs.registeredKeys().contains("asset.metadata"));
    String reason = ScanStubs.reason("asset.metadata");
    assertTrue(reason.contains("served"), reason); // on-chain now served
    assertTrue(reason.contains("CIP-25"), reason);
    assertTrue(reason.contains("CIP-26"), reason); // off-chain still a documented seam
  }
}
