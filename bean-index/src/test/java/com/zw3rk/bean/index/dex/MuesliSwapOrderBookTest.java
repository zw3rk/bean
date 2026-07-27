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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.dex.pending.PendingDexOrder;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.Transaction.Value;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** MuesliSwap legacy order-book address recognition without public registration. */
final class MuesliSwapOrderBookTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final MuesliSwapOrderBook DEF = new MuesliSwapOrderBook();
  private static final OrderFixture V1 =
      loadOrder("/dex/muesliswap/orderbook/order-v1-lovelace-76f3.properties");
  private static final OrderFixture V11 =
      loadOrder("/dex/muesliswap/orderbook/order-v1_1-xray-aa39.properties");

  @Test
  void recognizesSourcePinnedV1AndV11OrderCredentials() {
    assertTrue(DEF.isOrderAddress(scriptAddress(V1.paymentCredential())));
    assertTrue(DEF.isOrderAddress(scriptAddress(V11.paymentCredential())));
    assertEquals("v1", DEF.orderVersionOf(scriptAddress(V1.paymentCredential())).orElseThrow());
    assertEquals("v1.1", DEF.orderVersionOf(scriptAddress(V11.paymentCredential())).orElseThrow());

    byte[] wrong = V11.paymentCredential();
    wrong[0] ^= 1;
    assertFalse(DEF.isOrderAddress(scriptAddress(wrong)));
    assertFalse(DEF.isOrderAddress(null));
  }

  @Test
  void openOrderRecognitionDoesNotCreatePoolsOrIntent() {
    assertTrue(DEF.poolIdOf(V11.value()).isEmpty());
    assertTrue(
        DEF.decodeOrderIntent(V1.value(), V1.coin(), null).isEmpty(),
        "V1 seed is hashless and cannot produce a normalized pending intent");
    assertTrue(
        DEF.decodeOrderIntent(V11.value(), V11.coin(), null).isEmpty(),
        "V1.1 seed is hash-only here; fills need spent-order transaction context");
    assertFalse(DEF.isSystemAsset(V11.asset().orElseThrow()));
    assertEquals(new DexDef.Fee(0, 1), DEF.feeOf(null));
  }

  @Test
  void localPendingOrderDetectorKeepsOpenOrdersVisibleButUndecoded() {
    DexRegistry localRegistry = new DexRegistry(List.of(DEF));
    Transaction tx =
        Fixtures.tx(
            0x6D,
            List.of(),
            List.of(
                output(V1, null),
                output(
                    V11, new Transaction.Output.OutputDatum(V11.datumHash().orElseThrow(), null))));

    List<PendingDexOrder> orders =
        new PendingOrderTransactionDetector(localRegistry).detect(tx, "tx-muesli");

    assertEquals(2, orders.size());
    assertEquals(Dex.MUESLISWAP_ORDERBOOK, orders.get(0).dex());
    assertEquals("tx-muesli", orders.get(0).txId());
    assertEquals(0, orders.get(0).outputIndex());
    assertEquals(V1.coin(), orders.get(0).coin());
    assertTrue(orders.get(0).datum().isEmpty());
    assertTrue(orders.get(0).intent().isEmpty());

    assertEquals(Dex.MUESLISWAP_ORDERBOOK, orders.get(1).dex());
    assertEquals(1, orders.get(1).outputIndex());
    assertEquals(V11.coin(), orders.get(1).coin());
    assertEquals(V11.value(), orders.get(1).value());
    assertTrue(orders.get(1).datum().isEmpty(), "hash-only datum is not inline");
    assertTrue(orders.get(1).intent().isEmpty());
  }

  @Test
  void wrongAddressOrderBookOutputsStayInvisibleToDetectorAndEnricher() {
    DexRegistry localRegistry = new DexRegistry(List.of(DEF));
    byte[] wrongV1 = V1.paymentCredential();
    byte[] wrongV11 = V11.paymentCredential();
    wrongV1[0] ^= 1;
    wrongV11[0] ^= 1;
    Transaction tx =
        Fixtures.tx(
            0x70,
            List.of(),
            List.of(
                outputAt(V1, null, wrongV1),
                outputAt(
                    V11,
                    new Transaction.Output.OutputDatum(V11.datumHash().orElseThrow(), null),
                    wrongV11)));

    assertTrue(
        new PendingOrderTransactionDetector(localRegistry).detect(tx, "tx-muesli-wrong").isEmpty());
    assertTrue(
        new PendingOrderTransactionDetector().detect(tx, "tx-muesli-wrong-mainnet").isEmpty());

    IngestBlock block = new IngestBlock(Fixtures.point(901, 0x70), 45, List.of(Fixtures.btx(tx)));
    DexCntEnricher.BlockDexRows rows = new DexCntEnricher(localRegistry).enrich(block);

    assertTrue(rows.pools().isEmpty());
    assertTrue(rows.swaps().isEmpty());
    assertTrue(rows.orderBookFills().isEmpty());
    assertFalse(
        DexRegistry.mainnet().defs().stream().anyMatch(d -> d.dex() == Dex.MUESLISWAP_ORDERBOOK));
  }

  @Test
  void defaultMainnetRegistryStillDoesNotExposeMuesliOrderBook() {
    assertFalse(
        DexRegistry.mainnet().defs().stream().anyMatch(d -> d.dex() == Dex.MUESLISWAP_ORDERBOOK));

    Transaction tx = Fixtures.tx(0x6E, List.of(), List.of(output(V11, null)));

    assertTrue(new PendingOrderTransactionDetector().detect(tx, "tx-mainnet-default").isEmpty());
  }

  @Test
  void localRecognizerAloneDoesNotEmitOrderBookFillRows() {
    DexRegistry localRegistry = new DexRegistry(List.of(DEF));
    Transaction tx =
        Fixtures.tx(
            0x6F,
            List.of(),
            List.of(
                output(V1, null),
                output(
                    V11, new Transaction.Output.OutputDatum(V11.datumHash().orElseThrow(), null))));
    IngestBlock block = new IngestBlock(Fixtures.point(900, 0x6F), 44, List.of(Fixtures.btx(tx)));

    DexCntEnricher.BlockDexRows rows = new DexCntEnricher(localRegistry).enrich(block);

    assertTrue(rows.pools().isEmpty());
    assertTrue(rows.swaps().isEmpty());
    assertTrue(rows.orderBookFills().isEmpty());
  }

  @Test
  void fixtureCredentialsMatchRecognizerConstants() {
    assertArrayEquals(HEX.parseHex(MuesliSwapOrderBook.ORDER_V1_CRED_HEX), V1.paymentCredential());
    assertArrayEquals(
        HEX.parseHex(MuesliSwapOrderBook.ORDER_V1_1_CRED_HEX), V11.paymentCredential());
  }

  private static Transaction.Output output(
      OrderFixture fixture, Transaction.Output.OutputDatum datum) {
    return outputAt(fixture, datum, fixture.paymentCredential());
  }

  private static Transaction.Output outputAt(
      OrderFixture fixture, Transaction.Output.OutputDatum datum, byte[] paymentCredential) {
    return new Transaction.Output(
        scriptAddress(paymentCredential),
        new Value(fixture.coin(), KalxasFixtures.toLedger(fixture.value())),
        0,
        0,
        null,
        datum);
  }

  private static byte[] scriptAddress(byte[] paymentCredential) {
    byte[] address = new byte[29];
    address[0] = 0x71;
    System.arraycopy(paymentCredential, 0, address, 1, paymentCredential.length);
    return address;
  }

  private static OrderFixture loadOrder(String resource) {
    Properties p = load(resource);
    return new OrderFixture(
        Long.parseLong(required(p, "coin")),
        hex(p, "payment_credential"),
        optionalHex(p, "datum_hash"),
        optionalAsset(p, "xray_policy", "xray_name"),
        optionalBigInt(p, "xray_quantity"));
  }

  private static Properties load(String resource) {
    Properties p = new Properties();
    try (InputStream in = MuesliSwapOrderBookTest.class.getResourceAsStream(resource)) {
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

  private static Optional<AssetId> optionalAsset(Properties p, String policyKey, String nameKey) {
    String policy = p.getProperty(policyKey, "").trim();
    String name = p.getProperty(nameKey, "").trim();
    if (policy.isEmpty() && name.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(new AssetId(HEX.parseHex(policy), HEX.parseHex(name)));
  }

  private static Optional<BigInteger> optionalBigInt(Properties p, String key) {
    String value = p.getProperty(key, "").trim();
    return value.isEmpty() ? Optional.empty() : Optional.of(new BigInteger(value));
  }

  private static String required(Properties p, String key) {
    String value = p.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("missing " + key);
    }
    return value.trim();
  }

  private record OrderFixture(
      long coin,
      byte[] paymentCredential,
      Optional<byte[]> datumHash,
      Optional<AssetId> asset,
      Optional<BigInteger> quantity) {
    OrderFixture {
      paymentCredential = paymentCredential.clone();
      datumHash = datumHash.map(byte[]::clone);
    }

    @Override
    public byte[] paymentCredential() {
      return paymentCredential.clone();
    }

    public Optional<byte[]> datumHash() {
      return datumHash.map(byte[]::clone);
    }

    MultiAsset value() {
      if (asset.isEmpty()) {
        return MultiAsset.EMPTY;
      }
      return new MultiAsset(Map.of(asset.orElseThrow(), quantity.orElseThrow()));
    }
  }
}
