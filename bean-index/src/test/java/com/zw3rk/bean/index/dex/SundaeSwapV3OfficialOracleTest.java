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

import com.zw3rk.bean.index.http.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** Offline checks against pinned official SundaeSwap API rows. */
final class SundaeSwapV3OfficialOracleTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final Path OFFICIAL_ORACLE_FIXTURE =
      Path.of("lode/research/dex/oracle-fixtures/sundae-robertkennedy-official-2026-06-29.json");

  @Test
  void officialSundaeOracleMatchesPinnedRobertKennedyPoolAndOrderSpend() throws IOException {
    Properties pool = loadProperties("/dex/sundae-v3/pools/ada-robertkennedy-asymmetric.properties");
    Properties order = loadProperties("/dex/sundae-v3/orders/swap-robertkennedy-8eee.properties");
    Properties scoop = loadProperties("/dex/sundae-v3/scoops/ada-robertkennedy-8b48.properties");

    Map<String, Object> root = asMap(JsonParser.parse(readOfficialOracleFixture()));
    assertEquals("official_sundae_graphql", root.get("source"));
    assertEquals("https://api.sundae.fi/graphql", root.get("endpoint"));
    assertEquals("mainnet", root.get("network"));

    Map<String, Object> data = asMap(asMap(root.get("response")).get("data"));
    Map<String, Object> apiPool = asMap(asMap(data.get("pools")).get("byId"));
    assertEquals(required(pool, "pool_id"), apiPool.get("id"));
    assertEquals("V3", apiPool.get("version"));
    assertEquals(List.of(100L, 10_000L), asList(apiPool.get("bidFee")));
    assertEquals(List.of(30L, 10_000L), asList(apiPool.get("askFee")));
    assertEquals(List.of(0L, 10_000L), asList(apiPool.get("protocolBidFee")));
    assertEquals(List.of(0L, 10_000L), asList(apiPool.get("protocolAskFee")));

    Map<String, Object> assetA = asMap(apiPool.get("assetA"));
    Map<String, Object> assetB = asMap(apiPool.get("assetB"));
    assertEquals("ada.lovelace", assetA.get("id"));
    assertEquals("ADA", assetA.get("ticker"));
    assertEquals(required(pool, "asset_b_policy"), assetB.get("policyId"));
    assertEquals(required(pool, "asset_b_name"), assetB.get("assetNameHex"));
    assertEquals(required(pool, "asset_b_label"), assetB.get("ticker"));

    Map<String, Object> current = asMap(apiPool.get("current"));
    assertTrue(((Number) asMap(current.get("asOf")).get("slot")).longValue() >= longValue(pool, "slot"));
    assertQuantity(current, "quantityA", required(pool, "expected_reserve_a"), "ada.lovelace");
    assertQuantity(
        current,
        "quantityB",
        required(pool, "expected_reserve_b"),
        required(pool, "asset_b_policy") + "." + required(pool, "asset_b_name"));
    assertQuantity(current, "protocolFees", "0", "ada.lovelace");
    assertEquals(
        HEX.formatHex(SundaeSwapV3.POOL_POLICY) + ".0014df10" + required(pool, "pool_id"),
        asMap(asMap(current.get("quantityLP")).get("asset")).get("id"));

    List<Object> spentOutputs = asList(data.get("transactionOutput"));
    assertEquals(1, spentOutputs.size());
    Map<String, Object> spentOrder = asMap(spentOutputs.getFirst());
    String orderRef = required(order, "tx_id") + "#" + required(order, "output_index");
    assertEquals(orderRef, spentOrder.get("id"));
    assertEquals(required(scoop, "tx_id"), spentOrder.get("spentTxHash"));
    assertEquals(required(scoop, "tx_id") + "#0", required(scoop, "new_pool_ref"));
  }

  private static void assertQuantity(
      Map<String, Object> current, String key, String expectedQuantity, String expectedAssetId) {
    Map<String, Object> row = asMap(current.get(key));
    assertEquals(new BigInteger(expectedQuantity).toString(), row.get("quantity"));
    assertEquals(expectedAssetId, asMap(row.get("asset")).get("id"));
  }

  private static Properties loadProperties(String resource) {
    Properties p = new Properties();
    try (InputStream in = SundaeSwapV3OfficialOracleTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + resource, e);
    }
    return p;
  }

  private static String readOfficialOracleFixture() throws IOException {
    for (Path path : List.of(OFFICIAL_ORACLE_FIXTURE, Path.of("..").resolve(OFFICIAL_ORACLE_FIXTURE))) {
      if (Files.exists(path)) {
        return Files.readString(path, StandardCharsets.UTF_8);
      }
    }
    throw new IOException("missing " + OFFICIAL_ORACLE_FIXTURE);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> asMap(Object value) {
    return (Map<String, Object>) value;
  }

  @SuppressWarnings("unchecked")
  private static List<Object> asList(Object value) {
    return (List<Object>) value;
  }

  private static long longValue(Properties p, String key) {
    return Long.parseLong(required(p, key));
  }

  private static String required(Properties p, String key) {
    String value = p.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("missing " + key);
    }
    return value.trim();
  }
}
