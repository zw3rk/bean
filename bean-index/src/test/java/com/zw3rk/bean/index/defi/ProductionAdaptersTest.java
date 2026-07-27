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
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Production DEX (#40) + NFT-marketplace (#41) adapters against their verified datum schemas. */
final class ProductionAdaptersTest {

  private static final HexFormat HEX = HexFormat.of();

  // ---- Minswap V2: reserves carried in the inline datum --------------------

  @Test
  void minswapV2DecodesDatumReserves() {
    byte[] poolCred = HEX.parseHex(MinswapV2Adapter.MAINNET_POOL_SCRIPT_HASH);
    AssetId authNft =
        new AssetId(
            HEX.parseHex(MinswapV2Adapter.MAINNET_AUTH_POLICY), MinswapV2Adapter.AUTH_ASSET_NAME);
    byte[] tokenPolicy = Fixtures.hash28(0x0A);
    byte[] tokenName = "TKN".getBytes(StandardCharsets.UTF_8);
    AssetId token = new AssetId(tokenPolicy, tokenName);

    long adaReserve = 1_500_000_000L;
    long tokenReserve = 750_000_000L;
    byte[] datum = minswapDatum(tokenPolicy, tokenName, adaReserve, tokenReserve);

    // Pool UTxO: at the pool payment-script credential, holding the auth NFT (value reserves
    // ignored).
    Match pool =
        Match.created(
            new OutputRef(Fixtures.txId(0x30), 0),
            0,
            scriptAddress(poolCred, 0x11),
            adaReserve, // coin is NOT used by Minswap (reserves come from the datum)
            new MultiAsset(
                Map.of(authNft, BigInteger.ONE, token, BigInteger.valueOf(tokenReserve))),
            Match.DatumRef.ofInline(new byte[32], datum),
            null,
            Fixtures.point(100, 0xA1));

    AdapterRegistry registry = new AdapterRegistry().register(MinswapV2Adapter.mainnet());
    DexPool dp = registry.price(pool).orElseThrow();
    assertEquals("minswap-v2", dp.protocol());
    assertEquals(BigInteger.valueOf(adaReserve), dp.adaReserve(), "reserveA from datum field 4");
    assertEquals(
        BigInteger.valueOf(tokenReserve), dp.tokenReserve(), "reserveB from datum field 5");
    assertEquals(token, dp.token());
    assertEquals(2.0, dp.priceLovelacePerToken(), 1e-9);

    // Same datum but no auth NFT in the value → not a genuine pool.
    Match spoof =
        Match.created(
            new OutputRef(Fixtures.txId(0x31), 0),
            0,
            scriptAddress(poolCred, 0x11),
            adaReserve,
            new MultiAsset(Map.of(token, BigInteger.valueOf(tokenReserve))),
            Match.DatumRef.ofInline(new byte[32], datum),
            null,
            Fixtures.point(100, 0xA1));
    assertTrue(registry.price(spoof).isEmpty(), "missing MSP auth NFT");
  }

  // ---- SundaeSwap V3: reserves in value, protocol fees in datum -------------

  @Test
  void sundaeSwapV3SubtractsProtocolFeesFromAda() {
    byte[] poolCred = HEX.parseHex(SundaeSwapV3Adapter.REPO_POOL_SCRIPT_HASH);
    AssetId token = new AssetId(Fixtures.hash28(0x0C), "SUNDAE".getBytes(StandardCharsets.UTF_8));
    long coin = 1_000_000_000L;
    long protocolFees = 30_000_000L;
    long tokenReserve = 400_000_000L;
    byte[] datum = sundaeDatum(protocolFees);

    Match pool =
        Match.created(
            new OutputRef(Fixtures.txId(0x40), 0),
            0,
            scriptAddress(poolCred, 0x22),
            coin,
            new MultiAsset(Map.of(token, BigInteger.valueOf(tokenReserve))),
            Match.DatumRef.ofInline(new byte[32], datum),
            null,
            Fixtures.point(100, 0xA1));

    DexPool dp =
        new AdapterRegistry().register(SundaeSwapV3Adapter.mainnet()).price(pool).orElseThrow();
    assertEquals("sundaeswap-v3", dp.protocol());
    assertEquals(
        BigInteger.valueOf(coin - protocolFees), dp.adaReserve(), "coin minus protocol fees");
    assertEquals(BigInteger.valueOf(tokenReserve), dp.tokenReserve());
    assertEquals(token, dp.token());
  }

  // ---- jpg.store V3: payouts sum + implicit ~2% marketplace fee -------------

  @Test
  void jpgStoreV3FloorIncludesMarketplaceFee() {
    byte[] askCred = HEX.parseHex(NftMarketplace.JPGSTORE_V3_ASK_SCRIPT_HASH);
    byte[] policy = Fixtures.hash28(0x0B);
    AssetId nft1 = new AssetId(policy, "Bean1".getBytes(StandardCharsets.UTF_8));
    AssetId nft2 = new AssetId(policy, "Bean2".getBytes(StandardCharsets.UTF_8));

    // payouts_sum = 49 ADA → fee = 49e6 * 50/49/50 = 1 ADA → total ask = 50 ADA.
    Transaction list =
        new Transaction(
            Fixtures.txId(0x50),
            List.of(),
            List.of(
                jpgListing(askCred, nft1, 49_000_000L),
                jpgListing(askCred, nft2, 98_000_000L)), // → 100 ADA total
            0L);
    InMemoryIndex idx = new InMemoryIndex();
    idx.apply(new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of(blockTx(list))));

    Set<String> creds = Set.of(NftMarketplace.JPGSTORE_V3_ASK_SCRIPT_HASH);
    NftMarketplace.ListingDecoder decoder = NftMarketplace.jpgStoreV3Decoder();
    assertEquals(
        50_000_000L,
        NftMarketplace.floorByPaymentCredential(idx, policy, creds, decoder).orElseThrow(),
        "floor = cheaper listing's payouts_sum + implicit fee");

    // Sell the cheaper listing → floor rises to the dearer listing (98e6 + 2e6 fee = 100 ADA).
    Transaction sale =
        new Transaction(
            Fixtures.txId(0x51),
            List.of(new Transaction.Input(Fixtures.txId(0x50), 0)),
            List.of(Fixtures.adaOut(Fixtures.baseAddress(0x01, 0x02), 50_000_000L)),
            0L);
    idx.apply(new IngestBlock(Fixtures.point(200, 0xB2), 2, List.of(blockTx(sale))));
    assertEquals(
        100_000_000L,
        NftMarketplace.floorByPaymentCredential(idx, policy, creds, decoder).orElseThrow());
  }

  // ---- datum + fixture builders --------------------------------------------

  /** Minswap V2 pool datum: {@code Constr(0, [stakeCred, ADA, token, lp, resA, resB, ...])}. */
  private static byte[] minswapDatum(byte[] tokenPolicy, byte[] tokenName, long resA, long resB) {
    CborWriter w = new CborWriter().writeTag(121).writeArrayHeader(10);
    w.writeTag(121)
        .writeArrayHeader(1)
        .writeTag(121)
        .writeArrayHeader(1)
        .writeBytes(Fixtures.hash28(1)); // 0 stake cred
    writeAsset(w, new byte[0], new byte[0]); // 1 assetA = ADA
    writeAsset(w, tokenPolicy, tokenName); // 2 assetB = token
    w.writeUInt(1_000_000L); // 3 total liquidity
    w.writeUInt(resA); // 4 reserveA
    w.writeUInt(resB); // 5 reserveB
    w.writeUInt(30); // 6 base fee A
    w.writeUInt(30); // 7 base fee B
    w.writeTag(122).writeArrayHeader(0); // 8 fee-sharing None
    w.writeTag(121).writeArrayHeader(0); // 9 allow-dynamic-fee false
    return w.toByteArray();
  }

  /**
   * SundaeSwap V3 pool datum: {@code Constr(0, [id, assets, lp, bid, ask, feeMgr, open,
   * protoFees])}.
   */
  private static byte[] sundaeDatum(long protocolFees) {
    CborWriter w = new CborWriter().writeTag(121).writeArrayHeader(8);
    w.writeBytes(Fixtures.hash28(2)); // 0 identifier
    w.writeTag(121).writeArrayHeader(0); // 1 assets (not decoded here)
    w.writeUInt(1000); // 2 circulating lp
    w.writeUInt(30); // 3 bid fee per 10k
    w.writeUInt(30); // 4 ask fee per 10k
    w.writeTag(122).writeArrayHeader(0); // 5 fee manager None
    w.writeUInt(0); // 6 market open
    w.writeUInt(protocolFees); // 7 protocol fees
    return w.toByteArray();
  }

  /** A jpg.store V3 listing output: NFT at the ask credential, inline ask datum with one payout. */
  private static Transaction.Output jpgListing(byte[] askCred, AssetId nft, long payoutLovelace) {
    CborWriter w = new CborWriter().writeTag(121).writeArrayHeader(2); // Datum(payouts, owner)
    w.writeArrayHeader(1); // payouts list (one payout)
    w.writeTag(121).writeArrayHeader(2); // Payout(address, lovelace)
    w.writeBytes(new byte[] {1, 2, 3}); // address (any Data — not read)
    w.writeUInt(payoutLovelace);
    w.writeBytes(Fixtures.hash28(3)); // owner vkh
    byte[] datum = w.toByteArray();
    return new Transaction.Output(
        scriptAddress(askCred, 0x33),
        new Transaction.Value(
            2_000_000L,
            KalxasFixtures.toLedger(new MultiAsset(Map.of(nft, BigInteger.ONE)))),
        0,
        0,
        null,
        new Transaction.Output.OutputDatum(null, datum));
  }

  private static void writeAsset(CborWriter w, byte[] policy, byte[] name) {
    w.writeTag(121).writeArrayHeader(2).writeBytes(policy).writeBytes(name);
  }

  /** A base address (type 3, mainnet) whose payment credential is {@code cred28}. */
  private static byte[] scriptAddress(byte[] cred28, int stakeSeed) {
    byte[] a = new byte[1 + 28 + 28];
    a[0] = 0x31; // header: type 3 (script payment + script stake), network 1
    System.arraycopy(cred28, 0, a, 1, 28);
    Arrays.fill(a, 29, 57, (byte) stakeSeed);
    return a;
  }

  private static BlockTransaction blockTx(Transaction tx) {
    return new BlockTransaction(tx, tx.txId(), new WitnessSet(List.of()), new byte[0], null, true);
  }
}
