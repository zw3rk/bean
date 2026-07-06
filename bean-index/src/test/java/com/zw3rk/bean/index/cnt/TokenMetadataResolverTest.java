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
package com.zw3rk.bean.index.cnt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.AssetMetadataProjection;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Source/provenance policy for merged Cardano token metadata. */
final class TokenMetadataResolverTest {

  private final byte[] addr = Fixtures.baseAddress(0x03, 0x04);
  private final AssetId bean = Fixtures.asset(0x0A, "BEAN");

  @Test
  void cip25WinsOverCip26ForOverlappingFields() {
    InMemoryIndex index = new InMemoryIndex();
    AssetMetadataProjection cip25 = new AssetMetadataProjection();
    IngestBlock block = beanMintBlock("On-chain Bean", "CHAIN", 8, "ipfs://QmChain");
    index.apply(block);
    cip25.apply(block);

    TokenMetadata md =
        new TokenMetadataResolver(
                index,
                cip25,
                asset ->
                    asset.equals(bean)
                        ? java.util.Optional.of(
                            new OffChainTokenMetadata(
                                "Registry Bean",
                                "REG",
                                "registry description",
                                6,
                                "https://bean.example",
                                "iVBORw0"))
                        : java.util.Optional.empty())
            .resolve(bean)
            .orElseThrow();

    assertEquals("On-chain Bean", md.name());
    assertEquals("cip25", md.nameSource());
    assertEquals("CHAIN", md.ticker());
    assertEquals("cip25", md.tickerSource());
    assertEquals(BigInteger.valueOf(8), md.decimals());
    assertEquals("cip25", md.decimalsSource());
    assertEquals("iVBORw0", md.logo());
    assertEquals("cip26", md.logoSource());
    assertEquals("cip25+cip26", md.source());
  }

  @Test
  void cip26OnlyMetadataCarriesCip26Provenance() {
    TokenMetadata md =
        new TokenMetadataResolver(
                new InMemoryIndex(),
                null,
                asset ->
                    asset.equals(bean)
                        ? java.util.Optional.of(
                            new OffChainTokenMetadata(
                                "Registry Bean",
                                "BEAN",
                                "registry description",
                                6,
                                "https://bean.example",
                                "iVBORw0"))
                        : java.util.Optional.empty())
            .resolve(bean)
            .orElseThrow();

    assertEquals("Registry Bean", md.name());
    assertEquals("cip26", md.nameSource());
    assertEquals(BigInteger.valueOf(6), md.decimals());
    assertEquals("cip26", md.decimalsSource());
    assertEquals("iVBORw0", md.logo());
    assertEquals("cip26", md.logoSource());
    assertEquals("cip26", md.source());
  }

  @Test
  void cip68DoesNotClaimDecimalsUntilAParserExists() {
    byte[] policy = Fixtures.hash28(0xAA);
    byte[] inner = "Bean".getBytes(StandardCharsets.UTF_8);
    AssetId refNft = new AssetId(policy, Cip67.withLabel(Cip67.LABEL_REFERENCE_NFT, inner));
    AssetId userToken = new AssetId(policy, Cip67.withLabel(Cip67.LABEL_NFT, inner));

    Transaction.Output out =
        new Transaction.Output(
            Fixtures.baseAddress(0x10, 0x11),
            new Transaction.Value(2_000_000L, new MultiAsset(Map.of(refNft, BigInteger.ONE))),
            0,
            0,
            null,
            new Transaction.Output.OutputDatum(null, cip68Datum("Bean #1", "ipfs://QmRef")));
    Transaction tx = new Transaction(Fixtures.txId(0x21), List.of(), List.of(out), 0L);
    InMemoryIndex index = new InMemoryIndex();
    index.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1), 1, List.of(Fixtures.btx(tx, Fixtures.emptyWits(), null, true))));

    TokenMetadata md =
        new TokenMetadataResolver(index, null, OffChainTokenMetadataSource.NONE)
            .resolve(userToken)
            .orElseThrow();

    assertEquals("Bean #1", md.name());
    assertEquals("cip68", md.nameSource());
    assertEquals("ipfs://QmRef", md.image());
    assertEquals("cip68", md.imageSource());
    assertNull(md.decimals());
    assertEquals("", md.decimalsSource());
    assertTrue(md.propertiesSource().contains("cip68"));
    assertEquals("cip68", md.source());
  }

  private IngestBlock beanMintBlock(String name, String ticker, int decimals, String image) {
    Transaction tx =
        Fixtures.txMint(
            0x10,
            List.of(),
            List.of(Fixtures.assetOut(addr, 2_000_000L, Fixtures.oneAsset(bean, 7))),
            Fixtures.oneAsset(bean, 7));
    BlockTransaction btx =
        Fixtures.btx(tx, Fixtures.emptyWits(), aux721(bean, name, ticker, decimals, image), true);
    return new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of(btx));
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
        .writeBytes("name".getBytes(StandardCharsets.UTF_8))
        .writeBytes(name.getBytes(StandardCharsets.UTF_8))
        .writeBytes("image".getBytes(StandardCharsets.UTF_8))
        .writeBytes(image.getBytes(StandardCharsets.UTF_8))
        .writeUInt(1)
        .writeArrayHeader(0)
        .toByteArray();
  }
}
