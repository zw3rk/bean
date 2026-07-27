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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.crypto.Blake2b;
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
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Real mainnet datum fixtures (epoch 638) for the Tier-3 adapters — captured from live UTxOs via
 * Koios and cross-confirmed against a mainnet cardano-node (same lovelace + datum hash). These
 * guard against the shapes synthetic datums miss: SundaeSwap pools carry the pool NFT <em>and</em>
 * the token in value, and jpg.store V3 asks reference the datum by hash (not inline).
 */
final class MainnetFixturesTest {

  private static final HexFormat HEX = HexFormat.of();

  // ---- Minswap V2 — live ADA/HOOMIE pool, reserves in the inline datum --------------------------

  @Test
  void minswapV2AdaHoomiePool() {
    byte[] datum =
        HEX.parseHex(
            "d8799fd8799fd87a9f581c1eae96baf29e27682ea3f815aba361a0c6059d45e4bfbe95bbd2f44affffd8799f4040ffd8799f581c3ba01d03fcac024ba27134c55d3b6b35c136cc2f38be7318f234220046484f4f4d4945ff1b0000000396f4b9431a943dbe9b1b00000016dd18fa14181e181ed8799f190682ffd87980ff");
    AssetId mspNft =
        new AssetId(
            HEX.parseHex(MinswapV2Adapter.MAINNET_AUTH_POLICY), MinswapV2Adapter.AUTH_ASSET_NAME);
    AssetId hoomie =
        new AssetId(
            HEX.parseHex("3ba01d03fcac024ba27134c55d3b6b35c136cc2f38be7318f2342200"),
            HEX.parseHex("484f4f4d4945"));

    Match pool =
        Match.created(
            new OutputRef(Fixtures.txId(0x0E), 1),
            0,
            scriptAddress(HEX.parseHex(MinswapV2Adapter.MAINNET_POOL_SCRIPT_HASH)),
            2_513_598_156L,
            new MultiAsset(
                Map.of(mspNft, BigInteger.ONE, hoomie, BigInteger.valueOf(98_317_483_818L))),
            Match.DatumRef.ofInline(new byte[32], datum),
            null,
            Fixtures.point(190_352_204, 0xA1));

    DexPool dp = MinswapV2Adapter.mainnet().decode(pool).orElseThrow();
    assertEquals(BigInteger.valueOf(2_487_074_459L), dp.adaReserve(), "reserveA (datum field 4)");
    assertEquals(
        BigInteger.valueOf(98_198_682_132L), dp.tokenReserve(), "reserveB (datum field 5)");
    assertEquals(hoomie, dp.token());
  }

  // ---- SundaeSwap V3 — live ADA/ChairmanMeow pool, value carries the pool NFT + the token
  // --------

  @Test
  void sundaeSwapV3AdaChairmanMeowPool() {
    byte[] datum =
        HEX.parseHex(
            "d8799f581c865c2402b4b4fa28357c91ce0bd0ef409b49cb7a312be852675cf2d59f9f4040ff9f581ceda69ce0f80d0f2ff78892b07fe648ec5bf5375afc1ed545278cb1504c43686169726d616e4d656f77ffff1a0557dec2181e181ed87a80001a0a9a7a40ff");
    byte[] poolScript = HEX.parseHex(SundaeSwapV3Adapter.REPO_POOL_SCRIPT_HASH);
    // Pool NFT: policy == pool script hash (CIP-67 label-222 prefix) — must be excluded from the
    // token.
    AssetId poolNft =
        new AssetId(
            poolScript,
            HEX.parseHex("000de140865c2402b4b4fa28357c91ce0bd0ef409b49cb7a312be852675cf2d5"));
    AssetId chairmanMeow =
        new AssetId(
            HEX.parseHex("eda69ce0f80d0f2ff78892b07fe648ec5bf5375afc1ed545278cb150"),
            HEX.parseHex("43686169726d616e4d656f77"));

    Match pool =
        Match.created(
            new OutputRef(Fixtures.txId(0x29), 0),
            0,
            scriptAddress(poolScript),
            738_123_299L,
            new MultiAsset(
                Map.of(poolNft, BigInteger.ONE, chairmanMeow, BigInteger.valueOf(14_597_756L))),
            Match.DatumRef.ofInline(new byte[32], datum),
            null,
            Fixtures.point(190_352_204, 0xB2));

    DexPool dp = SundaeSwapV3Adapter.mainnet().decode(pool).orElseThrow();
    // adaReserve = coin (738123299) − protocolFees (datum field 7 = 177896000).
    assertEquals(BigInteger.valueOf(560_227_299L), dp.adaReserve(), "coin minus protocol fees");
    assertEquals(
        BigInteger.valueOf(14_597_756L), dp.tokenReserve(), "token from value, pool NFT excluded");
    assertEquals(chairmanMeow, dp.token());
  }

  // ---- jpg.store V3 — live ask listing, datum referenced by HASH (not inline)
  // --------------------

  @Test
  void jpgStoreV3FloorFromHashDatum() {
    byte[] datum =
        HEX.parseHex(
            "d8799f9fd8799fd8799fd8799f581c37d0e62ac04b71dfefd5b00c5c049168c082882d433d9e0e94b5576affd8799fd8799fd8799f581c8f9c26c8231f2a69fe66db4b4ab1cf856c6a5855c49b6c9570c56019ffffffff1a000f4240ffd8799fd8799fd8799f581cd8907f189cf1e8eab8e626bf52508d5e2d4f9f99aa7488f4a94cd8d4ffd8799fd8799fd8799f581c278948a291fda385958d0f5b186cf1c851222fdb171298362d273c66ffffffff1a00a7d8c0ffff581cd8907f189cf1e8eab8e626bf52508d5e2d4f9f99aa7488f4a94cd8d4ff");
    // The datum is byte-identical to the one jpg hashed on-chain.
    byte[] datumHash = Blake2b.hash256(datum);
    assertArrayEquals(
        HEX.parseHex("50e9875474a2b533b3a02e7631d4799d3fc164d5fc53456818a977b7ed6f84cd"),
        datumHash,
        "datum CBOR matches the on-chain datum hash");

    byte[] askCred = HEX.parseHex(NftMarketplace.JPGSTORE_V3_ASK_SCRIPT_HASH);
    byte[] policy = HEX.parseHex("684272bb723070545b52a9fc732f138c3bcb23cd06103d812527912c");
    AssetId nft =
        new AssetId(
            policy, HEX.parseHex("4f6e6559656172416e6e697665727361727954726f6f706572303930"));

    // Listing output: NFT at the ask credential, datum by HASH; the datum bytes ride in the
    // witness.
    Transaction listing =
        new Transaction(
            Fixtures.txId(0xD8),
            List.of(),
            List.of(
                new Transaction.Output(
                    scriptAddress(askCred),
                    new Transaction.Value(
                        1_392_130L,
                        KalxasFixtures.toLedger(
                            new MultiAsset(Map.of(nft, BigInteger.ONE)))),
                    0,
                    0,
                    null,
                    new Transaction.Output.OutputDatum(datumHash, null))),
            0L);
    WitnessSet wits =
        new WitnessSet(
            List.of(), List.of(), List.of(), List.of(), List.of(), List.of(datum), List.of());

    InMemoryIndex idx = new InMemoryIndex();
    idx.apply(
        new IngestBlock(
            Fixtures.point(190_352_204, 0xC3),
            1,
            List.of(new BlockTransaction(listing, listing.txId(), wits, new byte[0], null, true))));

    long floor =
        NftMarketplace.floorByPaymentCredential(
                idx,
                policy,
                Set.of(NftMarketplace.JPGSTORE_V3_ASK_SCRIPT_HASH),
                NftMarketplace.jpgStoreV3Decoder(idx))
            .orElseThrow();
    // payouts_sum = 1_000_000 + 11_000_000 = 12_000_000; floor = sum + sum*50/49/50 = 12_244_897.
    assertEquals(12_244_897L, floor, "payouts sum + implicit ~2% marketplace fee");
  }

  /** A base address (type 3, mainnet) whose payment credential is {@code cred28}. */
  private static byte[] scriptAddress(byte[] cred28) {
    byte[] a = new byte[1 + 28 + 28];
    a[0] = 0x31; // script payment + script stake, mainnet
    System.arraycopy(cred28, 0, a, 1, 28);
    Arrays.fill(a, 29, 57, (byte) 0x07);
    return a;
  }
}
