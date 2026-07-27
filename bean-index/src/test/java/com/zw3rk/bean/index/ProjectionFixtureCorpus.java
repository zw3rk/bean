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

import static java.nio.charset.StandardCharsets.UTF_8;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.cnt.Cip26Entry;
import com.zw3rk.bean.index.cnt.Cip26Registry;
import com.zw3rk.bean.index.cnt.Cip67;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;

/** Small deterministic projection corpus; it is synthetic and does not depend on chain exports. */
final class ProjectionFixtureCorpus {

  private final InMemoryIndex index;
  private final AssetMetadataProjection assetMetadata;
  private final Cip26Registry cip26;

  private ProjectionFixtureCorpus(
      InMemoryIndex index, AssetMetadataProjection assetMetadata, Cip26Registry cip26) {
    this.index = index;
    this.assetMetadata = assetMetadata;
    this.cip26 = cip26;
  }

  static ProjectionFixtureCorpus cntPublicMetadata() {
    AssetId cip25 = Fixtures.asset(0x0A, "CIP25");
    byte[] cip68Policy = Fixtures.hash28(0x68);
    byte[] cip68Inner = "RefBean".getBytes(UTF_8);
    AssetId cip68Reference =
        new AssetId(cip68Policy, Cip67.withLabel(Cip67.LABEL_REFERENCE_NFT, cip68Inner));
    AssetId cip68User = new AssetId(cip68Policy, Cip67.withLabel(Cip67.LABEL_NFT, cip68Inner));

    InMemoryIndex index = new InMemoryIndex();
    AssetMetadataProjection assetMetadata = new AssetMetadataProjection();
    for (IngestBlock block :
        List.of(
            cip25MintBlock(cip25),
            cip68UserAndReferenceBlock(cip68User, cip68Reference),
            burnedBlock(Fixtures.asset(0x0B, "BURNED")))) {
      index.apply(block);
      assetMetadata.apply(block);
    }

    Cip26Registry cip26 =
        new Cip26Registry()
            .register(
                new Cip26Entry(
                    Cip26Registry.subjectOf(KalxasFixtures.asset(cip25)),
                    "Registry CIP-25",
                    "C25",
                    6,
                    null,
                    null,
                    null))
            .register(
                new Cip26Entry(
                    Cip26Registry.subjectOf(KalxasFixtures.asset(cip68User)),
                    "Registry CIP-68",
                    "C68",
                    0,
                    null,
                    null,
                    null));
    return new ProjectionFixtureCorpus(index, assetMetadata, cip26);
  }

  InMemoryIndex index() {
    return index;
  }

  AssetMetadataProjection assetMetadata() {
    return assetMetadata;
  }

  Cip26Registry cip26() {
    return cip26;
  }

  private static IngestBlock cip25MintBlock(AssetId asset) {
    Transaction tx =
        Fixtures.txMint(
            0x10,
            List.of(),
            List.of(
                Fixtures.assetOut(
                    Fixtures.baseAddress(0x01, 0x02), 2_000_000L, Fixtures.oneAsset(asset, 7))),
            Fixtures.oneAsset(asset, 7));
    return new IngestBlock(
        Fixtures.point(100, 0xA1),
        1,
        List.of(
            Fixtures.btx(
                tx,
                Fixtures.emptyWits(),
                aux721(asset, "On-chain CIP-25", "C25M", 6, "ipfs://cip25"),
                true)));
  }

  private static IngestBlock cip68UserAndReferenceBlock(AssetId userToken, AssetId referenceNft) {
    Transaction.Output userOut =
        Fixtures.assetOut(
            Fixtures.baseAddress(0x03, 0x04), 2_000_000L, Fixtures.oneAsset(userToken, 3));
    Transaction.Output referenceOut =
        new Transaction.Output(
            Fixtures.baseAddress(0x05, 0x06),
            new Transaction.Value(
                2_000_000L, new MultiAsset(Map.of(referenceNft, BigInteger.ONE))),
            0,
            0,
            null,
            new Transaction.Output.OutputDatum(
                null, cip68Datum("Reference CIP-68", "ipfs://cip68")));
    Transaction tx =
        Fixtures.txMint(
            0x20, List.of(), List.of(userOut, referenceOut), Fixtures.oneAsset(userToken, 3));
    return new IngestBlock(
        Fixtures.point(200, 0xA2),
        2,
        List.of(Fixtures.btx(tx, Fixtures.emptyWits(), null, true)));
  }

  private static IngestBlock burnedBlock(AssetId asset) {
    IngestBlock mint =
        new IngestBlock(
            Fixtures.point(300, 0xA3),
            3,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x30,
                        List.of(),
                        List.of(
                            Fixtures.assetOut(
                                Fixtures.baseAddress(0x07, 0x08),
                                2_000_000L,
                                Fixtures.oneAsset(asset, 5))),
                        Fixtures.oneAsset(asset, 5)))));
    Transaction burnTx =
        Fixtures.txMint(0x31, List.of(), List.of(), Fixtures.oneAsset(asset, -5));
    return new IngestBlock(
        Fixtures.point(400, 0xA4),
        4,
        List.of(mint.transactions().getFirst(), Fixtures.btx(burnTx)));
  }

  private static byte[] aux721(
      AssetId id, String name, String ticker, int decimals, String image) {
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
        .writeMapHeader(4)
        .writeText("name")
        .writeText(name)
        .writeText("ticker")
        .writeText(ticker)
        .writeText("decimals")
        .writeUInt(decimals)
        .writeText("image")
        .writeText(image)
        .toByteArray();
  }

  private static byte[] cip68Datum(String name, String image) {
    return new CborWriter()
        .writeTag(121)
        .writeArrayHeader(3)
        .writeMapHeader(2)
        .writeBytes("name".getBytes(UTF_8))
        .writeBytes(name.getBytes(UTF_8))
        .writeBytes("image".getBytes(UTF_8))
        .writeBytes(image.getBytes(UTF_8))
        .writeUInt(1)
        .writeArrayHeader(0)
        .toByteArray();
  }
}
