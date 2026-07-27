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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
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
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.cnt.PlutusData;
import com.zw3rk.bean.index.http.DexApi;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import com.zw3rk.bean.ledger.conway.Credential;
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
import java.util.OptionalLong;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/**
 * Local synthetic MuesliSwap legacy order-book fill decoder coverage without public registration.
 */
final class MuesliSwapOrderBookFillDecoderTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final String CARDOGEO_V1_ORDER_RESOURCE =
      "/dex/muesliswap/orderbook/order-v1-cardogeo-2adf.properties";
  private static final String REAL_FULL_MATCH_RESOURCE =
      "/dex/muesliswap/orderbook/fullmatch-v1-cardogeo-c15c.properties";
  private static final MuesliSwapOrderBookFillDecoder DECODER =
      new MuesliSwapOrderBookFillDecoder();

  private static List<DexOrderBookFill> decode(
      long slot, long blockNo, Transaction tx, QueryIndex index) {
    return DECODER.decode(slot, blockNo, tx, DexTestProjection.of(tx), index);
  }

  private static final AssetId MILK = KalxasFixtures.asset(0xA1, "MILK");
  private static final AssetId EXTRA = KalxasFixtures.asset(0xE3, "EXTRA");
  private static final BigInteger MILK_AMOUNT = BigInteger.valueOf(50_000_000L);
  private static final BigInteger ADA_AMOUNT = BigInteger.valueOf(12_000_000L);
  private static final long NATIVE_OFFER_MIN_ADA = 1_900_000L;
  private static final long NATIVE_PAYOUT_ADA = 1_500_000L;
  private static final byte[] CREATOR_A = Fixtures.baseAddress(0x31, 0x41);
  private static final byte[] CREATOR_B = Fixtures.baseAddress(0x32, 0x42);
  private static final byte[] ORDER_A_DATUM = orderDatum(CREATOR_A, Optional.empty(), ADA_AMOUNT);
  private static final byte[] ORDER_B_DATUM = orderDatum(CREATOR_B, Optional.of(MILK), MILK_AMOUNT);
  private static final byte[] ORDER_B_DATUM_HASH = Blake2b.hash256(ORDER_B_DATUM);

  @Test
  void decodesStrictTwoOrderFullMatchRowsFromSyntheticContext() {
    Scenario s = fullMatchScenario();

    List<DexOrderBookFill> fills = decode(s.slot(), s.blockNo(), s.tx(), s.index());

    assertEquals(2, fills.size());
    DexOrderBookFill nativeOffer = fills.get(0);
    assertEquals(Dex.MUESLISWAP_ORDERBOOK, nativeOffer.dex());
    assertEquals(HEX.formatHex(s.tx().txId()), nativeOffer.txId());
    assertEquals(s.orderA().txIdHex() + "#" + s.orderA().index(), nativeOffer.orderRef());
    assertEquals(0, nativeOffer.fillIndex());
    assertEquals("v1", nativeOffer.orderVersion());
    assertEquals("FullMatch", nativeOffer.redeemerAction());
    assertTrue(nativeOffer.configRef().isEmpty());
    assertEquals(Optional.of(MILK), nativeOffer.assetIn());
    assertEquals(MILK_AMOUNT, nativeOffer.amountIn());
    assertTrue(nativeOffer.assetOut().isEmpty());
    assertEquals(ADA_AMOUNT, nativeOffer.amountOut());
    assertEquals(ADA_AMOUNT, nativeOffer.adaVolume().orElseThrow());
    assertEquals(BigInteger.ZERO, nativeOffer.containedFee());
    assertEquals(HEX.formatHex(CREATOR_A), nativeOffer.payoutAddress());
    assertEquals(HEX.formatHex(s.tx().txId()) + "#0", nativeOffer.payoutRef());

    DexOrderBookFill adaOffer = fills.get(1);
    assertTrue(adaOffer.assetIn().isEmpty());
    assertEquals(ADA_AMOUNT, adaOffer.amountIn());
    assertEquals(Optional.of(MILK), adaOffer.assetOut());
    assertEquals(MILK_AMOUNT, adaOffer.amountOut());
    assertEquals(
        BigInteger.ZERO, adaOffer.containedFee(), "required payout ADA is not fill volume");
    assertEquals(HEX.formatHex(CREATOR_B), adaOffer.payoutAddress());
    assertEquals(HEX.formatHex(s.tx().txId()) + "#1", adaOffer.payoutRef());
    assertEquals(s.slot(), adaOffer.slot());
    assertEquals(s.blockNo(), adaOffer.blockNo());

    assertFalse(
        DexRegistry.mainnet().defs().stream().anyMatch(d -> d.dex() == Dex.MUESLISWAP_ORDERBOOK));
  }

  @Test
  void decodesSourceShapedV1DatumFromRealSeedInLocalFullMatchContext() {
    Properties seed = loadProperties(CARDOGEO_V1_ORDER_RESOURCE);
    byte[] orderADatum = HEX.parseHex(required(seed, "inline_datum"));
    byte[] creator = HEX.parseHex(required(seed, "expected_creator"));
    AssetId cardogeo =
        new AssetId(
            HEX.parseHex(required(seed, "expected_buy_policy")),
            HEX.parseHex(required(seed, "expected_buy_token_name")));
    BigInteger cardogeoAmount = new BigInteger(required(seed, "expected_buy_amount"));
    BigInteger adaAmount = BigInteger.valueOf(Long.parseLong(required(seed, "coin")));
    OutputRef orderA =
        new OutputRef(
            HEX.parseHex(required(seed, "tx_id")), Long.parseLong(required(seed, "output_index")));
    OutputRef orderB = new OutputRef(Fixtures.txId(0xB2), 1);
    byte[] orderBDatum = orderDatum(CREATOR_B, Optional.empty(), adaAmount);
    byte[] orderBDatumHash = Blake2b.hash256(orderBDatum);
    Transaction tx =
        new Transaction(
            Fixtures.txId(0xD2),
            List.of(
                new Transaction.Input(orderA.txId(), orderA.index()),
                new Transaction.Input(orderB.txId(), orderB.index())),
            List.of(
                new Transaction.Output(
                    creator,
                    transactionValue(
                        NATIVE_PAYOUT_ADA, new MultiAsset(Map.of(cardogeo, cardogeoAmount)))),
                new Transaction.Output(
                    CREATOR_B,
                    transactionValue(
                        adaAmount.add(BigInteger.valueOf(NATIVE_PAYOUT_ADA)).longValueExact(),
                        MultiAsset.EMPTY))),
            0L);
    Match orderAMatch =
        spentOrder(
            orderA,
            orderAddress("v1"),
            adaAmount.longValueExact(),
            MultiAsset.EMPTY,
            orderADatum,
            tx,
            0,
            Redeemer.FULL_MATCH);
    Match orderBMatch =
        spentOrderHashOnly(
            orderB,
            orderAddress("v1"),
            NATIVE_OFFER_MIN_ADA,
            new MultiAsset(Map.of(cardogeo, cardogeoAmount)),
            orderBDatumHash,
            tx,
            1,
            Redeemer.FULL_MATCH);
    FixedIndex index =
        new FixedIndex(
            Map.of(orderA, orderAMatch, orderB, orderBMatch),
            Map.of(HEX.formatHex(orderBDatumHash), orderBDatum));

    assertEquals(required(seed, "datum_hash"), HEX.formatHex(Blake2b.hash256(orderADatum)));
    List<DexOrderBookFill> fills = decode(13_598_081L, 11_223_345L, tx, index);

    assertEquals(2, fills.size());
    DexOrderBookFill adaOffer = fills.get(0);
    assertEquals(orderA.txIdHex() + "#" + orderA.index(), adaOffer.orderRef());
    assertEquals("v1", adaOffer.orderVersion());
    assertTrue(adaOffer.assetIn().isEmpty());
    assertEquals(adaAmount, adaOffer.amountIn());
    assertEquals(Optional.of(cardogeo), adaOffer.assetOut());
    assertEquals(cardogeoAmount, adaOffer.amountOut());
    assertEquals(HEX.formatHex(creator), adaOffer.payoutAddress());

    DexOrderBookFill tokenOffer = fills.get(1);
    assertEquals(Optional.of(cardogeo), tokenOffer.assetIn());
    assertEquals(cardogeoAmount, tokenOffer.amountIn());
    assertTrue(tokenOffer.assetOut().isEmpty());
    assertEquals(adaAmount, tokenOffer.amountOut());
    assertEquals(HEX.formatHex(CREATOR_B), tokenOffer.payoutAddress());
  }

  @Test
  void legacyFlatSyntheticDatumShapeFailsClosed() {
    Scenario s = fullMatchScenario();

    FixedIndex index = withOrderADatum(s, flatOrderDatum(CREATOR_A, Optional.empty(), ADA_AMOUNT));

    assertTrue(
        decode(s.slot(), s.blockNo(), s.tx(), index).isEmpty(),
        "old flat synthetic order datum shape must not be accepted as V1 source shape");
  }

  @Test
  void malformedSourceShapedV1DatumsFailClosed() {
    List<NamedDatum> malformed =
        List.of(
            new NamedDatum("malformed cbor", new byte[] {1}),
            new NamedDatum("wrong top constructor", datumWithTopAlternative(1)),
            new NamedDatum("missing nested order", datumWithNoTopFields()),
            new NamedDatum("extra top field", datumWithExtraTopField()),
            new NamedDatum("wrong nested order constructor", datumWithOrderAlternative(1)),
            new NamedDatum("truncated nested order", datumWithTruncatedOrder()),
            new NamedDatum("non-bytes buy policy", datumWithNonBytesBuyPolicy()),
            new NamedDatum("non-int buy amount", datumWithNonIntBuyAmount()),
            new NamedDatum("empty creator", orderDatum(new byte[0], Optional.empty(), ADA_AMOUNT)),
            new NamedDatum(
                "empty policy with non-empty name",
                orderDatumRaw(CREATOR_A, new byte[0], new byte[] {1}, ADA_AMOUNT)),
            new NamedDatum(
                "short policy", orderDatumRaw(CREATOR_A, new byte[27], new byte[0], ADA_AMOUNT)),
            new NamedDatum(
                "long token name",
                orderDatumRaw(CREATOR_A, MILK.policyId(), new byte[33], ADA_AMOUNT)),
            new NamedDatum(
                "zero buy amount",
                orderDatumRaw(CREATOR_A, new byte[0], new byte[0], BigInteger.ZERO)),
            new NamedDatum(
                "negative buy amount",
                orderDatumRaw(CREATOR_A, new byte[0], new byte[0], BigInteger.valueOf(-1))));

    for (NamedDatum datum : malformed) {
      Scenario s = fullMatchScenario();
      FixedIndex index = withOrderADatum(s, datum.bytes());

      assertTrue(
          decode(s.slot(), s.blockNo(), s.tx(), index).isEmpty(),
          "malformed V1 source datum must fail closed: " + datum.name());
    }
  }

  @Test
  void nativeOfferContainingMinAdaDecodesAsTokenOnly() {
    Scenario s = fullMatchScenario();

    List<DexOrderBookFill> fills = decode(s.slot(), s.blockNo(), s.tx(), s.index());

    assertEquals(2, fills.size());
    DexOrderBookFill nativeOffer = fills.getFirst();
    assertEquals(Optional.of(MILK), nativeOffer.assetIn());
    assertEquals(MILK_AMOUNT, nativeOffer.amountIn());
    assertTrue(nativeOffer.assetOut().isEmpty());
    assertEquals(ADA_AMOUNT, nativeOffer.amountOut());
    assertEquals(ADA_AMOUNT, nativeOffer.adaVolume().orElseThrow());
    assertEquals(BigInteger.ZERO, nativeOffer.containedFee());
  }

  @Test
  void nativeOfferWithVariableContainedAdaDecodesAsTokenOnly() {
    for (long coin : List.of(1L, NATIVE_OFFER_MIN_ADA - 1, NATIVE_OFFER_MIN_ADA + 1)) {
      Scenario s =
          fullMatchScenario(
              Redeemer.FULL_MATCH,
              Redeemer.FULL_MATCH,
              "v1",
              ADA_AMOUNT,
              0,
              1,
              NATIVE_PAYOUT_ADA,
              coin,
              new MultiAsset(Map.of(MILK, MILK_AMOUNT)),
              new MultiAsset(Map.of(MILK, MILK_AMOUNT)));

      List<DexOrderBookFill> fills = decode(s.slot(), s.blockNo(), s.tx(), s.index());

      assertEquals(2, fills.size(), "native order offer should tolerate variable contained ADA");
      assertEquals(Optional.of(MILK), fills.getFirst().assetIn());
      assertEquals(MILK_AMOUNT, fills.getFirst().amountIn());
    }
  }

  @Test
  void nativeOfferWithoutContainedAdaFailsClosed() {
    Scenario s =
        fullMatchScenario(
            Redeemer.FULL_MATCH,
            Redeemer.FULL_MATCH,
            "v1",
            ADA_AMOUNT,
            0,
            1,
            NATIVE_PAYOUT_ADA,
            0,
            new MultiAsset(Map.of(MILK, MILK_AMOUNT)),
            new MultiAsset(Map.of(MILK, MILK_AMOUNT)));

    assertTrue(decode(s.slot(), s.blockNo(), s.tx(), s.index()).isEmpty());
  }

  @Test
  void dexCntEnricherCanEmitLocalOrderBookFillRowsWithoutPoolsOrSwaps() {
    Scenario s = fullMatchScenario();
    DexCntEnricher enricher =
        new DexCntEnricher(
            DexRegistry.empty(),
            s.index(),
            DexTransactionContextTradeDecoders.none(),
            DexTransactionContextOrderBookFillDecoders.muesliSwapOrderBook());

    DexCntEnricher.BlockDexRows rows = enricher.enrich(s.block());

    assertTrue(rows.pools().isEmpty());
    assertTrue(rows.swaps().isEmpty());
    assertEquals(2, rows.orderBookFills().size());
    String row = DexCntEnricher.orderBookFillRow("mainnet", rows.orderBookFills().getFirst());
    assertTrue(row.contains("\"dex\":\"MUESLISWAP_ORDERBOOK\""), row);
    assertTrue(row.contains("\"redeemer_action\":\"FullMatch\""), row);
    assertTrue(row.contains("\"amount_in\":50000000"), row);
    assertFalse(row.contains("\"pool_id\""), row);
  }

  @Test
  void defaultFactoryDoesNotEnableMuesliOrderBookFills() {
    Scenario s = fullMatchScenario();
    DexCntEnricher enricher =
        new DexCntEnricher(
            DexRegistry.empty(),
            s.index(),
            DexTransactionContextTradeDecoders.none(),
            DexTransactionContextOrderBookFillDecoders.none());

    DexCntEnricher.BlockDexRows rows = enricher.enrich(s.block());

    assertTrue(DexTransactionContextOrderBookFillDecoders.none().isEmpty());
    assertTrue(rows.pools().isEmpty());
    assertTrue(rows.swaps().isEmpty());
    assertTrue(rows.orderBookFills().isEmpty());
    assertFalse(
        DexRegistry.mainnet().defs().stream().anyMatch(d -> d.dex() == Dex.MUESLISWAP_ORDERBOOK));
  }

  @Test
  void decodesRealKoiosV1FullMatchFixture() {
    Properties p = loadProperties(REAL_FULL_MATCH_RESOURCE);
    Scenario s = realFullMatchScenario(p);
    AssetId cardogeo = asset(p, "order_a_request_policy", "order_a_request_name");

    List<DexOrderBookFill> fills = decode(s.slot(), s.blockNo(), s.tx(), s.index());

    assertEquals(2, fills.size());
    DexOrderBookFill adaOffer = fills.get(0);
    assertEquals(Dex.MUESLISWAP_ORDERBOOK, adaOffer.dex());
    assertEquals(required(p, "tx_id"), adaOffer.txId());
    assertEquals(required(p, "order_a_ref"), adaOffer.orderRef());
    assertEquals(0, adaOffer.fillIndex());
    assertEquals("v1", adaOffer.orderVersion());
    assertEquals("FullMatch", adaOffer.redeemerAction());
    assertTrue(adaOffer.assetIn().isEmpty());
    assertEquals(bigInt(p, "order_b_request_quantity"), adaOffer.amountIn());
    assertEquals(Optional.of(cardogeo), adaOffer.assetOut());
    assertEquals(bigInt(p, "order_a_request_quantity"), adaOffer.amountOut());
    assertEquals(bigInt(p, "order_b_request_quantity"), adaOffer.adaVolume().orElseThrow());
    assertEquals(BigInteger.ZERO, adaOffer.containedFee());
    assertEquals(required(p, "order_a_creator_credential"), adaOffer.payoutAddress());
    assertEquals(required(p, "tx_id") + "#1", adaOffer.payoutRef());

    DexOrderBookFill tokenOffer = fills.get(1);
    assertEquals(required(p, "order_b_ref"), tokenOffer.orderRef());
    assertEquals(1, tokenOffer.fillIndex());
    assertEquals(Optional.of(cardogeo), tokenOffer.assetIn());
    assertEquals(bigInt(p, "order_b_offer_quantity"), tokenOffer.amountIn());
    assertTrue(tokenOffer.assetOut().isEmpty());
    assertEquals(bigInt(p, "order_b_request_quantity"), tokenOffer.amountOut());
    assertEquals(bigInt(p, "order_b_request_quantity"), tokenOffer.adaVolume().orElseThrow());
    assertEquals(required(p, "order_b_creator_credential"), tokenOffer.payoutAddress());
    assertEquals(required(p, "tx_id") + "#2", tokenOffer.payoutRef());
    assertEquals(Long.parseLong(required(p, "slot")), tokenOffer.slot());
    assertEquals(Long.parseLong(required(p, "block_no")), tokenOffer.blockNo());

    assertPayoutCredential(p, "order_a");
    assertPayoutCredential(p, "order_b");
    assertRedeemerConstructor(p, "order_a");
    assertRedeemerConstructor(p, "order_b");
    assertFalse(
        DexRegistry.mainnet().defs().stream().anyMatch(d -> d.dex() == Dex.MUESLISWAP_ORDERBOOK));
  }

  @Test
  void dexCntEnricherCanExportRealKoiosV1FullMatchRows() {
    Properties p = loadProperties(REAL_FULL_MATCH_RESOURCE);
    Scenario s = realFullMatchScenario(p);
    AssetId cardogeo = asset(p, "order_a_request_policy", "order_a_request_name");
    DexCntEnricher enricher =
        new DexCntEnricher(
            DexRegistry.empty(),
            s.index(),
            DexTransactionContextTradeDecoders.none(),
            DexTransactionContextOrderBookFillDecoders.muesliSwapOrderBook());

    DexCntEnricher.BlockDexRows rows = enricher.enrich(s.block());

    assertTrue(rows.pools().isEmpty());
    assertTrue(rows.swaps().isEmpty());
    assertEquals(2, rows.orderBookFills().size());
    String first = DexCntEnricher.orderBookFillRow("mainnet", rows.orderBookFills().getFirst());
    String second = DexCntEnricher.orderBookFillRow("mainnet", rows.orderBookFills().get(1));
    assertTrue(first.contains("\"tx_id\":\"" + required(p, "tx_id") + "\""), first);
    assertTrue(first.contains("\"order_ref\":\"" + required(p, "order_a_ref") + "\""), first);
    assertTrue(first.contains("\"redeemer_action\":\"FullMatch\""), first);
    assertTrue(first.contains("\"amount_in\":1000000"), first);
    assertTrue(first.contains("\"amount_out\":10000"), first);
    assertTrue(second.contains("\"order_ref\":\"" + required(p, "order_b_ref") + "\""), second);
    assertTrue(second.contains("\"amount_in\":10000"), second);
    assertTrue(second.contains("\"amount_out\":1000000"), second);
    assertFalse(first.contains("\"pool_id\""), first);

    DexPoolTracker poolTracker = new DexPoolTracker(DexRegistry.mainnet(), 1, s.index());
    DexTradeTracker tradeTracker = new DexTradeTracker(DexRegistry.mainnet(), 1);
    poolTracker.apply(s.block());
    tradeTracker.apply(s.block());

    assertEquals(0, poolTracker.poolCount());
    assertTrue(poolTracker.allLatest().isEmpty());
    assertTrue(tradeTracker.pairs().isEmpty());

    DexApi api = new DexApi(poolTracker, tradeTracker);
    String pairKey = "ada|" + cardogeo;
    assertEquals("[]", api.pools());
    assertEquals("[]", api.pairs());
    assertEquals("[]", api.volumes());
    assertEquals("[]", api.pairTrades(pairKey));
    assertEquals("[]", api.ohlc(pairKey, 3_600L));
  }

  @Test
  void realFullMatchPayoutCredentialMismatchFailsClosed() {
    Properties p = loadProperties(REAL_FULL_MATCH_RESOURCE);
    Scenario s = realFullMatchScenario(p);
    List<Transaction.Output> outputs = new ArrayList<>(s.tx().outputs());
    Transaction.Output original = outputs.get(1);
    outputs.set(
        1,
        new Transaction.Output(
            outputs.getFirst().address(),
            original.value(),
            original.serializedSize(),
            original.valueSize(),
            original.referenceScript(),
            original.referenceScriptHash(),
            original.datum(),
            original.refScriptSize()));
    Transaction wrongPayoutTx =
        new Transaction(s.tx().txId(), s.tx().inputs(), outputs, s.tx().fee());

    assertTrue(decode(s.slot(), s.blockNo(), wrongPayoutTx, s.index()).isEmpty());
  }

  @Test
  void cancelRedeemersDoNotEmitFillRows() {
    Scenario s = fullMatchScenario(Redeemer.CANCEL, Redeemer.CANCEL, "v1", ADA_AMOUNT);

    assertTrue(decode(s.slot(), s.blockNo(), s.tx(), s.index()).isEmpty());
  }

  @Test
  void mixedOrderVersionsFailClosed() {
    Scenario s = fullMatchScenario(Redeemer.FULL_MATCH, Redeemer.FULL_MATCH, "v1.1", ADA_AMOUNT);

    assertTrue(decode(s.slot(), s.blockNo(), s.tx(), s.index()).isEmpty());
  }

  @Test
  void underpaidCreatorPayoutFailsClosed() {
    Scenario s =
        fullMatchScenario(
            Redeemer.FULL_MATCH, Redeemer.FULL_MATCH, "v1", ADA_AMOUNT.subtract(BigInteger.ONE));

    assertTrue(decode(s.slot(), s.blockNo(), s.tx(), s.index()).isEmpty());
  }

  @Test
  void nativeCreatorPayoutMissingRequiredAdaFailsClosed() {
    Scenario s =
        fullMatchScenario(Redeemer.FULL_MATCH, Redeemer.FULL_MATCH, "v1", ADA_AMOUNT, 0, 1, 0L);

    assertTrue(decode(s.slot(), s.blockNo(), s.tx(), s.index()).isEmpty());
  }

  @Test
  void nativeCreatorPayoutUnderpaidRequiredAdaFailsClosed() {
    Scenario s =
        fullMatchScenario(
            Redeemer.FULL_MATCH,
            Redeemer.FULL_MATCH,
            "v1",
            ADA_AMOUNT,
            0,
            1,
            NATIVE_PAYOUT_ADA - 1);

    assertTrue(decode(s.slot(), s.blockNo(), s.tx(), s.index()).isEmpty());
  }

  @Test
  void nativeCreatorPayoutExtraAdaFailsClosedAsAmbiguousValue() {
    Scenario s =
        fullMatchScenario(
            Redeemer.FULL_MATCH,
            Redeemer.FULL_MATCH,
            "v1",
            ADA_AMOUNT,
            0,
            1,
            NATIVE_PAYOUT_ADA + 1);

    assertTrue(decode(s.slot(), s.blockNo(), s.tx(), s.index()).isEmpty());
  }

  @Test
  void duplicateExactCreatorPayoutFailsClosedAsAmbiguousContext() {
    Scenario s = fullMatchScenario();
    Transaction ambiguousPayoutTx =
        new Transaction(
            s.tx().txId(),
            s.tx().inputs(),
            List.of(s.tx().outputs().get(0), s.tx().outputs().get(1), s.tx().outputs().get(0)),
            0L);

    assertTrue(
        decode(s.slot(), s.blockNo(), ambiguousPayoutTx, s.index()).isEmpty(),
        "duplicate exact payouts make the creator payout ambiguous");
  }

  @Test
  void nonPositiveOfferAssetClutterFailsClosed() {
    for (BigInteger clutter : List.of(BigInteger.ZERO, BigInteger.valueOf(-1))) {
      Map<AssetId, BigInteger> assets = new LinkedHashMap<>(Map.of(MILK, MILK_AMOUNT));
      assets.put(EXTRA, clutter);
      Scenario s =
          fullMatchScenario(
              Redeemer.FULL_MATCH,
              Redeemer.FULL_MATCH,
              "v1",
              ADA_AMOUNT,
              0,
              1,
              NATIVE_PAYOUT_ADA,
              NATIVE_OFFER_MIN_ADA,
              new MultiAsset(assets),
              new MultiAsset(Map.of(MILK, MILK_AMOUNT)));

      assertTrue(
          decode(s.slot(), s.blockNo(), s.tx(), s.index()).isEmpty(),
          "non-positive asset clutter on the order value must fail closed: " + clutter);
    }
  }

  @Test
  void nonPositivePayoutAssetClutterFailsClosed() {
    for (BigInteger clutter : List.of(BigInteger.ZERO, BigInteger.valueOf(-1))) {
      Map<AssetId, BigInteger> assets = new LinkedHashMap<>(Map.of(MILK, MILK_AMOUNT));
      assets.put(EXTRA, clutter);
      Scenario s =
          fullMatchScenario(
              Redeemer.FULL_MATCH,
              Redeemer.FULL_MATCH,
              "v1",
              ADA_AMOUNT,
              0,
              1,
              NATIVE_PAYOUT_ADA,
              NATIVE_OFFER_MIN_ADA,
              new MultiAsset(Map.of(MILK, MILK_AMOUNT)),
              new MultiAsset(assets));

      assertTrue(
          decode(s.slot(), s.blockNo(), s.tx(), s.index()).isEmpty(),
          "non-positive asset clutter on the creator payout must fail closed: " + clutter);
    }
  }

  @Test
  void nonReciprocalFullMatchOrdersFailClosed() {
    Scenario s = fullMatchScenario();
    byte[] nonReciprocalOrderBDatum =
        orderDatum(CREATOR_B, Optional.of(MILK), MILK_AMOUNT.add(BigInteger.ONE));
    FixedIndex index =
        new FixedIndex(
            s.index().matches(),
            Map.of(HEX.formatHex(ORDER_B_DATUM_HASH), nonReciprocalOrderBDatum));

    assertTrue(
        decode(s.slot(), s.blockNo(), s.tx(), index).isEmpty(),
        "FullMatch rows must still prove both orders reciprocate exactly");
  }

  @Test
  void singleOrderInputFailsClosed() {
    Scenario s = fullMatchScenario();
    Transaction oneOrderTx =
        new Transaction(
            s.tx().txId(),
            List.of(new Transaction.Input(s.orderA().txId(), s.orderA().index())),
            s.tx().outputs(),
            0L);

    assertTrue(
        decode(s.slot(), s.blockNo(), oneOrderTx, s.index()).isEmpty(),
        "strict synthetic FullMatch decoding requires exactly two order inputs");
  }

  @Test
  void missingHashDatumFailsClosed() {
    Scenario s = fullMatchScenario();
    FixedIndex index = new FixedIndex(s.index().matches(), Map.of());

    assertTrue(
        decode(s.slot(), s.blockNo(), s.tx(), index).isEmpty(),
        "hash-only orders must have the resolved datum in the context index");
  }

  @Test
  void malformedHashDatumFailsClosed() {
    Scenario s = fullMatchScenario();
    FixedIndex index =
        new FixedIndex(
            s.index().matches(), Map.of(HEX.formatHex(ORDER_B_DATUM_HASH), new byte[] {1}));

    assertTrue(
        decode(s.slot(), s.blockNo(), s.tx(), index).isEmpty(),
        "malformed resolved order datums must not produce fill rows");
  }

  @Test
  void hashOnlyDatumMismatchFailsClosed() {
    Scenario s = fullMatchScenario();
    FixedIndex index =
        new FixedIndex(
            s.index().matches(),
            Map.of(HEX.formatHex(ORDER_B_DATUM_HASH), withTrailingByte(ORDER_B_DATUM)));

    assertTrue(
        decode(s.slot(), s.blockNo(), s.tx(), index).isEmpty(),
        "resolved hash-only order datum bytes must match the datum hash on the spent output");
  }

  @Test
  void spentRedeemerIndexDoesNotNeedToMatchRawInputPosition() {
    Scenario s =
        fullMatchScenario(Redeemer.FULL_MATCH, Redeemer.FULL_MATCH, "v1", ADA_AMOUNT, 1, 0);

    assertEquals(2, decode(s.slot(), s.blockNo(), s.tx(), s.index()).size());
  }

  @Test
  void fillIndexUsesEmittedOrderOrdinalWhenSkippedInputsAreInterleaved() {
    Scenario base = fullMatchScenario();
    OutputRef missingRef = new OutputRef(Fixtures.txId(0xC1), 0);
    OutputRef wrongCredentialRef = new OutputRef(Fixtures.txId(0xC2), 0);
    Transaction tx =
        new Transaction(
            base.tx().txId(),
            List.of(
                new Transaction.Input(missingRef.txId(), missingRef.index()),
                new Transaction.Input(base.orderA().txId(), base.orderA().index()),
                new Transaction.Input(wrongCredentialRef.txId(), wrongCredentialRef.index()),
                new Transaction.Input(base.orderB().txId(), base.orderB().index())),
            base.tx().outputs(),
            0L);
    Map<OutputRef, Match> matches = new LinkedHashMap<>(base.index().matches());
    matches.put(
        wrongCredentialRef,
        spentOrder(
            wrongCredentialRef,
            Fixtures.baseAddress(0x44, 0x45),
            NATIVE_OFFER_MIN_ADA,
            new MultiAsset(Map.of(MILK, MILK_AMOUNT)),
            ORDER_A_DATUM,
            tx,
            2,
            Redeemer.FULL_MATCH));

    List<DexOrderBookFill> fills =
        decode(base.slot(), base.blockNo(), tx, new FixedIndex(matches, base.index().datums()));

    assertEquals(2, fills.size());
    assertEquals(base.orderA().txIdHex() + "#" + base.orderA().index(), fills.get(0).orderRef());
    assertEquals(0, fills.get(0).fillIndex());
    assertEquals(base.orderB().txIdHex() + "#" + base.orderB().index(), fills.get(1).orderRef());
    assertEquals(1, fills.get(1).fillIndex());
  }

  @Test
  void foreignSpendMetadataFailsClosed() {
    Scenario s = fullMatchScenario();
    Transaction foreignSpendTx =
        new Transaction(Fixtures.txId(0xE1), s.tx().inputs(), s.tx().outputs(), 0L);
    Map<OutputRef, Match> matches = new LinkedHashMap<>(s.index().matches());
    matches.put(
        s.orderB(),
        spentOrderHashOnly(
            s.orderB(),
            orderAddress("v1"),
            ADA_AMOUNT.longValueExact(),
            MultiAsset.EMPTY,
            ORDER_B_DATUM_HASH,
            foreignSpendTx,
            1,
            Redeemer.FULL_MATCH));

    assertTrue(
        decode(s.slot(), s.blockNo(), s.tx(), new FixedIndex(matches, s.index().datums()))
            .isEmpty(),
        "redeemers from a different spending transaction must not produce fill rows");
  }

  @Test
  void moreThanTwoOrderInputsFailClosed() {
    Scenario base = fullMatchScenario();
    OutputRef extraRef = new OutputRef(Fixtures.txId(0xC3), 0);
    Transaction tx =
        new Transaction(
            base.tx().txId(),
            List.of(
                new Transaction.Input(base.orderA().txId(), base.orderA().index()),
                new Transaction.Input(base.orderB().txId(), base.orderB().index()),
                new Transaction.Input(extraRef.txId(), extraRef.index())),
            base.tx().outputs(),
            0L);
    Map<OutputRef, Match> matches =
        Map.of(
            base.orderA(),
            base.index().getMatch(base.orderA()).orElseThrow(),
            base.orderB(),
            base.index().getMatch(base.orderB()).orElseThrow(),
            extraRef,
            spentOrder(
                extraRef,
                orderAddress("v1"),
                0,
                new MultiAsset(Map.of(MILK, MILK_AMOUNT)),
                ORDER_A_DATUM,
                tx,
                2,
                Redeemer.FULL_MATCH));

    assertTrue(
        decode(base.slot(), base.blockNo(), tx, new FixedIndex(matches, base.index().datums()))
            .isEmpty());
  }

  private static Scenario realFullMatchScenario(Properties p) {
    OutputRef orderA = ref(required(p, "order_a_ref"));
    OutputRef orderB = ref(required(p, "order_b_ref"));
    Transaction tx =
        new Transaction(
            hex(p, "tx_id"),
            inputRefs(required(p, "input_refs")),
            List.of(output(p, "change"), output(p, "order_a_payout"), output(p, "order_b_payout")),
            Long.parseLong(required(p, "fee")));
    byte[] orderAddress = address(p, "order_address");
    Match orderAMatch =
        realSpentOrderHashOnly(
            p,
            "order_a",
            orderA,
            orderAddress,
            Long.parseLong(required(p, "order_a_coin")),
            MultiAsset.EMPTY,
            tx);
    Match orderBMatch =
        realSpentOrderHashOnly(
            p,
            "order_b",
            orderB,
            orderAddress,
            Long.parseLong(required(p, "order_b_coin")),
            new MultiAsset(
                Map.of(
                    asset(p, "order_b_offer_policy", "order_b_offer_name"),
                    bigInt(p, "order_b_offer_quantity"))),
            tx);
    FixedIndex index =
        new FixedIndex(
            Map.of(orderA, orderAMatch, orderB, orderBMatch),
            Map.of(
                required(p, "order_a_datum_hash"),
                hex(p, "order_a_inline_datum"),
                required(p, "order_b_datum_hash"),
                hex(p, "order_b_inline_datum")));
    return new Scenario(
        Long.parseLong(required(p, "slot")),
        Long.parseLong(required(p, "block_no")),
        orderA,
        orderB,
        tx,
        index);
  }

  private static Match realSpentOrderHashOnly(
      Properties p,
      String prefix,
      OutputRef ref,
      byte[] address,
      long coin,
      MultiAsset assets,
      Transaction spendingTx) {
    return Match.created(
            ref,
            0,
            address,
            coin,
            assets,
            Match.DatumRef.ofHash(hex(p, prefix + "_datum_hash")),
            null,
            Fixtures.point(Long.parseLong(required(p, prefix + "_created_block_no")), 0xA0))
        .withSpend(
            new Match.Spend(
                new IndexPoint(Long.parseLong(required(p, "slot")), hex(p, "block_hash")),
                spendingTx.txId(),
                Long.parseLong(required(p, prefix + "_input_index")),
                hex(p, prefix + "_redeemer_cbor")));
  }

  private static List<Transaction.Input> inputRefs(String refs) {
    return List.of(refs.split(",")).stream()
        .map(String::trim)
        .filter(s -> !s.isEmpty())
        .map(MuesliSwapOrderBookFillDecoderTest::ref)
        .map(r -> new Transaction.Input(r.txId(), r.index()))
        .toList();
  }

  private static Transaction.Output output(Properties p, String prefix) {
    return new Transaction.Output(
        address(p, prefix + "_address"),
        transactionValue(Long.parseLong(required(p, prefix + "_coin")), outputAssets(p, prefix)));
  }

  private static Transaction.Value transactionValue(long coin, MultiAsset assets) {
    return new Transaction.Value(coin, KalxasFixtures.toLedger(assets));
  }

  private static MultiAsset outputAssets(Properties p, String prefix) {
    if (Integer.parseInt(required(p, prefix + "_asset_count")) == 0) {
      return MultiAsset.EMPTY;
    }
    return new MultiAsset(
        Map.of(
            asset(p, prefix + "_asset_policy", prefix + "_asset_name"),
            bigInt(p, prefix + "_asset_quantity")));
  }

  private static void assertPayoutCredential(Properties p, String prefix) {
    assertEquals(
        required(p, prefix + "_creator_credential"),
        CardanoAddress.paymentCredentialHex(address(p, prefix + "_payout_address")).orElseThrow());
  }

  private static void assertRedeemerConstructor(Properties p, String prefix) {
    PlutusData.Constr redeemer =
        assertInstanceOf(
            PlutusData.Constr.class, PlutusData.decode(hex(p, prefix + "_redeemer_cbor")));
    assertEquals(
        Long.parseLong(required(p, prefix + "_redeemer_constructor")), redeemer.alternative());
    assertTrue(redeemer.fields().isEmpty());
  }

  private static AssetId asset(Properties p, String policyKey, String nameKey) {
    return new AssetId(hex(p, policyKey), hex(p, nameKey));
  }

  private static OutputRef ref(String text) {
    String[] parts = text.split("#", 2);
    return new OutputRef(HEX.parseHex(parts[0]), Long.parseLong(parts[1]));
  }

  private static byte[] address(Properties p, String key) {
    return Bech32.decode(required(p, key)).data();
  }

  private static byte[] hex(Properties p, String key) {
    return HEX.parseHex(required(p, key));
  }

  private static BigInteger bigInt(Properties p, String key) {
    return new BigInteger(required(p, key));
  }

  private static Scenario fullMatchScenario() {
    return fullMatchScenario(Redeemer.FULL_MATCH, Redeemer.FULL_MATCH, "v1", ADA_AMOUNT);
  }

  private static Scenario fullMatchScenario(
      Redeemer orderARedeemer,
      Redeemer orderBRedeemer,
      String orderBVersion,
      BigInteger adaPayout) {
    return fullMatchScenario(orderARedeemer, orderBRedeemer, orderBVersion, adaPayout, 0, 1);
  }

  private static Scenario fullMatchScenario(
      Redeemer orderARedeemer,
      Redeemer orderBRedeemer,
      String orderBVersion,
      BigInteger adaPayout,
      long orderASpendIndex,
      long orderBSpendIndex) {
    return fullMatchScenario(
        orderARedeemer,
        orderBRedeemer,
        orderBVersion,
        adaPayout,
        orderASpendIndex,
        orderBSpendIndex,
        NATIVE_PAYOUT_ADA);
  }

  private static Scenario fullMatchScenario(
      Redeemer orderARedeemer,
      Redeemer orderBRedeemer,
      String orderBVersion,
      BigInteger adaPayout,
      long orderASpendIndex,
      long orderBSpendIndex,
      long nativePayoutAda) {
    return fullMatchScenario(
        orderARedeemer,
        orderBRedeemer,
        orderBVersion,
        adaPayout,
        orderASpendIndex,
        orderBSpendIndex,
        nativePayoutAda,
        NATIVE_OFFER_MIN_ADA,
        new MultiAsset(Map.of(MILK, MILK_AMOUNT)),
        new MultiAsset(Map.of(MILK, MILK_AMOUNT)));
  }

  private static Scenario fullMatchScenario(
      Redeemer orderARedeemer,
      Redeemer orderBRedeemer,
      String orderBVersion,
      BigInteger adaPayout,
      long orderASpendIndex,
      long orderBSpendIndex,
      long nativePayoutAda,
      long orderACoin,
      MultiAsset orderAAssets,
      MultiAsset nativePayoutAssets) {
    OutputRef orderA = new OutputRef(Fixtures.txId(0xA1), 0);
    OutputRef orderB = new OutputRef(Fixtures.txId(0xB1), 1);
    Transaction tx =
        new Transaction(
            Fixtures.txId(0xD1),
            List.of(
                new Transaction.Input(orderA.txId(), orderA.index()),
                new Transaction.Input(orderB.txId(), orderB.index())),
            List.of(
                new Transaction.Output(
                    CREATOR_A,
                    transactionValue(
                        adaPayout.add(BigInteger.valueOf(NATIVE_PAYOUT_ADA)).longValueExact(),
                        MultiAsset.EMPTY)),
                new Transaction.Output(
                    CREATOR_B, transactionValue(nativePayoutAda, nativePayoutAssets))),
            0L);
    Match orderAMatch =
        spentOrder(
            orderA,
            orderAddress("v1"),
            orderACoin,
            orderAAssets,
            ORDER_A_DATUM,
            tx,
            orderASpendIndex,
            orderARedeemer);
    Match orderBMatch =
        spentOrderHashOnly(
            orderB,
            orderAddress(orderBVersion),
            ADA_AMOUNT.longValueExact(),
            MultiAsset.EMPTY,
            ORDER_B_DATUM_HASH,
            tx,
            orderBSpendIndex,
            orderBRedeemer);
    FixedIndex index =
        new FixedIndex(
            Map.of(orderA, orderAMatch, orderB, orderBMatch),
            Map.of(HEX.formatHex(ORDER_B_DATUM_HASH), ORDER_B_DATUM));
    return new Scenario(13_598_080L, 11_223_344L, orderA, orderB, tx, index);
  }

  private static FixedIndex withOrderADatum(Scenario s, byte[] inlineDatum) {
    Match original = s.index().getMatch(s.orderA()).orElseThrow();
    Map<OutputRef, Match> matches = new LinkedHashMap<>(s.index().matches());
    matches.put(
        s.orderA(),
        Match.created(
                original.ref(),
                original.transactionIndex(),
                original.address(),
                original.coin(),
                original.assets(),
                Match.DatumRef.ofInline(Blake2b.hash256(inlineDatum), inlineDatum),
                original.scriptHash(),
                original.createdAt())
            .withSpend(original.spent().orElseThrow()));
    return new FixedIndex(matches, s.index().datums());
  }

  private static Match spentOrder(
      OutputRef ref,
      byte[] address,
      long coin,
      MultiAsset assets,
      byte[] inlineDatum,
      Transaction spendingTx,
      long inputIndex,
      Redeemer redeemer) {
    return Match.created(
            ref,
            0,
            address,
            coin,
            assets,
            Match.DatumRef.ofInline(Blake2b.hash256(inlineDatum), inlineDatum),
            null,
            Fixtures.point(100 + ref.index(), 0xA0 + (int) ref.index()))
        .withSpend(
            new Match.Spend(
                Fixtures.point(13_598_080L, 0xD1),
                spendingTx.txId(),
                inputIndex,
                redeemerDatum(redeemer)));
  }

  private static Match spentOrderHashOnly(
      OutputRef ref,
      byte[] address,
      long coin,
      MultiAsset assets,
      byte[] datumHash,
      Transaction spendingTx,
      long inputIndex,
      Redeemer redeemer) {
    return Match.created(
            ref,
            0,
            address,
            coin,
            assets,
            Match.DatumRef.ofHash(datumHash),
            null,
            Fixtures.point(100 + ref.index(), 0xA0 + (int) ref.index()))
        .withSpend(
            new Match.Spend(
                Fixtures.point(13_598_080L, 0xD1),
                spendingTx.txId(),
                inputIndex,
                redeemerDatum(redeemer)));
  }

  private static byte[] orderDatum(
      byte[] creator, Optional<AssetId> requestedAsset, BigInteger amount) {
    CborWriter w = new CborWriter();
    writeConstr(w, 0, 1);
    writeOrder(w, 0, creator, requestedAsset, amount);
    return w.toByteArray();
  }

  private static byte[] orderDatumRaw(
      byte[] creator, byte[] buyPolicy, byte[] buyTokenName, BigInteger amount) {
    CborWriter w = new CborWriter();
    writeConstr(w, 0, 1);
    writeOrderRaw(w, 0, creator, buyPolicy, buyTokenName, amount);
    return w.toByteArray();
  }

  private static byte[] flatOrderDatum(
      byte[] creator, Optional<AssetId> requestedAsset, BigInteger amount) {
    CborWriter w = new CborWriter();
    writeConstr(w, 0, 3);
    w.writeBytes(creator);
    writeAsset(w, requestedAsset);
    w.writeInteger(amount);
    return w.toByteArray();
  }

  private static byte[] datumWithTopAlternative(long alternative) {
    CborWriter w = new CborWriter();
    writeConstr(w, alternative, 1);
    writeOrder(w, 0, CREATOR_A, Optional.empty(), ADA_AMOUNT);
    return w.toByteArray();
  }

  private static byte[] datumWithNoTopFields() {
    CborWriter w = new CborWriter();
    writeConstr(w, 0, 0);
    return w.toByteArray();
  }

  private static byte[] datumWithExtraTopField() {
    CborWriter w = new CborWriter();
    writeConstr(w, 0, 2);
    writeOrder(w, 0, CREATOR_A, Optional.empty(), ADA_AMOUNT);
    writeOrder(w, 0, CREATOR_A, Optional.empty(), ADA_AMOUNT);
    return w.toByteArray();
  }

  private static byte[] datumWithOrderAlternative(long alternative) {
    CborWriter w = new CborWriter();
    writeConstr(w, 0, 1);
    writeOrder(w, alternative, CREATOR_A, Optional.empty(), ADA_AMOUNT);
    return w.toByteArray();
  }

  private static byte[] datumWithTruncatedOrder() {
    CborWriter w = new CborWriter();
    writeConstr(w, 0, 1);
    writeConstr(w, 0, 3);
    w.writeBytes(CREATOR_A);
    w.writeBytes(new byte[0]);
    w.writeBytes(new byte[0]);
    return w.toByteArray();
  }

  private static byte[] datumWithNonBytesBuyPolicy() {
    CborWriter w = new CborWriter();
    writeConstr(w, 0, 1);
    writeConstr(w, 0, 4);
    w.writeBytes(CREATOR_A);
    writeConstr(w, 0, 0);
    w.writeBytes(new byte[0]);
    w.writeInteger(ADA_AMOUNT);
    return w.toByteArray();
  }

  private static byte[] datumWithNonIntBuyAmount() {
    CborWriter w = new CborWriter();
    writeConstr(w, 0, 1);
    writeConstr(w, 0, 4);
    w.writeBytes(CREATOR_A);
    w.writeBytes(new byte[0]);
    w.writeBytes(new byte[0]);
    w.writeBytes(new byte[0]);
    return w.toByteArray();
  }

  private static void writeOrder(
      CborWriter w,
      long alternative,
      byte[] creator,
      Optional<AssetId> requestedAsset,
      BigInteger amount) {
    byte[] policy = requestedAsset.map(AssetId::policyId).orElseGet(() -> new byte[0]);
    byte[] name = requestedAsset.map(AssetId::assetName).orElseGet(() -> new byte[0]);
    writeOrderRaw(w, alternative, creator, policy, name, amount);
  }

  private static void writeOrderRaw(
      CborWriter w,
      long alternative,
      byte[] creator,
      byte[] buyPolicy,
      byte[] buyTokenName,
      BigInteger amount) {
    writeConstr(w, alternative, 4);
    w.writeBytes(creator);
    w.writeBytes(buyPolicy);
    w.writeBytes(buyTokenName);
    w.writeInteger(amount);
  }

  private static byte[] redeemerDatum(Redeemer redeemer) {
    CborWriter w = new CborWriter();
    writeConstr(w, redeemer == Redeemer.CANCEL ? 0 : 1, 0);
    return w.toByteArray();
  }

  private static byte[] withTrailingByte(byte[] bytes) {
    byte[] out = new byte[bytes.length + 1];
    System.arraycopy(bytes, 0, out, 0, bytes.length);
    return out;
  }

  private static void writeAsset(CborWriter w, Optional<AssetId> asset) {
    writeConstr(w, 0, 2);
    if (asset.isEmpty()) {
      w.writeBytes(new byte[0]).writeBytes(new byte[0]);
    } else {
      w.writeBytes(asset.get().policyId()).writeBytes(asset.get().assetName());
    }
  }

  private static void writeConstr(CborWriter w, long alternative, long fields) {
    if (alternative >= 0 && alternative <= 6) {
      w.writeTag(121 + alternative).writeArrayHeader(fields);
    } else {
      w.writeTag(102).writeArrayHeader(2).writeUInt(alternative).writeArrayHeader(fields);
    }
  }

  private static Properties loadProperties(String resource) {
    Properties p = new Properties();
    try (InputStream in = MuesliSwapOrderBookFillDecoderTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + resource, e);
    }
    return p;
  }

  private static String required(Properties p, String key) {
    String value = p.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("missing " + key);
    }
    return value.trim();
  }

  private static byte[] orderAddress(String version) {
    return switch (version) {
      case "v1" -> scriptAddress(HEX.parseHex(MuesliSwapOrderBook.ORDER_V1_CRED_HEX));
      case "v1.1" -> scriptAddress(HEX.parseHex(MuesliSwapOrderBook.ORDER_V1_1_CRED_HEX));
      default -> throw new IllegalArgumentException("unknown order version " + version);
    };
  }

  private static byte[] scriptAddress(byte[] paymentCredential) {
    byte[] address = new byte[29];
    address[0] = 0x71;
    System.arraycopy(paymentCredential, 0, address, 1, paymentCredential.length);
    return address;
  }

  private enum Redeemer {
    CANCEL,
    FULL_MATCH
  }

  private record NamedDatum(String name, byte[] bytes) {}

  private record Scenario(
      long slot,
      long blockNo,
      OutputRef orderA,
      OutputRef orderB,
      Transaction tx,
      FixedIndex index) {
    IngestBlock block() {
      return new IngestBlock(Fixtures.point(slot, 0xD1), blockNo, List.of(Fixtures.btx(tx)));
    }
  }

  private record FixedIndex(Map<OutputRef, Match> matches, Map<String, byte[]> datums)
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
