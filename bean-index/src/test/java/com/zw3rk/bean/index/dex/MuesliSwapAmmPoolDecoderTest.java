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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** MuesliSwap AMM pool decoding from live fixture seeds. */
final class MuesliSwapAmmPoolDecoderTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final MuesliSwapAmm DEF = new MuesliSwapAmm();
  private static final PoolFixture POOL =
      loadPool("/dex/muesliswap/amm/pool-muesliswaptestpool-6cba.properties");
  private static final BatchOrderFixture BATCH_ORDER =
      loadBatchOrder("/dex/muesliswap/amm/batch-order-a6cf.properties");

  @Test
  void livePoolDatumDecodesPoolIdFeeAndReserves() {
    PoolState p = decode(POOL);

    assertEquals(Dex.MUESLISWAP_AMM, p.dex());
    assertEquals(POOL.poolNftNameHex(), p.poolId());
    assertTrue(p.isAdaA(), "datum side A is ADA");
    assertEquals(BigInteger.valueOf(POOL.coin()), p.reserveA());
    assertEquals(Optional.of(POOL.poolToken()), p.assetB());
    assertEquals(POOL.poolTokenQuantity(), p.reserveB());
    assertEquals(30, p.feeNumerator());
    assertEquals(10_000, p.feeDenominator());
    assertFalse(p.hasDirectionalFees());
  }

  @Test
  void localDecoderIdentifiesPoolButMainnetRegistryDoesNotExposeMuesliCoverage() {
    assertEquals(POOL.poolNftNameHex(), DEF.poolIdOf(POOL.value()).orElseThrow());
    assertTrue(DexRegistry.mainnet().poolDexOf(POOL.value()).isEmpty());
    assertTrue(DexRegistry.mainnet().defs().stream().noneMatch(d -> d.dex() == Dex.MUESLISWAP_AMM));
  }

  @Test
  void localRegistryCanEmitPoolRowButMainnetRegistryStaysSilent() {
    IngestBlock block = blockWithPoolOutput();

    assertTrue(new DexCntEnricher(DexRegistry.mainnet()).enrich(block).pools().isEmpty());

    DexCntEnricher.BlockDexRows rows =
        new DexCntEnricher(new DexRegistry(List.of(DEF))).enrich(block);
    assertEquals(1, rows.pools().size());
    assertEquals(Dex.MUESLISWAP_AMM, rows.pools().getFirst().dex());
    assertTrue(
        DexCntEnricher.poolStateRow("mainnet", rows.pools().getFirst())
            .contains("\"dex\":\"MUESLISWAP_AMM\""));
  }

  @Test
  void missingDuplicateNonOnePoolNftFactoryOrDatumRejects() {
    Map<AssetId, BigInteger> noPoolNft = new LinkedHashMap<>(POOL.value().quantities());
    noPoolNft.remove(POOL.poolNft());
    Map<AssetId, BigInteger> nonOnePoolNft = new LinkedHashMap<>(POOL.value().quantities());
    nonOnePoolNft.put(POOL.poolNft(), BigInteger.TWO);
    Map<AssetId, BigInteger> duplicatePoolNft = new LinkedHashMap<>(POOL.value().quantities());
    duplicatePoolNft.put(
        asset("909133088303c49f3a30f1cc8ed553a73857a29779f6c6561cd8093f", "aa"), BigInteger.ONE);
    Map<AssetId, BigInteger> noFactory = new LinkedHashMap<>(POOL.value().quantities());
    noFactory.remove(POOL.factory());

    assertTrue(DEF.poolIdOf(new MultiAsset(noPoolNft)).isEmpty());
    assertTrue(DEF.poolIdOf(new MultiAsset(nonOnePoolNft)).isEmpty());
    assertTrue(DEF.poolIdOf(new MultiAsset(duplicatePoolNft)).isEmpty());
    assertTrue(
        DEF.decodePool(
                new MultiAsset(noFactory),
                POOL.coin(),
                POOL.inlineDatum(),
                poolAddress(),
                1,
                POOL.blockNo(),
                POOL.txId())
            .isEmpty());
    assertTrue(
        DEF.decodePool(
                POOL.value(), POOL.coin(), null, poolAddress(), 1, POOL.blockNo(), POOL.txId())
            .isEmpty());
  }

  @Test
  void batchOrderFixtureDoesNotDecodeAsPool() {
    assertTrue(DEF.poolIdOf(BATCH_ORDER.value()).isEmpty());
    assertTrue(
        DEF.decodePool(
                BATCH_ORDER.value(),
                BATCH_ORDER.coin(),
                BATCH_ORDER.inlineDatum(),
                batchOrderAddress(),
                1,
                BATCH_ORDER.blockNo(),
                BATCH_ORDER.txId())
            .isEmpty());
  }

  @Test
  void malformedDatumWrongAddressAndAssetMismatchReject() {
    byte[] wrongPoolCredential = HEX.parseHex(MuesliSwapAmm.POOL_CRED_HEX);
    wrongPoolCredential[0] ^= 1;
    MultiAsset extra =
        new MultiAsset(
            withExtra(
                POOL.value(),
                asset("11111111111111111111111111111111111111111111111111111111", "58")));
    Map<AssetId, BigInteger> noReserve = new LinkedHashMap<>(POOL.value().quantities());
    noReserve.remove(POOL.poolToken());

    assertTrue(
        DEF.decodePool(
                POOL.value(),
                POOL.coin(),
                POOL.inlineDatum(),
                scriptAddress(wrongPoolCredential),
                1,
                POOL.blockNo(),
                POOL.txId())
            .isEmpty());
    assertTrue(
        DEF.decodePool(
                POOL.value(), POOL.coin(), new byte[] {0x01, 0x02}, poolAddress(), 1, 1, "tx")
            .isEmpty());
    assertTrue(
        DEF.decodePool(extra, POOL.coin(), POOL.inlineDatum(), poolAddress(), 1, 1, "tx")
            .isEmpty());
    assertTrue(
        DEF.decodePool(
                new MultiAsset(noReserve),
                POOL.coin(),
                POOL.inlineDatum(),
                poolAddress(),
                1,
                1,
                "tx")
            .isEmpty());
  }

  private static PoolState decode(PoolFixture fixture) {
    return DEF.decodePool(
            fixture.value(),
            fixture.coin(),
            fixture.inlineDatum(),
            poolAddress(),
            1,
            fixture.blockNo(),
            fixture.txId())
        .orElseThrow();
  }

  private static IngestBlock blockWithPoolOutput() {
    Transaction.Output out =
        new Transaction.Output(
            poolAddress(),
            new Transaction.Value(POOL.coin(), POOL.value()),
            0,
            0,
            null,
            new Transaction.Output.OutputDatum(null, POOL.inlineDatum()));
    return new IngestBlock(
        Fixtures.point(10, 0x54),
        POOL.blockNo(),
        List.of(Fixtures.btx(Fixtures.tx(0x55, List.of(), List.of(out)))));
  }

  private static PoolFixture loadPool(String resource) {
    Properties p = load(resource);
    return new PoolFixture(
        required(p, "tx_id"),
        longValue(p, "coin"),
        hex(p, "inline_datum"),
        longValue(p, "block_no"),
        asset(p, "pool_nft"),
        asset(p, "pool_token"),
        bigInt(p, "pool_token_quantity"),
        asset(p, "factory"));
  }

  private static BatchOrderFixture loadBatchOrder(String resource) {
    Properties p = load(resource);
    return new BatchOrderFixture(
        required(p, "tx_id"),
        longValue(p, "coin"),
        hex(p, "inline_datum"),
        longValue(p, "block_no"),
        asset(p, "lp_token"),
        bigInt(p, "lp_token_quantity"));
  }

  private static Map<AssetId, BigInteger> withExtra(MultiAsset value, AssetId extra) {
    Map<AssetId, BigInteger> out = new LinkedHashMap<>(value.quantities());
    out.put(extra, BigInteger.ONE);
    return out;
  }

  private static byte[] poolAddress() {
    return scriptAddress(HEX.parseHex(MuesliSwapAmm.POOL_CRED_HEX));
  }

  private static byte[] batchOrderAddress() {
    return scriptAddress(
        hex(load("/dex/muesliswap/amm/batch-order-a6cf.properties"), "payment_credential"));
  }

  private static byte[] scriptAddress(byte[] paymentCredential) {
    byte[] address = new byte[57];
    address[0] = 0x31;
    System.arraycopy(paymentCredential, 0, address, 1, paymentCredential.length);
    for (int i = 29; i < address.length; i++) {
      address[i] = 0x07;
    }
    return address;
  }

  private static AssetId asset(Properties p, String prefix) {
    return asset(required(p, prefix + "_policy"), required(p, prefix + "_name"));
  }

  private static AssetId asset(String policyHex, String nameHex) {
    return new AssetId(HEX.parseHex(policyHex), HEX.parseHex(nameHex));
  }

  private static Properties load(String resource) {
    Properties p = new Properties();
    try (InputStream in = MuesliSwapAmmPoolDecoderTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + resource, e);
    }
    return p;
  }

  private static byte[] hex(Properties p, String key) {
    return HEX.parseHex(required(p, key));
  }

  private static long longValue(Properties p, String key) {
    return Long.parseLong(required(p, key));
  }

  private static BigInteger bigInt(Properties p, String key) {
    return new BigInteger(required(p, key));
  }

  private static String required(Properties p, String key) {
    String value = p.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("missing " + key);
    }
    return value.trim();
  }

  private record PoolFixture(
      String txId,
      long coin,
      byte[] inlineDatum,
      long blockNo,
      AssetId poolNft,
      AssetId poolToken,
      BigInteger poolTokenQuantity,
      AssetId factory) {
    String poolNftNameHex() {
      return HEX.formatHex(poolNft.assetName());
    }

    MultiAsset value() {
      Map<AssetId, BigInteger> quantities = new LinkedHashMap<>();
      quantities.put(poolNft, BigInteger.ONE);
      quantities.put(poolToken, poolTokenQuantity);
      quantities.put(factory, BigInteger.ONE);
      return new MultiAsset(quantities);
    }
  }

  private record BatchOrderFixture(
      String txId,
      long coin,
      byte[] inlineDatum,
      long blockNo,
      AssetId lpToken,
      BigInteger lpTokenQuantity) {
    MultiAsset value() {
      return new MultiAsset(Map.of(lpToken, lpTokenQuantity));
    }
  }
}
