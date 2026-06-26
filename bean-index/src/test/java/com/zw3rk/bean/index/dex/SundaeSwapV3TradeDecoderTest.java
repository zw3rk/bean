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

import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayTx;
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

/** Transaction-context SundaeSwap V3 scoop reconstruction from durable mainnet fixtures. */
final class SundaeSwapV3TradeDecoderTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final SundaeSwapV3 DEF = new SundaeSwapV3();
  private static final SundaeSwapV3TradeDecoder DECODER = new SundaeSwapV3TradeDecoder();
  private static final FixtureCase NIGHT_USDM =
      loadCase(
          "/dex/sundae-v3/pools/night-usdm-before-ecbc.properties",
          "/dex/sundae-v3/orders/swap-night-usdm-11cc.properties",
          "/dex/sundae-v3/scoops/night-usdm-ecbc.properties");
  private static final FixtureCase NIGHT_USDA =
      loadCase(
          "/dex/sundae-v3/pools/night-usda-before-9ecf.properties",
          "/dex/sundae-v3/orders/swap-night-usda-d442.properties",
          "/dex/sundae-v3/scoops/night-usda-9ecf.properties");

  @Test
  void decodesRealNightUsdmScoopWhenConsumedOrderMatchesPoolDelta() {
    assertTrade(NIGHT_USDM);
  }

  @Test
  void decodesRealNightUsdaScoopWhenConsumedOrderMatchesPoolDelta() {
    assertTrade(NIGHT_USDA);
  }

  @Test
  void rejectsReserveDeltaOnlyTradeWithoutConsumedOrderDatum() {
    assertTrue(decode(NIGHT_USDM, List.of()).isEmpty());
  }

  @Test
  void rejectsConsumedOrderDatumForDifferentPoolOrOutputAsset() {
    assertTrue(decode(NIGHT_USDM, List.of(NIGHT_USDA.order().inlineDatum())).isEmpty());
  }

  @Test
  void rejectsDuplicateMatchingOrdersBecauseCurrentTradeShapeIsAggregateOnly() {
    byte[] datum = NIGHT_USDM.order().inlineDatum();

    assertTrue(decode(NIGHT_USDM, List.of(datum, datum)).isEmpty());
  }

  @Test
  void rejectsOrderWhoseOfferDoesNotCoverNetPoolInput() {
    PoolState previous = NIGHT_USDM.previousPool();
    PoolState adjustedPrevious =
        new PoolState(
            previous.dex(),
            previous.poolId(),
            previous.assetA(),
            previous.reserveA().subtract(BigInteger.valueOf(2)),
            previous.assetB(),
            previous.reserveB(),
            previous.feeNumerator(),
            previous.feeDenominator(),
            previous.slot(),
            previous.blockNo(),
            previous.txId());

    assertTrue(
        DECODER
            .decode(
                NIGHT_USDM.scoop().slot(),
                NIGHT_USDM.scoop().blockNo(),
                NIGHT_USDM.tx(),
                adjustedPrevious,
                List.of(NIGHT_USDM.order().inlineDatum()))
            .isEmpty());
  }

  private static void assertTrade(FixtureCase c) {
    DexTrade trade = decode(c, List.of(c.order().inlineDatum())).orElseThrow();

    assertEquals(Dex.SUNDAESWAP_V3, trade.dex());
    assertEquals(c.previousPool().poolId(), trade.poolId());
    assertEquals(c.previousPool().assetA(), trade.assetIn(), "these fixtures are NIGHT in");
    assertEquals(c.order().offerAsset(), trade.assetIn());
    assertEquals(c.scoop().expectedDeltaA(), trade.amountIn());
    assertEquals(c.previousPool().assetB(), trade.assetOut(), "these fixtures are stablecoin out");
    assertEquals(c.order().minimumReceiveAsset(), trade.assetOut());
    assertEquals(c.scoop().expectedDeltaB().negate(), trade.amountOut());
    assertEquals(c.scoop().slot(), trade.slot());
    assertEquals(c.scoop().blockNo(), trade.blockNo());
    assertEquals(c.scoop().txId(), trade.txId());
    assertTrue(c.order().offerAmount().compareTo(trade.amountIn()) >= 0);
    assertTrue(trade.amountOut().compareTo(c.order().minimumReceiveAmount()) >= 0);
  }

  private static Optional<DexTrade> decode(FixtureCase c, List<byte[]> orderDatums) {
    return DECODER.decode(
        c.scoop().slot(), c.scoop().blockNo(), c.tx(), c.previousPool(), orderDatums);
  }

  private static FixtureCase loadCase(
      String beforePoolResource, String orderResource, String scoopResource) {
    PoolFixture before = loadPoolFixture(beforePoolResource);
    OrderFixture order = loadOrderFixture(orderResource);
    ScoopFixture scoop = loadScoopFixture(scoopResource);
    PoolState previousPool = decodePool(before);
    Transaction tx = ConwayTx.decodeTransaction(scoop.txCbor()).body();
    assertEquals(scoop.txId(), HEX.formatHex(tx.txId()));
    assertEquals(before.poolIdHex(), previousPool.poolId());
    assertEquals(Optional.of(before.poolIdHex()), order.poolId());
    return new FixtureCase(previousPool, order, scoop, tx);
  }

  private static PoolState decodePool(PoolFixture fixture) {
    return DEF.decodePool(
            fixture.value(),
            fixture.coin(),
            fixture.inlineDatum(),
            fixture.slot(),
            fixture.blockNo(),
            fixture.txId())
        .orElseThrow();
  }

  private static PoolFixture loadPoolFixture(String resource) {
    Properties p = load(resource);
    return new PoolFixture(
        required(p, "tx_id"),
        required(p, "pool_id"),
        asset(SundaeSwapV3.POOL_POLICY, hex(p, "pool_nft_name")),
        assetRef(p, "asset_a"),
        bigInt(p, "asset_a_quantity"),
        assetRef(p, "asset_b"),
        bigInt(p, "asset_b_quantity"),
        longValue(p, "coin"),
        hex(p, "inline_datum"),
        longValue(p, "slot"),
        longValue(p, "block_no"));
  }

  private static OrderFixture loadOrderFixture(String resource) {
    Properties p = load(resource);
    return new OrderFixture(
        Optional.of(required(p, "pool_id")),
        hex(p, "inline_datum"),
        assetRef(p, "offer"),
        bigInt(p, "offer_amount"),
        assetRef(p, "minimum_receive"),
        bigInt(p, "minimum_receive_amount"));
  }

  private static ScoopFixture loadScoopFixture(String resource) {
    Properties p = load(resource);
    return new ScoopFixture(
        required(p, "tx_id"),
        longValue(p, "slot"),
        longValue(p, "block_no"),
        bigInt(p, "expected_delta_a"),
        bigInt(p, "expected_delta_b"),
        hex(p, "tx_cbor"));
  }

  private static Optional<AssetId> assetRef(Properties p, String prefix) {
    String policy = p.getProperty(prefix + "_policy", "").trim();
    String name = p.getProperty(prefix + "_name", "").trim();
    if (policy.isEmpty() && name.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(asset(policy, name));
  }

  private static AssetId asset(String policyHex, String nameHex) {
    return asset(HEX.parseHex(policyHex), HEX.parseHex(nameHex));
  }

  private static AssetId asset(byte[] policy, byte[] name) {
    return new AssetId(policy, name);
  }

  private static Properties load(String resource) {
    Properties p = new Properties();
    try (InputStream in = SundaeSwapV3TradeDecoderTest.class.getResourceAsStream(resource)) {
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

  private record FixtureCase(
      PoolState previousPool, OrderFixture order, ScoopFixture scoop, Transaction tx) {}

  private record PoolFixture(
      String txId,
      String poolIdHex,
      AssetId poolNft,
      Optional<AssetId> assetA,
      BigInteger assetAQuantity,
      Optional<AssetId> assetB,
      BigInteger assetBQuantity,
      long coin,
      byte[] inlineDatum,
      long slot,
      long blockNo) {
    MultiAsset value() {
      Map<AssetId, BigInteger> quantities = new LinkedHashMap<>();
      quantities.put(poolNft, BigInteger.ONE);
      assetA.ifPresent(asset -> quantities.put(asset, assetAQuantity));
      assetB.ifPresent(asset -> quantities.put(asset, assetBQuantity));
      return new MultiAsset(quantities);
    }
  }

  private record OrderFixture(
      Optional<String> poolId,
      byte[] inlineDatum,
      Optional<AssetId> offerAsset,
      BigInteger offerAmount,
      Optional<AssetId> minimumReceiveAsset,
      BigInteger minimumReceiveAmount) {}

  private record ScoopFixture(
      String txId,
      long slot,
      long blockNo,
      BigInteger expectedDeltaA,
      BigInteger expectedDeltaB,
      byte[] txCbor) {}
}
