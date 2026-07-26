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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.dex.pending.DexOrderIntent;
import com.zw3rk.bean.dex.pending.PendingDexOrder;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.cnt.Bech32;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** SundaeSwap V3 order-datum decoding for the pending-order path. */
final class SundaeSwapV3OrderDecoderTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final SundaeSwapV3 DEF = new SundaeSwapV3();
  private static final byte[] POOL_ID =
      HEX.parseHex("865c2402b4b4fa28357c91ce0bd0ef409b49cb7a312be852675cf2d5");
  private static final AssetId CHAIRMAN_MEOW =
      asset("eda69ce0f80d0f2ff78892b07fe648ec5bf5375afc1ed545278cb150", "43686169726d616e4d656f77");
  private static final SwapOrderFixture REAL_NIGHT_USDM_ORDER =
      loadSwapOrderFixture("/dex/sundae-v3/orders/swap-night-usdm-11cc.properties");
  private static final SwapOrderFixture REAL_NIGHT_USDA_ORDER =
      loadSwapOrderFixture("/dex/sundae-v3/orders/swap-night-usda-d442.properties");
  private static final NonSwapOrderFixture REAL_DEPOSIT_ORDER =
      loadNonSwapOrderFixture("/dex/sundae-v3/orders/deposit-finalpooltest-7410.properties");
  private static final NonSwapOrderFixture REAL_WITHDRAWAL_ORDER =
      loadNonSwapOrderFixture("/dex/sundae-v3/orders/withdrawal-ed24-898e.properties");
  private static final NonSwapOrderFixture REAL_STRATEGY_ORDER =
      loadNonSwapOrderFixture("/dex/sundae-v3/orders/strategy-78ed-140f.properties");
  private static final NonSwapOrderFixture REAL_DONATION_ORDER =
      loadNonSwapOrderFixture("/dex/sundae-v3/orders/donation-0ced-702a.properties");

  @Test
  void decodesSwapOrderIntentWithSpecificPoolId() {
    byte[] datum =
        orderDatum(
            Optional.of(POOL_ID),
            singleton(Optional.empty(), 5_000_000L),
            singleton(Optional.of(CHAIRMAN_MEOW), 11_000L));

    SundaeSwapV3.SwapOrder order = DEF.decodeSwapOrder(datum).orElseThrow();

    assertEquals(HEX.formatHex(POOL_ID), order.poolId().orElseThrow());
    assertTrue(order.offer().isAda());
    assertEquals(BigInteger.valueOf(5_000_000L), order.offer().amount());
    assertEquals(CHAIRMAN_MEOW, order.minReceived().asset().orElseThrow());
    assertEquals(BigInteger.valueOf(11_000L), order.minReceived().amount());
  }

  @Test
  void decodesSwapOrderIntentWithoutSpecificPoolId() {
    byte[] datum =
        orderDatum(
            Optional.empty(),
            singleton(Optional.of(CHAIRMAN_MEOW), 10_000L),
            singleton(Optional.empty(), 4_000_000L));

    SundaeSwapV3.SwapOrder order = DEF.decodeSwapOrder(datum).orElseThrow();

    assertTrue(order.poolId().isEmpty());
    assertEquals(CHAIRMAN_MEOW, order.offer().asset().orElseThrow());
    assertTrue(order.minReceived().isAda());
  }

  @Test
  void decodesRealConsumedScoopOrderDatumFixtures() {
    assertRealSwapOrder(REAL_NIGHT_USDM_ORDER);
    assertRealSwapOrder(REAL_NIGHT_USDA_ORDER);
  }

  @Test
  void classifiesRealNonSwapOrderDatumFixturesAndKeepsThemOutOfSwapIntent() {
    assertRealNonSwapOrder(REAL_DEPOSIT_ORDER);
    assertRealNonSwapOrder(REAL_WITHDRAWAL_ORDER);
    assertRealNonSwapOrder(REAL_STRATEGY_ORDER);
    assertRealNonSwapOrder(REAL_DONATION_ORDER);
  }

  @Test
  void classifiesSupportedOrderDetailVariantsSeparatelyFromMalformedDatums() {
    byte[] swap =
        orderDatum(
            Optional.of(POOL_ID),
            singleton(Optional.empty(), 5_000_000L),
            singleton(Optional.of(CHAIRMAN_MEOW), 11_000L));

    assertEquals(Optional.of(SundaeSwapV3.OrderKind.SWAP), DEF.classifyOrder(swap));
    assertEquals(
        Optional.of(SundaeSwapV3.OrderKind.STRATEGY), DEF.classifyOrder(nonSwapOrderDatum(0)));
    assertEquals(
        Optional.of(SundaeSwapV3.OrderKind.DEPOSIT), DEF.classifyOrder(nonSwapOrderDatum(2)));
    assertEquals(
        Optional.of(SundaeSwapV3.OrderKind.WITHDRAWAL), DEF.classifyOrder(nonSwapOrderDatum(3)));
    assertEquals(
        Optional.of(SundaeSwapV3.OrderKind.DONATION), DEF.classifyOrder(nonSwapOrderDatum(4)));
    assertEquals(
        Optional.of(SundaeSwapV3.OrderKind.RECORD), DEF.classifyOrder(nonSwapOrderDatum(5)));
    assertEquals(
        Optional.of(SundaeSwapV3.OrderKind.UNKNOWN), DEF.classifyOrder(nonSwapOrderDatum(6)));
    assertEquals(Optional.empty(), DEF.classifyOrder(new byte[] {0x01, 0x02}));
    assertEquals(Optional.empty(), DEF.classifyOrder(orderDatumWithPoolIdLength(27)));
  }

  @Test
  void unsupportedOrderVariantsAndMalformedDatumDecodeToEmpty() {
    assertTrue(DEF.decodeSwapOrder(new byte[] {0x01, 0x02}).isEmpty());
    assertTrue(DEF.decodeSwapOrder(orderDatumWithPoolIdLength(27)).isEmpty());
    assertTrue(
        DEF.decodeSwapOrder(nonSwapOrderDatum(0)).isEmpty(), "Strategy is not a swap intent");
    assertTrue(DEF.decodeSwapOrder(nonSwapOrderDatum(2)).isEmpty(), "Deposit is not a swap intent");
    assertTrue(
        DEF.decodeSwapOrder(nonSwapOrderDatum(3)).isEmpty(), "Withdrawal is not a swap intent");
    assertTrue(
        DEF.decodeSwapOrder(nonSwapOrderDatum(4)).isEmpty(), "Donation is not a swap intent");
    assertTrue(DEF.decodeSwapOrder(nonSwapOrderDatum(5)).isEmpty(), "Record is not a swap intent");
  }

  @Test
  void invalidSingletonValuesDecodeToEmpty() {
    assertTrue(
        DEF.decodeSwapOrder(
                orderDatum(
                    Optional.of(POOL_ID),
                    singleton(Optional.empty(), 0),
                    singleton(Optional.of(CHAIRMAN_MEOW), 1)))
            .isEmpty());
    assertTrue(
        DEF.decodeSwapOrder(
                orderDatum(
                    Optional.of(POOL_ID),
                    singleton(Optional.empty(), 1),
                    singleton(Optional.of(CHAIRMAN_MEOW), 0)))
            .isEmpty());
    assertTrue(
        DEF.decodeSwapOrder(
                orderDatum(
                    Optional.of(POOL_ID),
                    singleton(Optional.empty(), 1),
                    singleton(Optional.empty(), 2)))
            .isEmpty());
  }

  @Test
  void mainnetRegistryDetectsSundaeOrderOutputAfterRegistration() {
    byte[] datum =
        orderDatum(
            Optional.of(POOL_ID),
            singleton(Optional.empty(), 5_000_000L),
            singleton(Optional.of(CHAIRMAN_MEOW), 11_000L));
    byte[] orderAddress = scriptAddr(HEX.parseHex(SundaeSwapV3.ORDER_CRED_HEX));
    Transaction tx =
        Fixtures.tx(
            0x55,
            List.of(),
            List.of(
                Fixtures.datumOut(
                    orderAddress, 7_000_000L, new Transaction.Output.OutputDatum(null, datum))));

    List<PendingDexOrder> orders = new PendingOrderTransactionDetector().detect(tx, "tx-sundae");

    assertEquals(1, orders.size());
    assertEquals(Dex.SUNDAESWAP_V3, orders.get(0).dex());
    assertEquals("tx-sundae", orders.get(0).txId());
    assertArrayEquals(datum, orders.get(0).datum().orElseThrow());
    assertTrue(DEF.decodeSwapOrder(orders.get(0).datum().orElseThrow()).isPresent());
    DexOrderIntent intent = orders.get(0).intent().orElseThrow();
    assertEquals("swap_exact_in", intent.kind());
    assertTrue(intent.offer().isAda());
    assertEquals(CHAIRMAN_MEOW, intent.minimumReceive().asset().orElseThrow());
  }

  @Test
  void pendingOrderDetectorAcceptsRealBaseAndEnterpriseOrderAddresses() {
    byte[] baseAddress = addressBytes(REAL_DEPOSIT_ORDER.address());
    byte[] withdrawalBaseAddress = addressBytes(REAL_WITHDRAWAL_ORDER.address());
    byte[] strategyBaseAddress = addressBytes(REAL_STRATEGY_ORDER.address());
    byte[] enterpriseAddress = addressBytes(REAL_DONATION_ORDER.address());

    assertEquals(57, baseAddress.length, "fixture covers a base address with stake credential");
    assertEquals(57, withdrawalBaseAddress.length, "fixture covers another base order address");
    assertEquals(57, strategyBaseAddress.length, "fixture covers a strategy base order address");
    assertEquals(29, enterpriseAddress.length, "fixture covers an enterprise script address");

    Transaction tx =
        Fixtures.tx(
            0x57,
            List.of(),
            List.of(
                orderOutput(REAL_NIGHT_USDM_ORDER),
                orderOutput(REAL_DEPOSIT_ORDER),
                orderOutput(REAL_WITHDRAWAL_ORDER),
                orderOutput(REAL_STRATEGY_ORDER),
                orderOutput(REAL_DONATION_ORDER)));

    List<PendingDexOrder> orders =
        new PendingOrderTransactionDetector().detect(tx, "tx-sundae-real-addresses");

    assertEquals(5, orders.size());
    assertEquals(Dex.SUNDAESWAP_V3, orders.get(0).dex());
    assertEquals(0, orders.get(0).outputIndex());
    assertEquals(
        REAL_NIGHT_USDM_ORDER.offerAmount(), orders.get(0).intent().orElseThrow().offer().amount());
    assertArrayEquals(REAL_NIGHT_USDM_ORDER.inlineDatum(), orders.get(0).datum().orElseThrow());

    List<NonSwapOrderFixture> nonSwapFixtures =
        List.of(
            REAL_DEPOSIT_ORDER, REAL_WITHDRAWAL_ORDER, REAL_STRATEGY_ORDER, REAL_DONATION_ORDER);
    for (int i = 0; i < nonSwapFixtures.size(); i++) {
      NonSwapOrderFixture fixture = nonSwapFixtures.get(i);
      PendingDexOrder order = orders.get(i + 1);
      assertEquals(i + 1, order.outputIndex());
      assertTrue(
          order.intent().isEmpty(), fixture.expectedKind() + " is detected but not a swap intent");
      assertArrayEquals(fixture.inlineDatum(), order.datum().orElseThrow());
      assertEquals(
          Optional.of(fixture.expectedKind()), DEF.classifyOrder(order.datum().orElseThrow()));
    }
  }

  @Test
  void wrongOrderCredentialIsNotDetected() {
    byte[] wrong = HEX.parseHex(SundaeSwapV3.ORDER_CRED_HEX);
    wrong[0] ^= 1;
    Transaction tx =
        Fixtures.tx(0x56, List.of(), List.of(Fixtures.adaOut(scriptAddr(wrong), 7_000_000L)));

    assertTrue(
        new PendingOrderTransactionDetector(new DexRegistry(List.of(new SundaeSwapV3())))
            .detect(tx, "tx-wrong")
            .isEmpty());
  }

  private static byte[] orderDatum(
      Optional<byte[]> poolId, byte[] offerSingleton, byte[] minReceivedSingleton) {
    CborWriter w = new CborWriter();
    w.writeTag(121).writeArrayHeader(6);
    writePoolIdent(w, poolId);
    writeIgnoredOwner(w);
    w.writeUInt(2_000_000L); // max_protocol_fee, ignored by the swap-intent decoder
    writeIgnoredDestination(w);
    w.writeTag(122).writeArrayHeader(2); // Order.Swap, alternative 1
    w.writeEncoded(offerSingleton).writeEncoded(minReceivedSingleton);
    w.writeUInt(0); // extension, ignored
    return w.toByteArray();
  }

  private static byte[] nonSwapOrderDatum(long orderAlternative) {
    CborWriter w = new CborWriter();
    w.writeTag(121).writeArrayHeader(6);
    writePoolIdent(w, Optional.of(POOL_ID));
    writeIgnoredOwner(w);
    w.writeUInt(2_000_000L);
    writeIgnoredDestination(w);
    writeConstr(w, orderAlternative, 0);
    w.writeUInt(0);
    return w.toByteArray();
  }

  private static byte[] orderDatumWithPoolIdLength(int n) {
    return orderDatum(
        Optional.of(new byte[n]),
        singleton(Optional.empty(), 1),
        singleton(Optional.of(CHAIRMAN_MEOW), 1));
  }

  private static byte[] singleton(Optional<AssetId> asset, long amount) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(3);
    if (asset.isEmpty()) {
      w.writeBytes(new byte[0]).writeBytes(new byte[0]);
    } else {
      w.writeBytes(asset.get().policyId()).writeBytes(asset.get().assetName());
    }
    w.writeUInt(amount);
    return w.toByteArray();
  }

  private static void writePoolIdent(CborWriter w, Optional<byte[]> poolId) {
    if (poolId.isEmpty()) {
      w.writeTag(122).writeArrayHeader(0); // Option.None
    } else {
      w.writeTag(121).writeArrayHeader(1).writeBytes(poolId.get()); // Option.Some
    }
  }

  private static void writeIgnoredOwner(CborWriter w) {
    w.writeTag(121).writeArrayHeader(0);
  }

  private static void writeIgnoredDestination(CborWriter w) {
    w.writeTag(122).writeArrayHeader(0); // Destination.Self
  }

  private static void writeConstr(CborWriter w, long alternative, long fields) {
    if (alternative >= 0 && alternative <= 6) {
      w.writeTag(121 + alternative).writeArrayHeader(fields);
    } else {
      w.writeTag(102).writeArrayHeader(2).writeUInt(alternative).writeArrayHeader(fields);
    }
  }

  private static AssetId asset(String policyHex, String nameHex) {
    return new AssetId(HEX.parseHex(policyHex), HEX.parseHex(nameHex));
  }

  private static void assertRealSwapOrder(SwapOrderFixture fixture) {
    SundaeSwapV3.SwapOrder order = DEF.decodeSwapOrder(fixture.inlineDatum()).orElseThrow();

    assertEquals(Optional.of(fixture.poolId()), order.poolId());
    assertEquals(fixture.offerAsset(), order.offer().asset());
    assertEquals(fixture.offerAmount(), order.offer().amount());
    assertEquals(fixture.minimumReceiveAsset(), order.minReceived().asset());
    assertEquals(fixture.minimumReceiveAmount(), order.minReceived().amount());
  }

  private static void assertRealNonSwapOrder(NonSwapOrderFixture fixture) {
    assertTrue(fixture.ref().contains("#"), "fixture pins the exact output ref");
    assertTrue(fixture.address().startsWith("addr1"), "fixture pins the full order address");
    assertTrue(
        fixture.stakeAddress().isEmpty() || fixture.stakeAddress().startsWith("stake1"),
        "fixture pins the stake address when present");
    assertTrue(fixture.coin() > 0, "fixture pins the order lovelace amount");
    assertTrue(fixture.detailConstructor() != 1, "fixture is a non-swap order detail");
    assertEquals(Optional.of(fixture.expectedKind()), DEF.classifyOrder(fixture.inlineDatum()));
    assertTrue(DEF.decodeSwapOrder(fixture.inlineDatum()).isEmpty());
  }

  private static SwapOrderFixture loadSwapOrderFixture(String resource) {
    Properties p = load(resource);
    return new SwapOrderFixture(
        required(p, "address"),
        Long.parseLong(required(p, "coin")),
        required(p, "pool_id"),
        hex(p, "inline_datum"),
        assetRef(p, "offer"),
        bigInt(p, "offer_amount"),
        assetRef(p, "minimum_receive"),
        bigInt(p, "minimum_receive_amount"));
  }

  private static NonSwapOrderFixture loadNonSwapOrderFixture(String resource) {
    Properties p = load(resource);
    String txId = required(p, "tx_id");
    long outputIndex = Long.parseLong(required(p, "output_index"));
    return new NonSwapOrderFixture(
        txId + "#" + outputIndex,
        required(p, "address"),
        optional(p, "stake_address"),
        Long.parseLong(required(p, "coin")),
        Integer.parseInt(required(p, "detail_constructor")),
        SundaeSwapV3.OrderKind.valueOf(required(p, "expected_kind")),
        hex(p, "inline_datum"));
  }

  private static Transaction.Output orderOutput(SwapOrderFixture fixture) {
    return Fixtures.datumOut(
        addressBytes(fixture.address()),
        fixture.coin(),
        new Transaction.Output.OutputDatum(null, fixture.inlineDatum()));
  }

  private static Transaction.Output orderOutput(NonSwapOrderFixture fixture) {
    return Fixtures.datumOut(
        addressBytes(fixture.address()),
        fixture.coin(),
        new Transaction.Output.OutputDatum(null, fixture.inlineDatum()));
  }

  private static byte[] addressBytes(String address) {
    return Bech32.decode(address).data();
  }

  private static Properties load(String resource) {
    Properties p = new Properties();
    try (InputStream in = SundaeSwapV3OrderDecoderTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + resource, e);
    }
    return p;
  }

  private static Optional<AssetId> assetRef(Properties p, String prefix) {
    String policy = p.getProperty(prefix + "_policy", "").trim();
    String name = p.getProperty(prefix + "_name", "").trim();
    if (policy.isEmpty() && name.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(asset(policy, name));
  }

  private static byte[] hex(Properties p, String key) {
    return HEX.parseHex(required(p, key));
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

  private static String optional(Properties p, String key) {
    return p.getProperty(key, "").trim();
  }

  private static byte[] scriptAddr(byte[] cred) {
    byte[] addr = new byte[29];
    addr[0] = 0x71;
    System.arraycopy(cred, 0, addr, 1, 28);
    return addr;
  }

  private record SwapOrderFixture(
      String address,
      long coin,
      String poolId,
      byte[] inlineDatum,
      Optional<AssetId> offerAsset,
      BigInteger offerAmount,
      Optional<AssetId> minimumReceiveAsset,
      BigInteger minimumReceiveAmount) {}

  private record NonSwapOrderFixture(
      String ref,
      String address,
      String stakeAddress,
      long coin,
      int detailConstructor,
      SundaeSwapV3.OrderKind expectedKind,
      byte[] inlineDatum) {}
}
