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
package com.zw3rk.bean.index.dex;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.dex.pending.MinswapV2PoolPair;
import com.zw3rk.bean.dex.pending.MinswapV2PoolPairContext;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** QueryIndex-backed Minswap V2 LP-asset resolver for pending-order context. */
final class MinswapV2QueryIndexPoolPairResolverTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] DATUM = new byte[] {(byte) 0xd8, 0x79, (byte) 0x80};
  private static final byte[] TOKEN_POLICY =
      HEX.parseHex("01010101010101010101010101010101010101010101010101010101");
  private static final byte[] TOKEN_NAME = HEX.parseHex("544f4b454e");
  private static final AssetId TOKEN = new AssetId(TOKEN_POLICY, TOKEN_NAME);
  private static final AssetId LP = lp("01020304");

  @Test
  void resolvesCurrentUnambiguousPoolFromLiveIndex() {
    InMemoryIndex index = new InMemoryIndex();
    index.apply(block(100, 0xA1, 0x10, poolOutput(LP, true)));

    MinswapV2PoolPairContext context = new MinswapV2QueryIndexPoolPairResolver(index).resolve(LP);

    assertEquals(MinswapV2PoolPairContext.Status.CURRENT_UNAMBIGUOUS, context.status());
    MinswapV2PoolPair pair = context.poolPair().orElseThrow();
    assertEquals(HEX.formatHex(LP.assetName()), pair.poolId());
    assertEquals(LP, pair.lpAsset());
    assertTrue(pair.assetA().isEmpty(), "ADA is the sorted A side");
    assertEquals(TOKEN, pair.assetB().orElseThrow());
  }

  @Test
  void currentPairsReturnsOnlyCurrentUnambiguousPools() {
    AssetId other = lp("05060708");
    AssetId ambiguous = lp("0a0b0c0d");
    InMemoryIndex index = new InMemoryIndex();
    index.apply(
        block(
            100,
            0xA1,
            0x10,
            poolOutput(other, true),
            poolOutput(LP, true),
            poolOutput(ambiguous, true),
            poolOutput(ambiguous, true, minswapV2PoolAddress((byte) 0x09))));

    List<String> poolIds =
        new MinswapV2QueryIndexPoolPairResolver(index)
            .currentPairs().stream().map(MinswapV2PoolPair::poolId).toList();

    assertEquals(List.of("01020304", "05060708"), poolIds);
  }

  @Test
  void returnsMissingForUnknownOrNonMinswapLpAssets() {
    InMemoryIndex index = new InMemoryIndex();
    MinswapV2QueryIndexPoolPairResolver resolver = new MinswapV2QueryIndexPoolPairResolver(index);

    assertEquals(MinswapV2PoolPairContext.Status.MISSING, resolver.resolve(LP).status());
    assertEquals(
        MinswapV2PoolPairContext.Status.MISSING,
        resolver.resolve(new AssetId(Fixtures.hash28(0x44), LP.assetName())).status());
    assertEquals(
        MinswapV2PoolPairContext.Status.MISSING,
        resolver.resolve(new AssetId(MinswapV2.AUTHEN_POLICY, MinswapV2.MSP)).status());
  }

  @Test
  void returnsStaleWhenOnlyIndexedPoolCandidateIsSpent() {
    InMemoryIndex index = new InMemoryIndex();
    index.apply(block(100, 0xA1, 0x10, poolOutput(LP, true)));
    index.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(Fixtures.btx(Fixtures.tx(0x20, List.of(Fixtures.input(0x10, 0)), List.of())))));

    MinswapV2PoolPairContext context = new MinswapV2QueryIndexPoolPairResolver(index).resolve(LP);

    assertEquals(MinswapV2PoolPairContext.Status.STALE, context.status());
    assertEquals(LP, context.poolPair().orElseThrow().lpAsset());
  }

  @Test
  void returnsAmbiguousWhenMultipleCurrentPoolCandidatesCarryTheLpAsset() {
    InMemoryIndex index = new InMemoryIndex();
    index.apply(
        block(
            100,
            0xA1,
            0x10,
            poolOutput(LP, true),
            poolOutput(LP, true, minswapV2PoolAddress((byte) 0x09))));

    assertEquals(
        MinswapV2PoolPairContext.Status.AMBIGUOUS,
        new MinswapV2QueryIndexPoolPairResolver(index).resolve(LP).status());
  }

  @Test
  void returnsMissingForLpAssetOnlyAtWrongPoolCredential() {
    InMemoryIndex index = new InMemoryIndex();
    index.apply(block(100, 0xA1, 0x10, poolOutput(LP, true, Fixtures.baseAddress(0x09, 0x09))));

    MinswapV2QueryIndexPoolPairResolver resolver = new MinswapV2QueryIndexPoolPairResolver(index);

    assertEquals(MinswapV2PoolPairContext.Status.MISSING, resolver.resolve(LP).status());
    assertTrue(resolver.currentPairs().isEmpty());
  }

  @Test
  void wrongPoolCredentialDoesNotMakeValidPoolAmbiguous() {
    InMemoryIndex index = new InMemoryIndex();
    index.apply(
        block(
            100,
            0xA1,
            0x10,
            poolOutput(LP, true),
            poolOutput(LP, true, Fixtures.baseAddress(0x09, 0x09))));

    MinswapV2PoolPairContext context = new MinswapV2QueryIndexPoolPairResolver(index).resolve(LP);

    assertEquals(MinswapV2PoolPairContext.Status.CURRENT_UNAMBIGUOUS, context.status());
    assertEquals(LP, context.poolPair().orElseThrow().lpAsset());
  }

  @Test
  void returnsHashOnlyWhenCurrentPoolDatumHashIsUnresolved() {
    InMemoryIndex index = new InMemoryIndex();
    index.apply(block(100, 0xA1, 0x10, poolOutput(LP, false)));

    assertEquals(
        MinswapV2PoolPairContext.Status.HASH_ONLY,
        new MinswapV2QueryIndexPoolPairResolver(index).resolve(LP).status());
  }

  private static IngestBlock block(
      long slot, int blockHashFill, int txIdFill, Transaction.Output... outputs) {
    return new IngestBlock(
        Fixtures.point(slot, blockHashFill),
        slot / 100,
        List.of(Fixtures.btx(Fixtures.tx(txIdFill, List.of(), List.of(outputs)))));
  }

  private static Transaction.Output poolOutput(AssetId lp, boolean inlineDatum) {
    return poolOutput(lp, inlineDatum, minswapV2PoolAddress());
  }

  private static Transaction.Output poolOutput(AssetId lp, boolean inlineDatum, byte[] address) {
    return new Transaction.Output(
        address,
        new Transaction.Value(
            2_000_000L,
            KalxasFixtures.toLedger(
                new MultiAsset(
                    Map.of(
                        new AssetId(MinswapV2.AUTHEN_POLICY, MinswapV2.MSP),
                        BigInteger.ONE,
                        lp,
                        BigInteger.valueOf(500),
                        TOKEN,
                        BigInteger.valueOf(200))))),
        0,
        0,
        null,
        inlineDatum
            ? new Transaction.Output.OutputDatum(null, DATUM)
            : new Transaction.Output.OutputDatum(Fixtures.hash32(0x55), null));
  }

  private static AssetId lp(String assetNameHex) {
    return new AssetId(MinswapV2.AUTHEN_POLICY, HEX.parseHex(assetNameHex));
  }

  private static byte[] minswapV2PoolAddress() {
    return minswapV2PoolAddress((byte) 0x07);
  }

  private static byte[] minswapV2PoolAddress(byte stakeFill) {
    byte[] credential = HEX.parseHex(MinswapV2.POOL_CRED_HEX);
    byte[] address = new byte[57];
    address[0] = 0x31;
    System.arraycopy(credential, 0, address, 1, credential.length);
    Arrays.fill(address, 29, address.length, stakeFill);
    return address;
  }
}
