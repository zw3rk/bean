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

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.math.BigInteger;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The order-book row contract is separate from AMM pool-state/swap rows. */
final class DexOrderBookFillTest {

  private static final byte[] POLICY_A = policy(0xAA);
  private static final byte[] POLICY_B = policy(0xBB);

  private static byte[] policy(int first) {
    byte[] p = new byte[28];
    p[0] = (byte) first;
    return p;
  }

  @Test
  void rendersGeniusYieldFillWithoutPoolReserveFields() {
    DexOrderBookFill fill =
        new DexOrderBookFill(
            Dex.GENIUSYIELD,
            "ff".repeat(32),
            "aa".repeat(32) + "#0",
            2,
            "v1.1",
            "apply",
            "bb".repeat(32) + "#1",
            Optional.of(new AssetId(POLICY_A, "NIGHT".getBytes(UTF_8))),
            new BigInteger("7219555968259"),
            Optional.of(new AssetId(POLICY_B, "USDA".getBytes(UTF_8))),
            new BigInteger("224013540182"),
            BigInteger.valueOf(12),
            BigInteger.valueOf(34),
            BigInteger.valueOf(56),
            "addr1qxy",
            "cc".repeat(32) + "#3",
            "dd".repeat(32) + "#4",
            "{\"source\":\"oracle\"}",
            13_598_080L,
            11_223_344L);

    String row = DexCntEnricher.orderBookFillRow("mainnet", fill);

    assertTrue(row.contains("\"network\":\"mainnet\""), row);
    assertTrue(row.contains("\"dex\":\"GENIUSYIELD\""), row);
    assertTrue(row.contains("\"tx_id\":\"" + "ff".repeat(32) + "\""), row);
    assertTrue(row.contains("\"order_ref\":\"" + "aa".repeat(32) + "#0\""), row);
    assertTrue(row.contains("\"fill_index\":2"), row);
    assertTrue(row.contains("\"order_version\":\"v1.1\""), row);
    assertTrue(row.contains("\"redeemer_action\":\"apply\""), row);
    assertTrue(row.contains("\"config_ref\":\"" + "bb".repeat(32) + "#1\""), row);
    assertTrue(
        row.contains("\"pair\":\"" + policyAHex() + ".4e49474854|" + policyBHex() + ".55534441\""),
        row);
    assertTrue(row.contains("\"asset_in\":\"" + policyAHex() + ".4e49474854\""), row);
    assertTrue(row.contains("\"amount_in\":7219555968259"), row);
    assertTrue(row.contains("\"asset_out\":\"" + policyBHex() + ".55534441\""), row);
    assertTrue(row.contains("\"amount_out\":224013540182"), row);
    assertTrue(row.contains("\"ada_volume\":0"), row);
    assertTrue(row.contains("\"maker_fee\":12"), row);
    assertTrue(row.contains("\"taker_fee\":34"), row);
    assertTrue(row.contains("\"contained_fee\":56"), row);
    assertTrue(row.contains("\"payout_address\":\"addr1qxy\""), row);
    assertTrue(row.contains("\"oracle_metadata\":\"{\\\"source\\\":\\\"oracle\\\"}\""), row);
    assertFalse(row.contains("\"pool_id\""), row);
    assertFalse(row.contains("\"reserve_a\""), row);
  }

  @Test
  void adaSideSetsAdaVolumeAndCanonicalPairKey() {
    DexOrderBookFill fill =
        new DexOrderBookFill(
            Dex.GENIUSYIELD,
            "ff".repeat(32),
            "aa".repeat(32) + "#0",
            0,
            "v1",
            "apply",
            "",
            Optional.empty(),
            BigInteger.valueOf(6_131_300_006L),
            Optional.of(new AssetId(POLICY_A, "NIGHT".getBytes(UTF_8))),
            new BigInteger("7219555968259"),
            BigInteger.ZERO,
            BigInteger.ZERO,
            BigInteger.ZERO,
            "",
            "",
            "",
            "",
            13_598_080L,
            11_223_344L);

    String row = DexCntEnricher.orderBookFillRow("mainnet", fill);

    assertTrue(row.contains("\"pair\":\"" + policyAHex() + ".4e49474854|ada\""), row);
    assertTrue(row.contains("\"asset_in\":\"lovelace\""), row);
    assertTrue(row.contains("\"ada_volume\":6131300006"), row);
  }

  @Test
  void rendersMuesliSwapOrderBookFillAsSeparateRowFamily() {
    DexOrderBookFill fill =
        new DexOrderBookFill(
            Dex.MUESLISWAP_ORDERBOOK,
            "ee".repeat(32),
            "ab".repeat(32) + "#1",
            1,
            "order-v1.1",
            "match",
            "",
            Optional.of(new AssetId(POLICY_A, "MILK".getBytes(UTF_8))),
            BigInteger.valueOf(50_000_000L),
            Optional.empty(),
            BigInteger.valueOf(12_000_000L),
            BigInteger.ZERO,
            BigInteger.ZERO,
            BigInteger.valueOf(2_000_000L),
            "addr1muesli",
            "cd".repeat(32) + "#0",
            "",
            "",
            13_598_081L,
            11_223_345L);

    String row = DexCntEnricher.orderBookFillRow("mainnet", fill);

    assertTrue(row.contains("\"dex\":\"MUESLISWAP_ORDERBOOK\""), row);
    assertTrue(row.contains("\"order_version\":\"order-v1.1\""), row);
    assertTrue(row.contains("\"redeemer_action\":\"match\""), row);
    assertTrue(row.contains("\"pair\":\"" + policyAHex() + ".4d494c4b|ada\""), row);
    assertTrue(row.contains("\"asset_out\":\"lovelace\""), row);
    assertTrue(row.contains("\"ada_volume\":12000000"), row);
    assertTrue(row.contains("\"contained_fee\":2000000"), row);
    assertFalse(row.contains("\"pool_id\""), row);
    assertFalse(row.contains("\"reserve_a\""), row);
  }

  @Test
  void rejectsNegativeAmounts() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new DexOrderBookFill(
                Dex.GENIUSYIELD,
                "ff".repeat(32),
                "aa".repeat(32) + "#0",
                0,
                "v1",
                "apply",
                "",
                Optional.empty(),
                BigInteger.valueOf(-1),
                Optional.of(new AssetId(POLICY_A, "NIGHT".getBytes(UTF_8))),
                BigInteger.ONE,
                BigInteger.ZERO,
                BigInteger.ZERO,
                BigInteger.ZERO,
                "",
                "",
                "",
                "",
                1,
                1));
  }

  @Test
  void orderBookEnumsDoNotRegisterMainnetCoverageByThemselves() {
    assertFalse(DexRegistry.mainnet().defs().stream().anyMatch(d -> d.dex() == Dex.GENIUSYIELD));
    assertFalse(
        DexRegistry.mainnet().defs().stream().anyMatch(d -> d.dex() == Dex.MUESLISWAP_ORDERBOOK));
  }

  private static String policyAHex() {
    return "aa" + "00".repeat(27);
  }

  private static String policyBHex() {
    return "bb" + "00".repeat(27);
  }
}
