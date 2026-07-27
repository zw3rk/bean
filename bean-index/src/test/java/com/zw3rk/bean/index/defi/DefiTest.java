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
package com.zw3rk.bean.index.defi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.OutputRef;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Tier-3 DeFi/NFT adapters: constant-product DEX pricing + NFT floor price (rules 4/8). */
final class DefiTest {

  private static final HexFormat HEX = HexFormat.of();

  @Test
  void constantProductPoolPricing() {
    AssetId token = KalxasFixtures.asset(0x0A, "TKN");
    byte[] poolAddr = Fixtures.baseAddress(0x0F, 0x0F);
    Match pool =
        Match.created(
            new OutputRef(Fixtures.txId(0x10), 0),
            0,
            poolAddr,
            1_000_000_000L,
            KalxasFixtures.oneAsset(token, 500_000),
            Match.DatumRef.NONE,
            null,
            Fixtures.point(100, 0xA1));

    AdapterRegistry registry =
        new AdapterRegistry()
            .register(
                new ConstantProductAdapter(
                    "test-dex", Set.of(HEX.formatHex(poolAddr)), token, 2_000_000L));

    DexPool dp = registry.price(pool).orElseThrow();
    assertEquals(BigInteger.valueOf(998_000_000L), dp.adaReserve(), "ada padding subtracted");
    assertEquals(BigInteger.valueOf(500_000L), dp.tokenReserve());
    assertEquals(1996.0, dp.priceLovelacePerToken(), 1e-6);

    // A UTxO holding the token but at a different address is not this protocol's pool.
    Match notPool =
        Match.created(
            new OutputRef(Fixtures.txId(0x11), 0),
            0,
            Fixtures.baseAddress(0x01, 0x02),
            5_000_000L,
            KalxasFixtures.oneAsset(token, 10),
            Match.DatumRef.NONE,
            null,
            Fixtures.point(100, 0xA1));
    assertTrue(registry.price(notPool).isEmpty());
  }

  @Test
  void nftFloorAcrossASale() {
    byte[] policy = Fixtures.hash28(0x0B);
    byte[] market = Fixtures.baseAddress(0x07, 0x07);
    Set<String> markets = Set.of(HEX.formatHex(market));
    NftMarketplace.ListingDecoder decoder = NftMarketplace.firstIntDatumDecoder();

    AssetId nft1 = new AssetId(policy, "Bean1".getBytes(StandardCharsets.UTF_8));
    AssetId nft2 = new AssetId(policy, "Bean2".getBytes(StandardCharsets.UTF_8));
    Transaction list =
        new Transaction(
            Fixtures.txId(0x20),
            List.of(),
            List.of(listing(market, nft1, 10_000_000L), listing(market, nft2, 7_000_000L)),
            0L);
    InMemoryIndex idx = new InMemoryIndex();
    idx.apply(new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of(blockTx(list))));

    assertEquals(
        7_000_000L, NftMarketplace.floor(idx, policy, markets, decoder).orElseThrow(), "min ask");

    // Sell the cheaper listing (tx20#1) — the floor rises to the remaining ask.
    Transaction sale =
        new Transaction(
            Fixtures.txId(0x21),
            List.of(new Transaction.Input(Fixtures.txId(0x20), 1)),
            List.of(Fixtures.adaOut(Fixtures.baseAddress(0x01, 0x02), 6_000_000L)),
            0L);
    idx.apply(new IngestBlock(Fixtures.point(200, 0xB2), 2, List.of(blockTx(sale))));

    assertEquals(10_000_000L, NftMarketplace.floor(idx, policy, markets, decoder).orElseThrow());
    assertTrue(
        NftMarketplace.floor(idx, Fixtures.hash28(0xEE), markets, decoder).isEmpty(),
        "no listings");
  }

  private static Transaction.Output listing(byte[] market, AssetId nft, long askLovelace) {
    byte[] datum =
        new CborWriter().writeTag(121).writeArrayHeader(1).writeUInt(askLovelace).toByteArray();
    return new Transaction.Output(
        market,
        new Transaction.Value(
            2_000_000L, KalxasFixtures.toLedger(new MultiAsset(Map.of(nft, BigInteger.ONE)))),
        0,
        0,
        null,
        new Transaction.Output.OutputDatum(null, datum));
  }

  private static BlockTransaction blockTx(Transaction tx) {
    return new BlockTransaction(tx, tx.txId(), new WitnessSet(List.of()), new byte[0], null, true);
  }
}
