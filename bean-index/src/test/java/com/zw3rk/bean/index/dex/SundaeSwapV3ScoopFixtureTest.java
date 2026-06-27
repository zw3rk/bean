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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** Raw SundaeSwap V3 scoop transaction fixtures used by future transaction-context decoding. */
final class SundaeSwapV3ScoopFixtureTest {

  private static final HexFormat HEX = HexFormat.of();

  @Test
  void rawScoopTransactionCborFixturesDecodeAndCarrySpendRedeemers() {
    assertScoopTx("/dex/sundae-v3/scoops/night-usdm-ecbc.properties");
    assertScoopTx("/dex/sundae-v3/scoops/night-usda-9ecf.properties");
    assertScoopTx("/dex/sundae-v3/scoops/ada-robertkennedy-8b48.properties");
  }

  private static void assertScoopTx(String resource) {
    ScoopTxFixture fixture = load(resource);
    ConwayTx.DecodedTransaction decoded = ConwayTx.decodeTransaction(fixture.txCbor());
    Transaction body = decoded.body();
    WitnessSet wits = decoded.witnessSet();

    assertTrue(decoded.valid(), resource);
    assertEquals(fixture.txId(), HEX.formatHex(body.txId()), resource);
    assertEquals(fixture.expectedInputCount(), body.inputs().size(), resource);
    assertEquals(fixture.expectedOutputCount(), body.outputs().size(), resource);
    assertTrue(
        body.inputs().stream().map(Transaction.Input::toString).anyMatch(fixture.oldPoolRef()::equals),
        resource);
    assertTrue(
        body.inputs().stream()
            .map(Transaction.Input::toString)
            .anyMatch(fixture.consumedOrderRef()::equals),
        resource);

    Transaction.Output newPool = body.outputs().get(0);
    assertEquals(fixture.newPoolRef(), fixture.txId() + "#0", resource);
    assertNotNull(newPool.datum(), resource);
    assertNotNull(newPool.datum().inline(), resource);
    assertEquals(fixture.newPoolCoin(), newPool.value().coin(), resource);
    assertTrue(
        newPool.value().multiAsset().quantities().containsKey(fixture.poolNft()),
        "new pool output carries the pool NFT: " + resource);

    assertEquals(fixture.expectedRedeemerCount(), wits.redeemers().size(), resource);
    List<Integer> spendRedeemers =
        wits.redeemers().stream()
            .filter(r -> r.tag() == WitnessSet.Redeemer.Tag.SPEND)
            .map(WitnessSet.Redeemer::index)
            .sorted()
            .toList();
    assertEquals(fixture.expectedSpendRedeemerIndices(), spendRedeemers, resource);
    assertTrue(
        wits.redeemers().stream()
            .filter(r -> r.tag() == WitnessSet.Redeemer.Tag.SPEND)
            .allMatch(r -> r.redeemerCbor() != null && r.redeemerCbor().length > 0),
        "spend redeemers retain raw plutus data: " + resource);
    assertFalse(wits.plutusV2Scripts().isEmpty(), "scoop carries a V2 script witness: " + resource);
  }

  private static ScoopTxFixture load(String resource) {
    Properties p = new Properties();
    try (InputStream in = SundaeSwapV3ScoopFixtureTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + resource, e);
    }
    return new ScoopTxFixture(
        required(p, "tx_id"),
        required(p, "old_pool_ref"),
        required(p, "new_pool_ref"),
        required(p, "consumed_order_ref"),
        longValue(p, "new_pool_coin"),
        asset(SundaeSwapV3.POOL_POLICY, HEX.parseHex("000de140" + required(p, "pool_id"))),
        intValue(p, "expected_input_count"),
        intValue(p, "expected_output_count"),
        intValue(p, "expected_redeemer_count"),
        intList(p, "expected_spend_redeemer_indices"),
        hex(p, "tx_cbor"));
  }

  private static AssetId asset(byte[] policy, byte[] name) {
    return new AssetId(policy, name);
  }

  private static byte[] hex(Properties p, String key) {
    return HEX.parseHex(required(p, key));
  }

  private static int intValue(Properties p, String key) {
    return Integer.parseInt(required(p, key));
  }

  private static long longValue(Properties p, String key) {
    return Long.parseLong(required(p, key));
  }

  private static List<Integer> intList(Properties p, String key) {
    return Arrays.stream(required(p, key).split(","))
        .map(String::trim)
        .filter(s -> !s.isEmpty())
        .map(Integer::parseInt)
        .sorted()
        .toList();
  }

  private static String required(Properties p, String key) {
    String value = p.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("missing " + key);
    }
    return value.trim();
  }

  private record ScoopTxFixture(
      String txId,
      String oldPoolRef,
      String newPoolRef,
      String consumedOrderRef,
      long newPoolCoin,
      AssetId poolNft,
      int expectedInputCount,
      int expectedOutputCount,
      int expectedRedeemerCount,
      List<Integer> expectedSpendRedeemerIndices,
      byte[] txCbor) {}
}
