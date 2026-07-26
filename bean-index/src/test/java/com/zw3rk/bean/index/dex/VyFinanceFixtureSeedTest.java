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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.index.cnt.Bech32;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.cnt.PlutusData;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** Provisional VyFinance live seeds for future research; not public decoder coverage. */
final class VyFinanceFixtureSeedTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final String POOL = "/dex/vyfinance/provisional/pool-ada-vyfi.properties";
  private static final String ORDER = "/dex/vyfinance/provisional/order-ada-vyfi.properties";
  private static final String ORDER_ADA_USDA =
      "/dex/vyfinance/provisional/order-ada-usda.properties";
  private static final String API_LOCATOR_ADA_USDA =
      "/dex/vyfinance/provisional/api-row-ada-usda.properties";

  @Test
  void provisionalSeedsPinApiAndLedgerProvenance() {
    Fixture adaVyfiPool = load(POOL);
    Fixture adaVyfiOrder = load(ORDER);

    for (Fixture fixture : loadLedgerSeeds()) {
      assertEquals("mainnet", required(fixture.properties(), "network"), fixture.resource());
      assertTrue(required(fixture.properties(), "api_source").contains("api-v3.vyfi.io/lp"));
      assertEquals("1.0.159", required(fixture.properties(), "api_app_version"));
      assertTrue(fixture.apiPair().contains("/"), fixture.resource());
      assertTrue(fixture.apiUnitsPair().startsWith("lovelace/"), fixture.resource());
      assertTrue(Boolean.parseBoolean(required(fixture.properties(), "api_is_live")));
      if (fixture.surface().contains("_pool_")) {
        assertEquals(fixture.address(), fixture.apiPoolAddress(), fixture.resource());
      }
      if (fixture.surface().contains("_order_")) {
        assertEquals(fixture.address(), fixture.apiOrderAddress(), fixture.resource());
      }
      assertTrue(required(fixture.properties(), "koios_source").contains("address_utxos"));
      assertTrue(required(fixture.properties(), "koios_source").contains("datum_info"));
      assertTrue(required(fixture.properties(), "koios_source").contains("tx_info"));
      assertTrue(fixture.ref().contains("#"), fixture.resource());
      assertTrue(fixture.blockNo() > 0, fixture.resource());
      assertTrue(fixture.slot() > 0, fixture.resource());
      assertTrue(fixture.txTimestamp() > 0, fixture.resource());
      assertFalse(fixture.referenceScriptPresent(), fixture.resource());
      assertFalse(fixture.isSpent(), fixture.resource());
    }

    for (Fixture fixture : List.of(adaVyfiPool, adaVyfiOrder)) {
      assertEquals("ADA/VYFI", fixture.apiPair());
      assertEquals(
          "lovelace/804f5544c1962a40546827cab750a88404dc7108c0f588b72964754f56594649",
          fixture.apiUnitsPair());
      assertEquals(adaVyfiPool.address(), fixture.apiPoolAddress(), fixture.resource());
      assertEquals(adaVyfiOrder.address(), fixture.apiOrderAddress(), fixture.resource());
    }
  }

  @Test
  void provisionalSeedsPinAddressCredentialsAndDatumHashes() {
    for (Fixture fixture : loadLedgerSeeds()) {
      assertTrue(fixture.address().startsWith("addr1"), fixture.resource());
      assertEquals(28, fixture.paymentCredential().length, fixture.resource());
      assertEquals(
          fixture.paymentCredentialHex(),
          CardanoAddress.paymentCredentialHex(Bech32.decode(fixture.address()).data())
              .orElseThrow(),
          fixture.resource());
      assertTrue(fixture.coin() > 0, fixture.resource());
      assertTrue(fixture.datumInfoAvailable(), fixture.resource());
      assertArrayEquals(
          fixture.datumHash(), Blake2b.hash256(fixture.inlineDatum()), fixture.resource());

      PlutusData.Constr top =
          assertInstanceOf(PlutusData.Constr.class, PlutusData.decode(fixture.inlineDatum()));
      assertEquals(fixture.expectedTopConstructor(), top.alternative(), fixture.resource());
      assertEquals(fixture.expectedTopFields(), top.fields().size(), fixture.resource());
    }
  }

  @Test
  void provisionalPoolSeedPinsValueAndDatumShape() {
    Fixture pool = load(POOL);
    assertEquals("amm_pool_provisional", pool.surface());
    assertEquals(pool.address(), pool.apiPoolAddress());
    assertEquals(
        "stake1u99wazt43sr76ury993343xkuk0xzl2e753dn2nwu5x9f5qh66erq", pool.stakeAddress());
    assertFalse(pool.inlineDatumPresent());

    assertEquals(
        required(pool.properties(), "api_main_nft_policy"),
        required(pool.properties(), "main_nft_policy"));
    assertEquals(
        property(pool.properties(), "api_main_nft_name"),
        property(pool.properties(), "main_nft_name"));
    assertEquals(BigInteger.ONE, bigInt(pool.properties(), "main_nft_quantity"));
    assertTrue(required(pool.properties(), "main_nft_fingerprint").startsWith("asset1"));

    assertEquals(
        required(pool.properties(), "api_b_asset_policy"),
        required(pool.properties(), "asset_b_policy"));
    assertEquals(
        required(pool.properties(), "api_b_asset_name"),
        required(pool.properties(), "asset_b_name"));
    assertEquals("VYFI", required(pool.properties(), "asset_b_label"));
    assertEquals(6, Integer.parseInt(required(pool.properties(), "asset_b_decimals")));
    assertEquals(new BigInteger("10124011849225"), bigInt(pool.properties(), "asset_b_quantity"));
    assertTrue(required(pool.properties(), "asset_b_fingerprint").startsWith("asset1"));

    PlutusData.Constr top =
        assertInstanceOf(PlutusData.Constr.class, PlutusData.decode(pool.inlineDatum()));
    assertEquals(BigInteger.valueOf(222215598), dataInt(top.fields().get(0)));
    assertEquals(BigInteger.valueOf(383089697), dataInt(top.fields().get(1)));
    assertEquals(BigInteger.valueOf(1526262144507L), dataInt(top.fields().get(2)));
    assertEquals(
        dataInt(top.fields().get(0)),
        bigInt(pool.properties(), "expected_datum_field_0"),
        pool.resource());
    assertEquals(
        dataInt(top.fields().get(1)),
        bigInt(pool.properties(), "expected_datum_field_1"),
        pool.resource());
    assertEquals(
        dataInt(top.fields().get(2)),
        bigInt(pool.properties(), "expected_datum_field_2"),
        pool.resource());
  }

  @Test
  void provisionalOrderSeedPinsInlineDatumShape() {
    Fixture order = load(ORDER);
    assertEquals("amm_order_provisional", order.surface());
    assertEquals(order.address(), order.apiOrderAddress());
    assertEquals("", order.stakeAddress());
    assertFalse(order.inlineDatumPresent());
    assertEquals(1, Integer.parseInt(required(order.properties(), "asset_count")));
    assertEquals("VYFI", required(order.properties(), "asset_b_label"));
    assertEquals(new BigInteger("5000000"), bigInt(order.properties(), "asset_b_quantity"));

    assertOrderDatumShape(order);
  }

  @Test
  void provisionalAdaUsdaOrderSeedPinsFirstLpRowShape() {
    Fixture order = load(ORDER_ADA_USDA);
    Properties p = order.properties();

    assertEquals("amm_order_provisional", order.surface());
    assertEquals("current_first_lp_row", required(p, "api_row_selection"));
    assertEquals("ADA/USDA", order.apiPair());
    assertEquals(
        "lovelace/fe7c786ab321f41c654ef6c1af7b3250a613c24e4213e0425a7ae45655534441",
        order.apiUnitsPair());
    assertEquals(order.address(), order.apiOrderAddress());
    assertEquals("", order.stakeAddress());
    assertFalse(order.inlineDatumPresent());
    assertFalse(Boolean.parseBoolean(required(p, "api_pool_utxo_available_at_capture")));
    assertEquals(0, Integer.parseInt(required(p, "asset_count")));

    assertEquals(
        "fe7c786ab321f41c654ef6c1af7b3250a613c24e4213e0425a7ae456",
        required(p, "api_b_asset_policy"));
    assertEquals("55534441", required(p, "api_b_asset_name"));
    assertEquals(
        "f7f9777979a2a96777823f149e6696954f43967fc56cfc7095a33f98",
        required(p, "api_main_nft_policy"));
    assertEquals(
        "e4b858e5531da1ce3613750503ab1367fb2982320f107489c98402f6",
        required(p, "api_lp_token_policy"));

    assertOrderDatumShape(order);
  }

  @Test
  void provisionalSeedsDoNotImplyVyFinancePublicCoverage() {
    for (Fixture fixture : loadLedgerSeeds()) {
      assertFalse(
          Boolean.parseBoolean(required(fixture.properties(), "source_authority_verified")));
      assertFalse(
          Boolean.parseBoolean(
              required(fixture.properties(), "official_api_authoritative_for_contracts")));
      assertFalse(Boolean.parseBoolean(required(fixture.properties(), "decoder_registered")));
      assertFalse(Boolean.parseBoolean(required(fixture.properties(), "public_coverage_verified")));
    }

    assertThrows(IllegalArgumentException.class, () -> Dex.valueOf("VYFINANCE"));
    assertFalse(
        DexRegistry.mainnet().defs().stream()
            .anyMatch(d -> d.displayName().toLowerCase().contains("vyfinance")));
  }

  @Test
  void mutableOfficialApiLocatorSeedDoesNotImplyVyFinancePublicCoverage() {
    Properties locator = loadProperties(API_LOCATOR_ADA_USDA);

    assertEquals("mainnet", required(locator, "network"));
    assertEquals("official_api_locator_provisional", required(locator, "surface"));
    assertEquals("1.0.159", required(locator, "api_app_version"));
    assertEquals("ADA/USDA", required(locator, "api_pair"));
    assertEquals(
        "lovelace/fe7c786ab321f41c654ef6c1af7b3250a613c24e4213e0425a7ae45655534441",
        required(locator, "api_units_pair"));
    assertTrue(required(locator, "api_source").contains("api-v3.vyfi.io/lp"));
    assertTrue(required(locator, "api_lp_token").matches("[0-9a-f]{56}-[0-9A-Fa-f]+"));

    String poolCred =
        CardanoAddress.paymentCredentialHex(
                Bech32.decode(required(locator, "api_pool_validator_utxo_address")).data())
            .orElseThrow();
    String orderCred =
        CardanoAddress.paymentCredentialHex(
                Bech32.decode(required(locator, "api_order_validator_utxo_address")).data())
            .orElseThrow();
    assertEquals(56, poolCred.length());
    assertEquals(56, orderCred.length());
    assertFalse(poolCred.equals(orderCred), "pool and order validators are distinct");

    assertFalse(Boolean.parseBoolean(required(locator, "source_authority_verified")));
    assertFalse(
        Boolean.parseBoolean(required(locator, "official_api_authoritative_for_contracts")));
    assertFalse(Boolean.parseBoolean(required(locator, "decoder_registered")));
    assertFalse(Boolean.parseBoolean(required(locator, "public_coverage_verified")));
    assertThrows(IllegalArgumentException.class, () -> Dex.valueOf("VYFINANCE"));
  }

  private static BigInteger dataInt(PlutusData data) {
    return assertInstanceOf(PlutusData.DataInt.class, data).value();
  }

  private static void assertOrderDatumShape(Fixture order) {
    PlutusData.Constr top =
        assertInstanceOf(PlutusData.Constr.class, PlutusData.decode(order.inlineDatum()));
    assertArrayEquals(
        hex(order.properties(), "expected_order_bytes"),
        assertInstanceOf(PlutusData.DataBytes.class, top.fields().get(0)).bytes(),
        order.resource());
    PlutusData.Constr action = assertInstanceOf(PlutusData.Constr.class, top.fields().get(1));
    assertEquals(
        Integer.parseInt(required(order.properties(), "expected_action_constructor")),
        action.alternative(),
        order.resource());
    assertEquals(
        Integer.parseInt(required(order.properties(), "expected_action_fields")),
        action.fields().size(),
        order.resource());
    assertEquals(
        bigInt(order.properties(), "expected_action_int"),
        dataInt(action.fields().get(0)),
        order.resource());
  }

  private static List<Fixture> loadLedgerSeeds() {
    return List.of(load(POOL), load(ORDER), load(ORDER_ADA_USDA));
  }

  private static Fixture load(String resource) {
    Properties p = loadProperties(resource);
    String txId = required(p, "tx_id");
    long outputIndex = Long.parseLong(required(p, "output_index"));
    return new Fixture(
        resource,
        txId + "#" + outputIndex,
        required(p, "surface"),
        required(p, "api_pair"),
        required(p, "api_units_pair"),
        required(p, "api_pool_validator_utxo_address"),
        required(p, "api_order_validator_utxo_address"),
        required(p, "address"),
        p.getProperty("stake_address", "").trim(),
        hex(p, "payment_credential"),
        Long.parseLong(required(p, "coin")),
        hex(p, "datum_hash"),
        Boolean.parseBoolean(required(p, "datum_info_available")),
        Boolean.parseBoolean(required(p, "inline_datum_present")),
        Boolean.parseBoolean(required(p, "reference_script_present")),
        Boolean.parseBoolean(required(p, "is_spent")),
        Long.parseLong(required(p, "block_no")),
        Long.parseLong(required(p, "slot")),
        Long.parseLong(required(p, "tx_timestamp")),
        Integer.parseInt(required(p, "expected_top_constructor")),
        Integer.parseInt(required(p, "expected_top_fields")),
        hex(p, "inline_datum"),
        p);
  }

  private static Properties loadProperties(String resource) {
    Properties p = new Properties();
    try (InputStream in = VyFinanceFixtureSeedTest.class.getResourceAsStream(resource)) {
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

  private static BigInteger bigInt(Properties p, String key) {
    return new BigInteger(required(p, key));
  }

  private static String property(Properties p, String key) {
    String value = p.getProperty(key);
    if (value == null) {
      throw new IllegalStateException("missing " + key);
    }
    return value.trim();
  }

  private static String required(Properties p, String key) {
    String value = p.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("missing " + key);
    }
    return value.trim();
  }

  private record Fixture(
      String resource,
      String ref,
      String surface,
      String apiPair,
      String apiUnitsPair,
      String apiPoolAddress,
      String apiOrderAddress,
      String address,
      String stakeAddress,
      byte[] paymentCredential,
      long coin,
      byte[] datumHash,
      boolean datumInfoAvailable,
      boolean inlineDatumPresent,
      boolean referenceScriptPresent,
      boolean isSpent,
      long blockNo,
      long slot,
      long txTimestamp,
      int expectedTopConstructor,
      int expectedTopFields,
      byte[] inlineDatum,
      Properties properties) {
    String paymentCredentialHex() {
      return HEX.formatHex(paymentCredential);
    }
  }
}
