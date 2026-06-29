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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.cnt.Bech32;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.cnt.PlutusData;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** Durable MuesliSwap live datum seeds for the future decoder cycle. */
final class MuesliSwapFixtureSeedTest {

  private static final HexFormat HEX = HexFormat.of();

  @Test
  void ammPoolAndBatchOrderDatumSeedsDecodeAndHashToRecordedDatumHash() {
    for (String resource :
        List.of(
            "/dex/muesliswap/amm/pool-muesliswaptestpool-before-6cba.properties",
            "/dex/muesliswap/amm/pool-muesliswaptestpool-6cba.properties",
            "/dex/muesliswap/amm/pool-worldmobile-before-2812.properties",
            "/dex/muesliswap/amm/pool-worldmobile-after-2812.properties",
            "/dex/muesliswap/amm/pool-worldmobile-withdraw-before-1750.properties",
            "/dex/muesliswap/amm/pool-worldmobile-withdraw-after-1750.properties",
            "/dex/muesliswap/amm/pool-sundae-deposit-before-7169.properties",
            "/dex/muesliswap/amm/pool-sundae-deposit-after-7169.properties",
            "/dex/muesliswap/amm/batch-order-a6cf.properties",
            "/dex/muesliswap/amm/batch-order-withdraw-worldmobile-c4ba.properties",
            "/dex/muesliswap/amm/batch-order-deposit-sundae-fae7.properties")) {
      DatumFixture fixture = loadDatumFixture(resource);

      assertTrue(fixture.ref().contains("#"), resource);
      assertTrue(fixture.address().startsWith("addr1"), resource);
      assertEquals(28, fixture.paymentCredential().length, resource);
      assertTrue(fixture.coin() > 0, resource);
      assertTrue(fixture.datumInfoAvailable(), resource);
      assertArrayEquals(fixture.datumHash(), Blake2b.hash256(fixture.inlineDatum()), resource);

      PlutusData.Constr top =
          assertInstanceOf(PlutusData.Constr.class, PlutusData.decode(fixture.inlineDatum()));
      assertEquals(fixture.expectedTopConstructor(), top.alternative(), resource);
      assertEquals(fixture.expectedTopFields(), top.fields().size(), resource);
    }
  }

  @Test
  void ammPoolSeedPinsExpectedLiquidityFeeAndAssets() {
    DatumFixture pool =
        loadDatumFixture("/dex/muesliswap/amm/pool-muesliswaptestpool-6cba.properties");
    PlutusData.Constr top =
        assertInstanceOf(PlutusData.Constr.class, PlutusData.decode(pool.inlineDatum()));

    assertEquals(
        new BigInteger(required(pool.properties(), "expected_total_liquidity")),
        assertInstanceOf(PlutusData.DataInt.class, top.fields().get(2)).value());
    assertEquals(
        new BigInteger(required(pool.properties(), "expected_swap_fee")),
        assertInstanceOf(PlutusData.DataInt.class, top.fields().get(3)).value());
    assertEquals("1", required(pool.properties(), "pool_nft_quantity"));
    assertEquals("684954", required(pool.properties(), "pool_token_quantity"));
    assertEquals("1", required(pool.properties(), "factory_quantity"));
    assertEquals("MuesliSwapTestPool", required(pool.properties(), "pool_token_label"));
    assertEquals("MuesliSwap_AMM", required(pool.properties(), "factory_label"));
  }

  @Test
  void ammSwapSeedPinsOldNewPoolReserveDelta() {
    assertSwapVector(
        "/dex/muesliswap/amm/pool-muesliswaptestpool-before-6cba.properties",
        "/dex/muesliswap/amm/pool-muesliswaptestpool-6cba.properties",
        "/dex/muesliswap/amm/swap-muesliswaptestpool-6cba.properties");
    assertSwapVector(
        "/dex/muesliswap/amm/pool-worldmobile-before-2812.properties",
        "/dex/muesliswap/amm/pool-worldmobile-after-2812.properties",
        "/dex/muesliswap/amm/swap-worldmobile-2812.properties");
  }

  private static void assertSwapVector(
      String beforeResource, String afterResource, String swapResource) {
    DatumFixture before = loadDatumFixture(beforeResource);
    DatumFixture after = loadDatumFixture(afterResource);
    Properties swap = loadProperties(swapResource);

    assertEquals(required(swap, "before_pool_ref"), before.ref());
    assertEquals(required(swap, "after_pool_ref"), after.ref());
    assertEquals(required(before.properties(), "spent_by_tx_id"), required(swap, "tx_id"));
    assertEquals(before.datumHashHex(), after.datumHashHex());
    assertEquals(before.inlineDatumHex(), after.inlineDatumHex());
    assertEquals(
        new BigInteger(required(swap, "expected_delta_reserve_a")),
        BigInteger.valueOf(after.coin()).subtract(BigInteger.valueOf(before.coin())));
    assertEquals(
        new BigInteger(required(swap, "expected_delta_reserve_b")),
        new BigInteger(required(after.properties(), "pool_token_quantity"))
            .subtract(new BigInteger(required(before.properties(), "pool_token_quantity"))));
    assertEquals(
        required(swap, "asset_out_label"), required(after.properties(), "pool_token_label"));
    assertEquals(
        required(swap, "asset_out_policy"), required(after.properties(), "pool_token_policy"));
    assertEquals(required(swap, "asset_out_name"), required(after.properties(), "pool_token_name"));
    if (swap.containsKey("payout_asset_quantity")) {
      assertEquals(required(swap, "payout_asset_quantity"), required(swap, "expected_amount_out"));
    }
    if (swap.containsKey("pool_script_redeemer_action")) {
      assertEquals("DirectSwap", required(swap, "pool_script_redeemer_action"));
      assertEquals("1", required(swap, "pool_script_redeemer_constructor"));
    }
  }

  @Test
  void ammBatchOrderSeedPinsExpectedLpAsset() {
    DatumFixture batch = loadDatumFixture("/dex/muesliswap/amm/batch-order-a6cf.properties");

    assertEquals("242", required(batch.properties(), "lp_token_quantity"));
    assertEquals(
        "af3d70acf4bd5b3abb319a7d75c89fb3e56eafcdd46b2e9b57a2557f",
        required(batch.properties(), "lp_token_policy"));
    assertEquals(
        "a3807a0f4854f0eaa265682435d43fc755dac4c8835335f108dfb742e0a72a15",
        required(batch.properties(), "lp_token_name"));
  }

  @Test
  void ammWithdrawBatchOrderSeedPinsOrderStepAndLpAsset() {
    DatumFixture batch =
        loadDatumFixture("/dex/muesliswap/amm/batch-order-withdraw-worldmobile-c4ba.properties");
    PlutusData.Constr top =
        assertInstanceOf(PlutusData.Constr.class, PlutusData.decode(batch.inlineDatum()));
    PlutusData.Constr step = assertInstanceOf(PlutusData.Constr.class, top.fields().get(3));

    assertEquals(
        Integer.parseInt(required(batch.properties(), "expected_order_step_constructor")),
        step.alternative());
    assertEquals("Withdraw", required(batch.properties(), "expected_order_step"));
    assertEquals(2, step.fields().size());
    assertEquals(
        new BigInteger(required(batch.properties(), "expected_min_coin_a")),
        assertInstanceOf(PlutusData.DataInt.class, step.fields().get(0)).value());
    assertEquals(
        new BigInteger(required(batch.properties(), "expected_min_coin_b")),
        assertInstanceOf(PlutusData.DataInt.class, step.fields().get(1)).value());
    assertEquals("488850848", required(batch.properties(), "lp_token_quantity"));
    assertEquals(
        "af3d70acf4bd5b3abb319a7d75c89fb3e56eafcdd46b2e9b57a2557f",
        required(batch.properties(), "lp_token_policy"));
    assertEquals(
        "f6602f7b01ba8ca752f4859092d403d753ea425061eb78bc13bb9d328e221608",
        required(batch.properties(), "lp_token_name"));
  }

  @Test
  void ammDepositBatchOrderSeedPinsOrderStepAndDepositedAsset() {
    DatumFixture batch =
        loadDatumFixture("/dex/muesliswap/amm/batch-order-deposit-sundae-fae7.properties");
    PlutusData.Constr top =
        assertInstanceOf(PlutusData.Constr.class, PlutusData.decode(batch.inlineDatum()));
    PlutusData.Constr step = assertInstanceOf(PlutusData.Constr.class, top.fields().get(3));

    assertEquals(
        Integer.parseInt(required(batch.properties(), "expected_order_step_constructor")),
        step.alternative());
    assertEquals("Deposit", required(batch.properties(), "expected_order_step"));
    assertEquals(1, step.fields().size());
    assertEquals(
        new BigInteger(required(batch.properties(), "expected_min_lp")),
        assertInstanceOf(PlutusData.DataInt.class, step.fields().get(0)).value());
    assertEquals("10000000324", required(batch.properties(), "deposit_token_quantity"));
    assertEquals(
        "9a9693a9a37912a5097918f97918d15240c92ab729a0b7c4aa144d77",
        required(batch.properties(), "deposit_token_policy"));
    assertEquals("53554e444145", required(batch.properties(), "deposit_token_name"));
    assertEquals("SUNDAE", required(batch.properties(), "deposit_token_label"));
  }

  @Test
  void ammWithdrawSeedPinsSameSignDeltasAndLiquidityBurn() {
    DatumFixture before =
        loadDatumFixture("/dex/muesliswap/amm/pool-worldmobile-withdraw-before-1750.properties");
    DatumFixture after =
        loadDatumFixture("/dex/muesliswap/amm/pool-worldmobile-withdraw-after-1750.properties");
    DatumFixture batch =
        loadDatumFixture("/dex/muesliswap/amm/batch-order-withdraw-worldmobile-c4ba.properties");
    Properties withdraw =
        loadProperties("/dex/muesliswap/amm/withdraw-worldmobile-1750.properties");

    assertEquals(required(withdraw, "before_pool_ref"), before.ref());
    assertEquals(required(withdraw, "after_pool_ref"), after.ref());
    assertEquals(required(withdraw, "batch_order_ref"), batch.ref());
    assertEquals(required(before.properties(), "spent_by_tx_id"), required(withdraw, "tx_id"));
    assertEquals(required(batch.properties(), "spent_by_tx_id"), required(withdraw, "tx_id"));

    BigInteger deltaA =
        BigInteger.valueOf(after.coin()).subtract(BigInteger.valueOf(before.coin()));
    BigInteger deltaB =
        bigInt(after.properties(), "pool_token_quantity")
            .subtract(bigInt(before.properties(), "pool_token_quantity"));
    BigInteger liquidityDelta =
        bigInt(after.properties(), "expected_total_liquidity")
            .subtract(bigInt(before.properties(), "expected_total_liquidity"));

    assertEquals(bigInt(withdraw, "expected_delta_reserve_a"), deltaA);
    assertEquals(bigInt(withdraw, "expected_delta_reserve_b"), deltaB);
    assertEquals(bigInt(withdraw, "expected_delta_total_liquidity"), liquidityDelta);
    assertTrue(deltaA.signum() < 0);
    assertTrue(deltaB.signum() < 0);
    assertEquals(bigInt(batch.properties(), "lp_token_quantity").negate(), liquidityDelta);
  }

  @Test
  void ammDepositSeedPinsSameSignDeltasAndLiquidityGrowth() {
    DatumFixture before =
        loadDatumFixture("/dex/muesliswap/amm/pool-sundae-deposit-before-7169.properties");
    DatumFixture after =
        loadDatumFixture("/dex/muesliswap/amm/pool-sundae-deposit-after-7169.properties");
    DatumFixture batch =
        loadDatumFixture("/dex/muesliswap/amm/batch-order-deposit-sundae-fae7.properties");
    Properties deposit = loadProperties("/dex/muesliswap/amm/deposit-sundae-7169.properties");

    assertEquals(required(deposit, "before_pool_ref"), before.ref());
    assertEquals(required(deposit, "after_pool_ref"), after.ref());
    assertEquals(required(deposit, "batch_order_ref"), batch.ref());
    assertEquals(required(before.properties(), "spent_by_tx_id"), required(deposit, "tx_id"));
    assertEquals(required(batch.properties(), "spent_by_tx_id"), required(deposit, "tx_id"));

    BigInteger deltaA =
        BigInteger.valueOf(after.coin()).subtract(BigInteger.valueOf(before.coin()));
    BigInteger deltaB =
        bigInt(after.properties(), "pool_token_quantity")
            .subtract(bigInt(before.properties(), "pool_token_quantity"));
    BigInteger liquidityDelta =
        bigInt(after.properties(), "expected_total_liquidity")
            .subtract(bigInt(before.properties(), "expected_total_liquidity"));

    assertEquals(bigInt(deposit, "expected_delta_reserve_a"), deltaA);
    assertEquals(bigInt(deposit, "expected_delta_reserve_b"), deltaB);
    assertEquals(bigInt(deposit, "expected_delta_total_liquidity"), liquidityDelta);
    assertTrue(deltaA.signum() > 0);
    assertTrue(deltaB.signum() > 0);
    assertTrue(liquidityDelta.signum() > 0);
    assertEquals(bigInt(batch.properties(), "deposit_token_quantity"), deltaB);
  }

  @Test
  void orderBookOpenOrderSeedsRecordDatumAvailabilityBeforeDecoderWork() {
    OrderFixture v1 =
        loadOrderFixture("/dex/muesliswap/orderbook/order-v1-lovelace-76f3.properties");
    OrderFixture v1Datum =
        loadOrderFixture("/dex/muesliswap/orderbook/order-v1-cardogeo-2adf.properties");
    OrderFixture v11 =
        loadOrderFixture("/dex/muesliswap/orderbook/order-v1_1-xray-aa39.properties");

    assertEquals("orderbook_v1_open_order", v1.surface());
    assertEquals(5_000_000L, v1.coin());
    assertEquals(28, v1.paymentCredential().length);
    assertTrue(v1.datumHash().isEmpty());
    assertTrue(v1.inlineDatum().isEmpty());
    assertFalse(v1.datumInfoAvailable());
    assertEquals(0, v1.assetCount());
    assertFalse(Boolean.parseBoolean(required(v1.properties(), "is_spent")));

    assertEquals("orderbook_v1_open_order", v1Datum.surface());
    assertEquals(1_810_000L, v1Datum.coin());
    assertEquals(28, v1Datum.paymentCredential().length);
    assertEquals(32, v1Datum.datumHash().orElseThrow().length);
    assertTrue(v1Datum.inlineDatum().isPresent());
    assertTrue(v1Datum.datumInfoAvailable());
    assertEquals(0, v1Datum.assetCount());
    assertFalse(Boolean.parseBoolean(required(v1Datum.properties(), "is_spent")));

    assertEquals("orderbook_v1_1_open_order", v11.surface());
    assertEquals(1_900_000L, v11.coin());
    assertEquals(28, v11.paymentCredential().length);
    assertEquals(32, v11.datumHash().orElseThrow().length);
    assertTrue(v11.inlineDatum().isEmpty());
    assertFalse(v11.datumInfoAvailable());
    assertEquals(1, v11.assetCount());
    assertEquals("XRAY", required(v11.properties(), "xray_label"));
    assertEquals("100", required(v11.properties(), "xray_quantity"));
    assertEquals("58524159", required(v11.properties(), "xray_name"));
  }

  @Test
  void orderBookV1OpenOrderDatumSeedPinsSourceShape() {
    OrderFixture order =
        loadOrderFixture("/dex/muesliswap/orderbook/order-v1-cardogeo-2adf.properties");
    byte[] inline = order.inlineDatum().orElseThrow();

    assertArrayEquals(order.datumHash().orElseThrow(), Blake2b.hash256(inline));
    PlutusData.Constr top = assertInstanceOf(PlutusData.Constr.class, PlutusData.decode(inline));
    assertEquals(
        Integer.parseInt(required(order.properties(), "expected_top_constructor")),
        top.alternative());
    assertEquals(
        Integer.parseInt(required(order.properties(), "expected_top_fields")), top.fields().size());

    PlutusData.Constr orderData =
        assertInstanceOf(PlutusData.Constr.class, top.fields().getFirst());
    assertEquals(
        Integer.parseInt(required(order.properties(), "expected_order_constructor")),
        orderData.alternative());
    assertEquals(
        Integer.parseInt(required(order.properties(), "expected_order_fields")),
        orderData.fields().size());
    assertArrayEquals(
        HEX.parseHex(required(order.properties(), "expected_creator")),
        assertInstanceOf(PlutusData.DataBytes.class, orderData.fields().get(0)).bytes());
    assertArrayEquals(
        HEX.parseHex(required(order.properties(), "expected_buy_policy")),
        assertInstanceOf(PlutusData.DataBytes.class, orderData.fields().get(1)).bytes());
    assertArrayEquals(
        HEX.parseHex(required(order.properties(), "expected_buy_token_name")),
        assertInstanceOf(PlutusData.DataBytes.class, orderData.fields().get(2)).bytes());
    assertEquals(
        new BigInteger(required(order.properties(), "expected_buy_amount")),
        assertInstanceOf(PlutusData.DataInt.class, orderData.fields().get(3)).value());
    assertEquals("Cardogeo", required(order.properties(), "expected_buy_token_label"));
  }

  @Test
  void orderBookFullMatchSeedPinsResolvedDatumsRedeemersAndPayouts() {
    Properties p =
        loadProperties("/dex/muesliswap/orderbook/fullmatch-v1-cardogeo-c15c.properties");

    assertEquals("mainnet", required(p, "network"));
    assertEquals("orderbook_v1_fullmatch_fill", required(p, "surface"));
    assertEquals("6547803", required(p, "block_no"));
    assertEquals("46302612", required(p, "slot"));
    assertEquals("v1", required(p, "order_version"));
    assertEquals("2", required(p, "expected_redeemer_count"));
    assertEquals("1,4", required(p, "expected_spend_redeemer_indices"));
    assertEquals("FullMatch", required(p, "expected_redeemer_action"));
    assertEquals(
        required(p, "payment_credential"),
        CardanoAddress.paymentCredentialHex(Bech32.decode(required(p, "order_address")).data())
            .orElseThrow());

    assertLegacyFullMatchOrder(p, "order_a");
    assertLegacyFullMatchOrder(p, "order_b");
    assertEquals(required(p, "order_a_request_policy"), required(p, "order_b_offer_policy"));
    assertEquals(required(p, "order_a_request_name"), required(p, "order_b_offer_name"));
    assertEquals(required(p, "order_a_request_quantity"), required(p, "order_b_offer_quantity"));
    assertEquals("1000000", required(p, "order_b_request_quantity"));
  }

  private static DatumFixture loadDatumFixture(String resource) {
    Properties p = loadProperties(resource);
    String txId = required(p, "tx_id");
    long outputIndex = Long.parseLong(required(p, "output_index"));
    return new DatumFixture(
        txId + "#" + outputIndex,
        required(p, "address"),
        hex(p, "payment_credential"),
        Long.parseLong(required(p, "coin")),
        hex(p, "datum_hash"),
        Boolean.parseBoolean(required(p, "datum_info_available")),
        Integer.parseInt(required(p, "expected_top_constructor")),
        Integer.parseInt(required(p, "expected_top_fields")),
        hex(p, "inline_datum"),
        p);
  }

  private static OrderFixture loadOrderFixture(String resource) {
    Properties p = loadProperties(resource);
    return new OrderFixture(
        required(p, "surface"),
        required(p, "address"),
        hex(p, "payment_credential"),
        Long.parseLong(required(p, "coin")),
        optionalHex(p, "datum_hash"),
        optionalHex(p, "inline_datum"),
        Boolean.parseBoolean(required(p, "datum_info_available")),
        Integer.parseInt(required(p, "asset_count")),
        p);
  }

  private static Properties loadProperties(String resource) {
    Properties p = new Properties();
    try (InputStream in = MuesliSwapFixtureSeedTest.class.getResourceAsStream(resource)) {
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

  private static Optional<byte[]> optionalHex(Properties p, String key) {
    String value = p.getProperty(key, "").trim();
    return value.isEmpty() ? Optional.empty() : Optional.of(HEX.parseHex(value));
  }

  private static String required(Properties p, String key) {
    String value = p.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("missing " + key);
    }
    return value.trim();
  }

  private static BigInteger bigInt(Properties p, String key) {
    return new BigInteger(required(p, key));
  }

  private static void assertLegacyFullMatchOrder(Properties p, String prefix) {
    byte[] inlineDatum = hex(p, prefix + "_inline_datum");
    assertArrayEquals(hex(p, prefix + "_datum_hash"), Blake2b.hash256(inlineDatum));
    assertTrue(required(p, "input_refs").contains(required(p, prefix + "_ref")));

    PlutusData.Constr top =
        assertInstanceOf(PlutusData.Constr.class, PlutusData.decode(inlineDatum));
    assertEquals(0, top.alternative());
    assertEquals(1, top.fields().size());
    PlutusData.Constr order = assertInstanceOf(PlutusData.Constr.class, top.fields().getFirst());
    assertEquals(0, order.alternative());
    assertEquals(4, order.fields().size());
    assertArrayEquals(
        hex(p, prefix + "_creator_credential"),
        assertInstanceOf(PlutusData.DataBytes.class, order.fields().get(0)).bytes());
    assertDatumBytes(p, prefix + "_request_policy", order.fields().get(1));
    assertDatumBytes(p, prefix + "_request_name", order.fields().get(2));
    assertEquals(
        bigInt(p, prefix + "_request_quantity"),
        assertInstanceOf(PlutusData.DataInt.class, order.fields().get(3)).value());

    PlutusData.Constr redeemer =
        assertInstanceOf(
            PlutusData.Constr.class, PlutusData.decode(hex(p, prefix + "_redeemer_cbor")));
    assertEquals(
        Long.parseLong(required(p, prefix + "_redeemer_constructor")), redeemer.alternative());
    assertTrue(redeemer.fields().isEmpty());
    assertEquals(
        required(p, prefix + "_creator_credential"),
        CardanoAddress.paymentCredentialHex(
                Bech32.decode(required(p, prefix + "_payout_address")).data())
            .orElseThrow());
    if (optionalHex(p, prefix + "_request_policy").isEmpty()) {
      assertEquals(
          bigInt(p, prefix + "_request_quantity").add(BigInteger.valueOf(1_500_000L)),
          bigInt(p, prefix + "_payout_coin"));
      assertEquals("0", required(p, prefix + "_payout_asset_count"));
    } else {
      assertEquals(BigInteger.valueOf(1_500_000L), bigInt(p, prefix + "_payout_coin"));
      assertEquals(
          required(p, prefix + "_request_policy"), required(p, prefix + "_payout_asset_policy"));
      assertEquals(
          required(p, prefix + "_request_name"), required(p, prefix + "_payout_asset_name"));
      assertEquals(
          required(p, prefix + "_request_quantity"),
          required(p, prefix + "_payout_asset_quantity"));
    }
  }

  private static void assertDatumBytes(Properties p, String key, PlutusData data) {
    byte[] actual = assertInstanceOf(PlutusData.DataBytes.class, data).bytes();
    Optional<byte[]> expected = optionalHex(p, key);
    if (expected.isEmpty()) {
      assertEquals(0, actual.length);
    } else {
      assertArrayEquals(expected.get(), actual);
    }
  }

  private record DatumFixture(
      String ref,
      String address,
      byte[] paymentCredential,
      long coin,
      byte[] datumHash,
      boolean datumInfoAvailable,
      int expectedTopConstructor,
      int expectedTopFields,
      byte[] inlineDatum,
      Properties properties) {
    String datumHashHex() {
      return HEX.formatHex(datumHash);
    }

    String inlineDatumHex() {
      return HEX.formatHex(inlineDatum);
    }
  }

  private record OrderFixture(
      String surface,
      String address,
      byte[] paymentCredential,
      long coin,
      Optional<byte[]> datumHash,
      Optional<byte[]> inlineDatum,
      boolean datumInfoAvailable,
      int assetCount,
      Properties properties) {}
}
