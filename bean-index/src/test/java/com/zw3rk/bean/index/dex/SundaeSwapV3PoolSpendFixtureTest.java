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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex.MetadataEntry;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.OutputRef;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.ScriptEntry;
import com.zw3rk.bean.index.TxRecord;
import com.zw3rk.bean.index.cnt.Bech32;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** Real SundaeSwap V3 non-swap pool-spend fixtures must stay out of swap export. */
final class SundaeSwapV3PoolSpendFixtureTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final SundaeSwapV3 DEF = new SundaeSwapV3();
  private static final SundaeSwapV3TradeDecoder TRADE_DECODER = new SundaeSwapV3TradeDecoder();
  private static final SundaeSwapV3ContextTradeDecoder CONTEXT_DECODER =
      new SundaeSwapV3ContextTradeDecoder();
  private static final List<String> RESOURCES =
      List.of(
          "/dex/sundae-v3/pool-spends/deposit-btn-c348.properties",
          "/dex/sundae-v3/pool-spends/deposit-accio-5adc.properties",
          "/dex/sundae-v3/pool-spends/withdrawal-night-18db.properties");

  @Test
  void rawNonSwapPoolSpendTransactionCborFixturesDecodeAndCarryExpectedRefs() {
    for (String resource : RESOURCES) {
      PoolSpendFixture f = load(resource);
      ConwayTx.DecodedTransaction decoded = ConwayTx.decodeTransaction(f.txCbor());
      Transaction tx = decoded.body();
      WitnessSet wits = decoded.witnessSet();

      assertTrue(decoded.valid(), resource);
      assertEquals(f.txId(), HEX.formatHex(tx.txId()), resource);
      assertEquals(f.expectedInputCount(), tx.inputs().size(), resource);
      assertEquals(f.expectedOutputCount(), tx.outputs().size(), resource);
      assertTrue(
          tx.inputs().stream().map(Transaction.Input::toString).anyMatch(f.oldPoolRef()::equals),
          resource);
      assertTrue(
          tx.inputs().stream().map(Transaction.Input::toString).anyMatch(f.orderRef()::equals),
          resource);

      Transaction.Output newPool = tx.outputs().get(0);
      assertEquals(f.newPoolRef(), f.txId() + "#0", resource);
      assertEquals(f.newPoolCoin(), newPool.value().coin(), resource);
      assertArrayEquals(addressBytes(f.newPoolAddress()), newPool.address(), resource);
      assertNotNull(newPool.datum(), resource);
      assertArrayEquals(f.newPoolDatum(), newPool.datum().inline(), resource);
      assertArrayEquals(HEX.parseHex(f.newPoolDatumHash()), Blake2b.hash256(f.newPoolDatum()));
      assertTrue(
          newPool
              .value()
              .multiAsset()
              .quantities()
              .containsKey(KalxasFixtures.toLedger(f.poolNft())),
          "new pool output carries the pool NFT: " + resource);

      List<WitnessSet.Redeemer> spendRedeemers =
          wits.redeemers().stream().filter(r -> r.tag() == WitnessSet.Redeemer.Tag.SPEND).toList();
      assertTrue(spendRedeemers.size() >= 2, "pool and order spend redeemers exist: " + resource);
      assertTrue(
          spendRedeemers.stream()
              .allMatch(r -> r.redeemerCbor() != null && r.redeemerCbor().length > 0),
          "spend redeemers retain raw plutus data: " + resource);
      assertFalse(wits.plutusV2Scripts().isEmpty(), "pool spend carries a V2 script: " + resource);
    }
  }

  @Test
  void consumedOrderDatumsAreRecognizedNonSwapKindsAndNotSwapIntents() {
    for (String resource : RESOURCES) {
      PoolSpendFixture f = load(resource);

      assertTrue(f.orderDetailConstructor() != 1, resource);
      assertEquals(Optional.of(f.expectedOrderKind()), DEF.classifyOrder(f.orderDatum()), resource);
      assertTrue(DEF.decodeSwapOrder(f.orderDatum()).isEmpty(), resource);
    }
  }

  @Test
  void nonSwapPoolSpendsHaveSameSignReserveDeltasAndDoNotReconstructTrades() {
    for (String resource : RESOURCES) {
      PoolSpendFixture f = load(resource);
      Transaction tx = ConwayTx.decodeTransaction(f.txCbor()).body();
      PoolState previous = f.previousPool();
      PoolState current = f.currentPool(tx);

      assertEquals(f.expectedDeltaA(), current.reserveA().subtract(previous.reserveA()), resource);
      assertEquals(f.expectedDeltaB(), current.reserveB().subtract(previous.reserveB()), resource);
      assertTrue(f.expectedDeltaA().signum() != 0, resource);
      assertEquals(
          f.expectedDeltaA().signum(),
          f.expectedDeltaB().signum(),
          "deposit/withdrawal reserve movement must be same-sign: " + resource);
      assertTrue(Swaps.fromDelta(previous, current).isEmpty(), resource);
      assertTrue(
          TRADE_DECODER
              .decodeConsumedOrders(
                  f.slot(),
                  f.blockNo(),
                  tx,
                  LedgerTransactionProjection.fromEraNeutralStandalone(f.txCbor()),
                  previous,
                  List.of(new SundaeSwapV3TradeDecoder.ConsumedOrder(f.orderRef(), f.orderDatum())))
              .isEmpty(),
          resource);
    }
  }

  @Test
  void contextTradeDecoderAndTrackerDoNotEmitSwapsForRealNonSwapPoolSpends() {
    for (String resource : RESOURCES) {
      PoolSpendFixture f = load(resource);
      Transaction tx = ConwayTx.decodeTransaction(f.txCbor()).body();
      QueryIndex index = f.index();

      assertTrue(
          CONTEXT_DECODER
              .decode(
                  f.slot(),
                  f.blockNo(),
                  tx,
                  LedgerTransactionProjection.fromEraNeutralStandalone(f.txCbor()),
                  index)
              .isEmpty(),
          resource);

      DexTradeTracker tracker =
          new DexTradeTracker(
              new DexRegistry(List.of(new SundaeSwapV3())),
              8,
              index,
              DexTransactionContextTradeDecoders.sundaeSwapV3());
      tracker.apply(f.block(tx));

      assertTrue(tracker.pairs().isEmpty(), resource);
    }
  }

  @Test
  void exportEnricherKeepsRealNonSwapPoolSpendsOutOfSwapRows() {
    for (String resource : RESOURCES) {
      PoolSpendFixture f = load(resource);
      Transaction tx = ConwayTx.decodeTransaction(f.txCbor()).body();
      DexCntEnricher enricher =
          new DexCntEnricher(
              new DexRegistry(List.of(new SundaeSwapV3())),
              f.index(),
              DexTransactionContextTradeDecoders.sundaeSwapV3());

      DexCntEnricher.BlockDexRows rows = enricher.enrich(f.block(tx));

      assertEquals(1, rows.pools().size(), resource);
      PoolState pool = rows.pools().getFirst();
      assertEquals(Dex.SUNDAESWAP_V3, pool.dex(), resource);
      assertEquals(f.poolId(), pool.poolId(), resource);
      assertEquals(f.newExpectedReserveA(), pool.reserveA(), resource);
      assertEquals(f.newExpectedReserveB(), pool.reserveB(), resource);
      assertTrue(
          rows.swaps().isEmpty(), "non-swap pool spend must not export swap rows: " + resource);
      assertTrue(
          rows.orderBookFills().isEmpty(),
          "non-swap pool spend must not export order-book fill rows: " + resource);
    }
  }

  private static PoolSpendFixture load(String resource) {
    Properties p = new Properties();
    try (InputStream in = SundaeSwapV3PoolSpendFixtureTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + resource, e);
    }
    return new PoolSpendFixture(
        resource,
        required(p, "tx_id"),
        required(p, "block_hash"),
        longValue(p, "slot"),
        longValue(p, "block_no"),
        intValue(p, "expected_input_count"),
        intValue(p, "expected_output_count"),
        required(p, "pool_id"),
        asset(SundaeSwapV3.POOL_POLICY, hex(p, "pool_nft_name")),
        assetRef(p, "asset_a"),
        assetRef(p, "asset_b"),
        required(p, "old_pool_ref"),
        required(p, "old_pool_address"),
        longValue(p, "old_pool_coin"),
        required(p, "old_pool_datum_hash"),
        hex(p, "old_pool_datum"),
        bigInt(p, "old_asset_b_quantity"),
        bigInt(p, "old_expected_reserve_a"),
        bigInt(p, "old_expected_reserve_b"),
        required(p, "new_pool_ref"),
        required(p, "new_pool_address"),
        longValue(p, "new_pool_coin"),
        required(p, "new_pool_datum_hash"),
        hex(p, "new_pool_datum"),
        bigInt(p, "new_asset_b_quantity"),
        bigInt(p, "new_expected_reserve_a"),
        bigInt(p, "new_expected_reserve_b"),
        bigInt(p, "expected_delta_a"),
        bigInt(p, "expected_delta_b"),
        intValue(p, "bid_fee"),
        intValue(p, "ask_fee"),
        required(p, "order_ref"),
        required(p, "order_address"),
        longValue(p, "order_coin"),
        required(p, "order_datum_hash"),
        hex(p, "order_datum"),
        intValue(p, "order_detail_constructor"),
        SundaeSwapV3.OrderKind.valueOf(required(p, "expected_order_kind")),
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

  private static byte[] addressBytes(String address) {
    return Bech32.decode(address).data();
  }

  private static OutputRef ref(String value) {
    int split = value.indexOf('#');
    if (split < 0) {
      throw new IllegalArgumentException("bad output ref " + value);
    }
    return new OutputRef(
        HEX.parseHex(value.substring(0, split)), Long.parseLong(value.substring(split + 1)));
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

  private static String required(Properties p, String key) {
    String value = p.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("missing " + key);
    }
    return value.trim();
  }

  private record PoolSpendFixture(
      String resource,
      String txId,
      String blockHash,
      long slot,
      long blockNo,
      int expectedInputCount,
      int expectedOutputCount,
      String poolId,
      AssetId poolNft,
      Optional<AssetId> assetA,
      Optional<AssetId> assetB,
      String oldPoolRef,
      String oldPoolAddress,
      long oldPoolCoin,
      String oldPoolDatumHash,
      byte[] oldPoolDatum,
      BigInteger oldAssetBQuantity,
      BigInteger oldExpectedReserveA,
      BigInteger oldExpectedReserveB,
      String newPoolRef,
      String newPoolAddress,
      long newPoolCoin,
      String newPoolDatumHash,
      byte[] newPoolDatum,
      BigInteger newAssetBQuantity,
      BigInteger newExpectedReserveA,
      BigInteger newExpectedReserveB,
      BigInteger expectedDeltaA,
      BigInteger expectedDeltaB,
      int bidFee,
      int askFee,
      String orderRef,
      String orderAddress,
      long orderCoin,
      String orderDatumHash,
      byte[] orderDatum,
      int orderDetailConstructor,
      SundaeSwapV3.OrderKind expectedOrderKind,
      byte[] txCbor) {

    PoolState previousPool() {
      PoolState p =
          DEF.decodePool(
                  poolValue(oldAssetBQuantity),
                  oldPoolCoin,
                  oldPoolDatum,
                  addressBytes(oldPoolAddress),
                  slot - 1,
                  blockNo - 1,
                  ref(oldPoolRef).txIdHex())
              .orElseThrow();
      assertEquals(poolId, p.poolId(), resource);
      assertEquals(oldExpectedReserveA, p.reserveA(), resource);
      assertEquals(oldExpectedReserveB, p.reserveB(), resource);
      assertEquals(bidFee, p.bidFeeNumerator(), resource);
      assertEquals(askFee, p.askFeeNumerator(), resource);
      return p;
    }

    PoolState currentPool(Transaction tx) {
      Transaction.Output out = tx.outputs().get(0);
      PoolState p =
          DEF.decodePool(
                  KalxasFixtures.fromLedger(out.value().multiAsset()),
                  out.value().coin(),
                  out.datum().inline(),
                  out.address(),
                  slot,
                  blockNo,
                  txId)
              .orElseThrow();
      assertEquals(poolId, p.poolId(), resource);
      assertEquals(newExpectedReserveA, p.reserveA(), resource);
      assertEquals(newExpectedReserveB, p.reserveB(), resource);
      assertEquals(bidFee, p.bidFeeNumerator(), resource);
      assertEquals(askFee, p.askFeeNumerator(), resource);
      return p;
    }

    QueryIndex index() {
      Match oldPool =
          Match.created(
              ref(oldPoolRef),
              0,
              addressBytes(oldPoolAddress),
              oldPoolCoin,
              poolValue(oldAssetBQuantity),
              Match.DatumRef.ofHash(HEX.parseHex(oldPoolDatumHash)),
              null,
              new IndexPoint(slot - 1, ref(oldPoolRef).txId()));
      Match order =
          Match.created(
              ref(orderRef),
              0,
              addressBytes(orderAddress),
              orderCoin,
              MultiAsset.EMPTY,
              Match.DatumRef.ofHash(HEX.parseHex(orderDatumHash)),
              null,
              new IndexPoint(slot - 1, ref(orderRef).txId()));
      return new FixedQueryIndex(
          Map.of(ref(oldPoolRef), oldPool, ref(orderRef), order),
          Map.of(oldPoolDatumHash, oldPoolDatum, orderDatumHash, orderDatum));
    }

    IngestBlock block(Transaction tx) {
      return new IngestBlock(
          new IndexPoint(slot, HEX.parseHex(blockHash)), blockNo, List.of(Fixtures.btx(tx)));
    }

    private MultiAsset poolValue(BigInteger assetBQuantity) {
      Map<AssetId, BigInteger> quantities = new LinkedHashMap<>();
      quantities.put(poolNft, BigInteger.ONE);
      assetA.ifPresent(asset -> quantities.put(asset, BigInteger.ZERO));
      assetB.ifPresent(asset -> quantities.put(asset, assetBQuantity));
      return new MultiAsset(quantities);
    }
  }

  private record FixedQueryIndex(Map<OutputRef, Match> matches, Map<String, byte[]> datums)
      implements QueryIndex {
    @Override
    public Optional<IndexPoint> tip() {
      return Optional.empty();
    }

    @Override
    public int matchCount() {
      return matches.size();
    }

    @Override
    public Optional<Match> getMatch(OutputRef ref) {
      return Optional.ofNullable(matches.get(ref));
    }

    @Override
    public List<Match> matchesByAddress(byte[] address) {
      return List.of();
    }

    @Override
    public List<Match> matchesByPaymentCredential(Credential cred) {
      return List.of();
    }

    @Override
    public List<Match> matchesByStakeCredential(Credential cred) {
      return List.of();
    }

    @Override
    public List<Match> matchesByAsset(AssetId asset) {
      return List.of();
    }

    @Override
    public List<Match> matchesByPolicy(byte[] policyId) {
      return List.of();
    }

    @Override
    public List<Match> createdBy(byte[] txId) {
      return List.of();
    }

    @Override
    public List<Match> spentBy(byte[] txId) {
      return List.of();
    }

    @Override
    public Optional<byte[]> datum(byte[] hash) {
      return Optional.ofNullable(datums.get(HEX.formatHex(hash))).map(byte[]::clone);
    }

    @Override
    public Optional<ScriptEntry> script(byte[] hash) {
      return Optional.empty();
    }

    @Override
    public List<MetadataEntry> metadata(long slot) {
      return List.of();
    }

    @Override
    public Optional<TxRecord> tx(byte[] txId) {
      return Optional.empty();
    }

    @Override
    public BigInteger assetSupply(AssetId asset) {
      return BigInteger.ZERO;
    }

    @Override
    public OptionalLong assetFirstMintSlot(AssetId asset) {
      return OptionalLong.empty();
    }

    @Override
    public List<AssetId> mintedAssets() {
      return List.of();
    }

    @Override
    public List<Match> allMatches() {
      return List.copyOf(matches.values());
    }
  }
}
