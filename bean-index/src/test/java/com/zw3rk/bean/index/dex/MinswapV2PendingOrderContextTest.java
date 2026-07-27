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
import com.zw3rk.bean.dex.pending.DexOrderIntent;
import com.zw3rk.bean.dex.pending.DexOrderRegistry;
import com.zw3rk.bean.dex.pending.MinswapV2PoolPair;
import com.zw3rk.bean.dex.pending.MinswapV2PoolPairContext;
import com.zw3rk.bean.dex.pending.PendingDexOrder;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.index.cnt.Bech32;
import com.zw3rk.bean.index.cnt.PlutusData;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** Minswap V2 pending-order intent remains order-visible but context-gated. */
final class MinswapV2PendingOrderContextTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final String ORDER = "/dex/minswap-v2/orders/swap-ethereum-ada-5097.properties";
  private static final String POOL = "/dex/minswap-v2/pools/ada-ethereum-8269.properties";

  @Test
  void orderOnlyPendingDetectorKeepsMinswapV2IntentFailClosed() {
    OrderFixture order = orderFixture();
    Transaction tx = transactionWithOrder(order, orderOutput(order));

    List<PendingDexOrder> detected = new PendingOrderTransactionDetector().detect(tx, order.txId());

    assertEquals(1, detected.size());
    assertEquals(Dex.MINSWAP_V2, detected.getFirst().dex());
    assertEquals(order.outputIndex(), detected.getFirst().outputIndex());
    assertEquals(order.coin(), detected.getFirst().coin());
    assertArrayEquals(order.inlineDatum(), detected.getFirst().datum().orElseThrow());
    assertTrue(
        detected.getFirst().intent().isEmpty(),
        "order-only V2 detection must not guess asset labels without trusted pool-pair context");
  }

  @Test
  void trustedPoolPairContextResolvesV2SwapExactInLabels() {
    OrderFixture order = orderFixture();
    PoolFixture poolFixture = poolFixture();
    PoolState pool = decodePool(poolFixture);
    MinswapV2PoolPair pair = pairFromPool(pool);
    Transaction tx = transactionWithOrder(order, orderOutput(order));

    List<PendingDexOrder> detected =
        new PendingOrderTransactionDetector(
                DexOrderRegistry.mainnet(
                    lpAsset -> {
                      assertEquals(order.lpAsset(), lpAsset);
                      return MinswapV2PoolPairContext.current(pair);
                    }))
            .detect(tx, order.txId());

    assertEquals(1, detected.size());
    assertEquals(Dex.MINSWAP_V2, detected.getFirst().dex());
    assertEquals(order.outputIndex(), detected.getFirst().outputIndex());
    assertArrayEquals(order.inlineDatum(), detected.getFirst().datum().orElseThrow());
    DexOrderIntent intent = detected.getFirst().intent().orElseThrow();
    assertEquals("swap_exact_in", intent.kind());
    assertEquals(Optional.of(poolFixture.poolId()), intent.poolId());
    assertEquals(order.direction(), intent.direction().orElseThrow());
    assertEquals(order.offerAsset(), assetLabel(intent.offer()));
    assertEquals(order.offerAmount(), intent.offer().amount());
    assertEquals(order.minimumReceiveAsset(), assetLabel(intent.minimumReceive()));
    assertEquals(order.minimumReceiveAmount(), intent.minimumReceive().amount());

  }

  @Test
  void networkRegistryCanCarryTrustedV2PoolPairContextOnMainnetOnly() {
    OrderFixture order = orderFixture();
    MinswapV2PoolPair pair = pairFromPool(decodePool(poolFixture()));
    Transaction tx = transactionWithOrder(order, orderOutput(order));

    DexRegistry mainnet =
        DexRegistry.forNetwork("mainnet", ignored -> MinswapV2PoolPairContext.current(pair));
    List<PendingDexOrder> mainnetOrders =
        new PendingOrderTransactionDetector(mainnet).detect(tx, order.txId());
    assertEquals(1, mainnetOrders.size());
    assertTrue(mainnetOrders.getFirst().intent().isPresent());

    DexRegistry preview =
        DexRegistry.forNetwork("preview", ignored -> MinswapV2PoolPairContext.current(pair));
    assertTrue(new PendingOrderTransactionDetector(preview).detect(tx, order.txId()).isEmpty());
  }

  @Test
  void nonCurrentPoolPairContextKeepsVisibleOrderWithoutIntent() {
    OrderFixture order = orderFixture();
    MinswapV2PoolPair pair = pairFromPool(decodePool(poolFixture()));
    Transaction tx = transactionWithOrder(order, orderOutput(order));
    Map<String, MinswapV2PoolPairContext> contexts =
        Map.of(
            "missing",
            MinswapV2PoolPairContext.missing(),
            "ambiguous",
            MinswapV2PoolPairContext.ambiguous(),
            "stale",
            MinswapV2PoolPairContext.stale(pair),
            "hash-only",
            MinswapV2PoolPairContext.hashOnly());

    for (Map.Entry<String, MinswapV2PoolPairContext> entry : contexts.entrySet()) {
      List<PendingDexOrder> detected =
          new PendingOrderTransactionDetector(DexOrderRegistry.mainnet(ignored -> entry.getValue()))
              .detect(tx, order.txId());

      assertEquals(1, detected.size(), entry.getKey());
      assertEquals(Dex.MINSWAP_V2, detected.getFirst().dex(), entry.getKey());
      assertArrayEquals(
          order.inlineDatum(), detected.getFirst().datum().orElseThrow(), entry.getKey());
      assertTrue(detected.getFirst().intent().isEmpty(), entry.getKey());
    }
  }

  @Test
  void hashOnlyOrderDatumKeepsVisibleOrderWithoutIntentEvenWithCurrentContext() {
    OrderFixture order = orderFixture();
    MinswapV2PoolPair pair = pairFromPool(decodePool(poolFixture()));
    Transaction tx =
        transactionWithOrder(
            order, orderOutput(order, new Transaction.Output.OutputDatum(order.datumHash(), null)));

    List<PendingDexOrder> detected =
        new PendingOrderTransactionDetector(
                DexOrderRegistry.mainnet(ignored -> MinswapV2PoolPairContext.current(pair)))
            .detect(tx, order.txId());

    assertEquals(1, detected.size());
    assertTrue(detected.getFirst().datum().isEmpty(), "hash-only datum is not inline");
    assertTrue(detected.getFirst().intent().isEmpty(), "hash-only order cannot decode intent");
  }

  @Test
  void fixturesPinTheSameLpAssetAndExpectedLiveSchemaShape() {
    OrderFixture order = orderFixture();
    PoolFixture pool = poolFixture();
    MinswapV2Order parsed = parseOrder(order.inlineDatum()).orElseThrow();

    assertEquals(pool.lpAsset(), parsed.lpAsset(), "order lpAsset binds to the trusted pool pair");
    assertEquals(order.lpAsset(), parsed.lpAsset());
    assertEquals(order.stepConstructor(), parsed.stepConstructor());
    assertEquals(order.swapAmountOptionConstructor(), parsed.swapAmountOptionConstructor());
    assertFalse(parsed.aToB(), "fixture is Ethereum -> ADA, so a_to_b_direction is false");
    assertEquals(order.offerAmount(), parsed.offerAmount());
    assertEquals(order.minimumReceiveAmount(), parsed.minimumReceiveAmount());
    assertEquals(order.maxBatcherFee(), parsed.maxBatcherFee());
    assertFalse(parsed.killable());
  }

  private static PoolState decodePool(PoolFixture fixture) {
    PoolState pool =
        new MinswapV2()
            .decodePool(
                fixture.value(),
                fixture.coin(),
                fixture.inlineDatum(),
                addressBytes(fixture.address()),
                0,
                fixture.blockNo(),
                fixture.txId())
            .orElseThrow();
    assertEquals(Dex.MINSWAP_V2, pool.dex());
    assertEquals(fixture.poolId(), pool.poolId());
    assertEquals(fixture.assetA(), assetLabel(pool.assetA()));
    assertEquals(fixture.assetB(), assetLabel(pool.assetB()));
    return pool;
  }

  private static MinswapV2PoolPair pairFromPool(PoolState pool) {
    return new MinswapV2PoolPair(
        pool.poolId(),
        new AssetId(MinswapV2.AUTHEN_POLICY, HEX.parseHex(pool.poolId())),
        pool.assetA(),
        pool.assetB());
  }

  private static Optional<MinswapV2Order> parseOrder(byte[] inlineDatum) {
    try {
      if (!(PlutusData.decode(inlineDatum) instanceof PlutusData.Constr datum)
          || datum.alternative() != 0
          || datum.fields().size() != 9
          || !(datum.fields().get(6) instanceof PlutusData.Constr step)
          || step.fields().size() != 4
          || step.alternative() != 0
          || !(step.fields().get(1) instanceof PlutusData.Constr amountOption)
          || amountOption.alternative() != 0
          || amountOption.fields().size() != 1) {
        return Optional.empty();
      }
      Optional<AssetId> lpAsset = asset(datum.fields().get(5));
      Optional<Boolean> direction = bool(step.fields().get(0));
      Optional<BigInteger> offerAmount = integer(amountOption.fields().getFirst());
      Optional<BigInteger> minReceive = integer(step.fields().get(2));
      Optional<Boolean> killable = bool(step.fields().get(3));
      Optional<BigInteger> maxBatcherFee = integer(datum.fields().get(7));
      if (lpAsset.isEmpty()
          || direction.isEmpty()
          || offerAmount.isEmpty()
          || minReceive.isEmpty()
          || killable.isEmpty()
          || maxBatcherFee.isEmpty()) {
        return Optional.empty();
      }
      return Optional.of(
          new MinswapV2Order(
              lpAsset.get(),
              direction.get(),
              offerAmount.get(),
              minReceive.get(),
              killable.get(),
              maxBatcherFee.get(),
              step.alternative(),
              amountOption.alternative()));
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  private static Optional<AssetId> asset(PlutusData data) {
    if (!(data instanceof PlutusData.Constr c) || c.alternative() != 0 || c.fields().size() != 2) {
      return Optional.empty();
    }
    if (!(c.fields().get(0) instanceof PlutusData.DataBytes policy)
        || !(c.fields().get(1) instanceof PlutusData.DataBytes name)
        || policy.bytes().length != 28
        || name.bytes().length > 32) {
      return Optional.empty();
    }
    return Optional.of(new AssetId(policy.bytes(), name.bytes()));
  }

  private static Optional<Boolean> bool(PlutusData data) {
    if (!(data instanceof PlutusData.Constr c) || !c.fields().isEmpty()) {
      return Optional.empty();
    }
    if (c.alternative() == 0) {
      return Optional.of(false);
    }
    if (c.alternative() == 1) {
      return Optional.of(true);
    }
    return Optional.empty();
  }

  private static Optional<BigInteger> integer(PlutusData data) {
    return data instanceof PlutusData.DataInt i ? Optional.of(i.value()) : Optional.empty();
  }

  private static String assetLabel(DexOrderIntent.AssetAmount amount) {
    return assetLabel(amount.asset());
  }

  private static String assetLabel(Optional<AssetId> asset) {
    return asset.map(AssetId::toString).orElse("lovelace");
  }

  private static Transaction.Output orderOutput(OrderFixture fixture) {
    return orderOutput(fixture, new Transaction.Output.OutputDatum(null, fixture.inlineDatum()));
  }

  private static Transaction.Output orderOutput(
      OrderFixture fixture, Transaction.Output.OutputDatum datum) {
    return new Transaction.Output(
        addressBytes(fixture.address()),
        new Transaction.Value(
            fixture.coin(), KalxasFixtures.toLedger(fixture.value())),
        0,
        0,
        null,
        datum);
  }

  private static Transaction transactionWithOrder(
      OrderFixture fixture, Transaction.Output orderOutput) {
    List<Transaction.Output> outputs = new ArrayList<>();
    for (int i = 0; i < fixture.outputIndex(); i++) {
      outputs.add(dummyOutput(i));
    }
    outputs.add(orderOutput);
    return new Transaction(HEX.parseHex(fixture.txId()), List.of(), outputs, 0L);
  }

  private static Transaction.Output dummyOutput(int n) {
    byte[] address = new byte[29];
    address[0] = 0x71;
    address[1] = (byte) (0x40 + n);
    return new Transaction.Output(
        address,
        new Transaction.Value(
            1_000_000L, KalxasFixtures.toLedger(MultiAsset.EMPTY)),
        0,
        0,
        null,
        null);
  }

  private static byte[] addressBytes(String bech32) {
    return Bech32.decode(bech32).data();
  }

  private static Properties load(String resource) {
    Properties p = new Properties();
    try (InputStream in = MinswapV2PendingOrderContextTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalArgumentException("missing fixture " + resource);
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("failed to load " + resource, e);
    }
    return p;
  }

  private static OrderFixture orderFixture() {
    return new OrderFixture(load(ORDER));
  }

  private static PoolFixture poolFixture() {
    return new PoolFixture(load(POOL));
  }

  private static String required(Properties p, String key) {
    String value = p.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException("missing property " + key);
    }
    return value.trim();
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

  private static BigInteger bigInt(Properties p, String key) {
    return new BigInteger(required(p, key));
  }

  private static AssetId asset(Properties p, String policyKey, String nameKey) {
    return new AssetId(hex(p, policyKey), hex(p, nameKey));
  }

  private static MultiAsset multiAsset(Map<AssetId, BigInteger> quantities) {
    return new MultiAsset(new LinkedHashMap<>(quantities));
  }

  private record MinswapV2Order(
      AssetId lpAsset,
      boolean aToB,
      BigInteger offerAmount,
      BigInteger minimumReceiveAmount,
      boolean killable,
      BigInteger maxBatcherFee,
      long stepConstructor,
      long swapAmountOptionConstructor) {}

  private record OrderFixture(Properties properties) {
    String txId() {
      return required(properties, "tx_id");
    }

    int outputIndex() {
      return intValue(properties, "output_index");
    }

    String address() {
      return required(properties, "address");
    }

    long coin() {
      return longValue(properties, "coin");
    }

    byte[] inlineDatum() {
      return hex(properties, "inline_datum");
    }

    byte[] datumHash() {
      return hex(properties, "datum_hash");
    }

    AssetId lpAsset() {
      return asset(properties, "lp_policy", "lp_name");
    }

    long stepConstructor() {
      return longValue(properties, "step_constructor");
    }

    long swapAmountOptionConstructor() {
      return longValue(properties, "swap_amount_option_constructor");
    }

    String direction() {
      return required(properties, "direction");
    }

    String offerAsset() {
      return required(properties, "offer_asset");
    }

    BigInteger offerAmount() {
      return bigInt(properties, "offer_amount");
    }

    String minimumReceiveAsset() {
      return required(properties, "minimum_receive_asset");
    }

    BigInteger minimumReceiveAmount() {
      return bigInt(properties, "minimum_receive_amount");
    }

    BigInteger maxBatcherFee() {
      return bigInt(properties, "max_batcher_fee");
    }

    MultiAsset value() {
      return multiAsset(Map.of(asset(properties, "offer_policy", "offer_name"), offerAmount()));
    }
  }

  private record PoolFixture(Properties properties) {
    String txId() {
      return required(properties, "tx_id");
    }

    String address() {
      return required(properties, "address");
    }

    long coin() {
      return longValue(properties, "coin");
    }

    long blockNo() {
      return longValue(properties, "block_no");
    }

    byte[] inlineDatum() {
      return hex(properties, "inline_datum");
    }

    String poolId() {
      return required(properties, "pool_id");
    }

    AssetId lpAsset() {
      return asset(properties, "lp_policy", "lp_name");
    }

    String assetA() {
      return required(properties, "asset_a");
    }

    String assetB() {
      return required(properties, "asset_b");
    }

    MultiAsset value() {
      return multiAsset(
          Map.of(
              asset(properties, "pool_nft_policy", "pool_nft_name"),
              bigInt(properties, "pool_nft_quantity"),
              lpAsset(),
              bigInt(properties, "lp_quantity"),
              asset(properties, "asset_b_policy", "asset_b_name"),
              bigInt(properties, "asset_b_quantity")));
    }
  }
}
