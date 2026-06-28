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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.InMemoryIndex.MetadataEntry;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.OutputRef;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.ScriptEntry;
import com.zw3rk.bean.index.TxRecord;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/** Local synthetic MuesliSwap legacy order-book fill decoder coverage without public registration. */
final class MuesliSwapOrderBookFillDecoderTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final MuesliSwapOrderBookFillDecoder DECODER =
      new MuesliSwapOrderBookFillDecoder();
  private static final AssetId MILK = Fixtures.asset(0xA1, "MILK");
  private static final AssetId EXTRA = Fixtures.asset(0xE3, "EXTRA");
  private static final BigInteger MILK_AMOUNT = BigInteger.valueOf(50_000_000L);
  private static final BigInteger ADA_AMOUNT = BigInteger.valueOf(12_000_000L);
  private static final long NATIVE_OFFER_MIN_ADA = 1_900_000L;
  private static final long NATIVE_PAYOUT_ADA = 1_500_000L;
  private static final byte[] CREATOR_A = Fixtures.baseAddress(0x31, 0x41);
  private static final byte[] CREATOR_B = Fixtures.baseAddress(0x32, 0x42);
  private static final byte[] ORDER_A_DATUM = orderDatum(CREATOR_A, Optional.empty(), ADA_AMOUNT);
  private static final byte[] ORDER_B_DATUM =
      orderDatum(CREATOR_B, Optional.of(MILK), MILK_AMOUNT);
  private static final byte[] ORDER_B_DATUM_HASH = Blake2b.hash256(ORDER_B_DATUM);

  @Test
  void decodesStrictTwoOrderFullMatchRowsFromSyntheticContext() {
    Scenario s = fullMatchScenario();

    List<DexOrderBookFill> fills = DECODER.decode(s.slot(), s.blockNo(), s.tx(), s.index());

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
    assertEquals(BigInteger.ZERO, adaOffer.containedFee(), "required payout ADA is not fill volume");
    assertEquals(HEX.formatHex(CREATOR_B), adaOffer.payoutAddress());
    assertEquals(HEX.formatHex(s.tx().txId()) + "#1", adaOffer.payoutRef());
    assertEquals(s.slot(), adaOffer.slot());
    assertEquals(s.blockNo(), adaOffer.blockNo());

    assertFalse(
        DexRegistry.mainnet().defs().stream().anyMatch(d -> d.dex() == Dex.MUESLISWAP_ORDERBOOK));
  }

  @Test
  void nativeOfferContainingMinAdaDecodesAsTokenOnly() {
    Scenario s = fullMatchScenario();

    List<DexOrderBookFill> fills = DECODER.decode(s.slot(), s.blockNo(), s.tx(), s.index());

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
  void nativeOfferWithWrongContainedAdaFailsClosed() {
    for (long coin : List.of(0L, NATIVE_OFFER_MIN_ADA - 1, NATIVE_OFFER_MIN_ADA + 1)) {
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

      assertTrue(
          DECODER.decode(s.slot(), s.blockNo(), s.tx(), s.index()).isEmpty(),
          "native order offer must carry exact contained ADA: " + coin);
    }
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
  void cancelRedeemersDoNotEmitFillRows() {
    Scenario s = fullMatchScenario(Redeemer.CANCEL, Redeemer.CANCEL, "v1", ADA_AMOUNT);

    assertTrue(DECODER.decode(s.slot(), s.blockNo(), s.tx(), s.index()).isEmpty());
  }

  @Test
  void mixedOrderVersionsFailClosed() {
    Scenario s = fullMatchScenario(Redeemer.FULL_MATCH, Redeemer.FULL_MATCH, "v1.1", ADA_AMOUNT);

    assertTrue(DECODER.decode(s.slot(), s.blockNo(), s.tx(), s.index()).isEmpty());
  }

  @Test
  void underpaidCreatorPayoutFailsClosed() {
    Scenario s =
        fullMatchScenario(
            Redeemer.FULL_MATCH,
            Redeemer.FULL_MATCH,
            "v1",
            ADA_AMOUNT.subtract(BigInteger.ONE));

    assertTrue(DECODER.decode(s.slot(), s.blockNo(), s.tx(), s.index()).isEmpty());
  }

  @Test
  void nativeCreatorPayoutMissingRequiredAdaFailsClosed() {
    Scenario s =
        fullMatchScenario(
            Redeemer.FULL_MATCH, Redeemer.FULL_MATCH, "v1", ADA_AMOUNT, 0, 1, 0L);

    assertTrue(DECODER.decode(s.slot(), s.blockNo(), s.tx(), s.index()).isEmpty());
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

    assertTrue(DECODER.decode(s.slot(), s.blockNo(), s.tx(), s.index()).isEmpty());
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

    assertTrue(DECODER.decode(s.slot(), s.blockNo(), s.tx(), s.index()).isEmpty());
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
        DECODER.decode(s.slot(), s.blockNo(), ambiguousPayoutTx, s.index()).isEmpty(),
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
          DECODER.decode(s.slot(), s.blockNo(), s.tx(), s.index()).isEmpty(),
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
          DECODER.decode(s.slot(), s.blockNo(), s.tx(), s.index()).isEmpty(),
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
        DECODER.decode(s.slot(), s.blockNo(), s.tx(), index).isEmpty(),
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
        DECODER.decode(s.slot(), s.blockNo(), oneOrderTx, s.index()).isEmpty(),
        "strict synthetic FullMatch decoding requires exactly two order inputs");
  }

  @Test
  void missingHashDatumFailsClosed() {
    Scenario s = fullMatchScenario();
    FixedIndex index = new FixedIndex(s.index().matches(), Map.of());

    assertTrue(
        DECODER.decode(s.slot(), s.blockNo(), s.tx(), index).isEmpty(),
        "hash-only orders must have the resolved datum in the context index");
  }

  @Test
  void malformedHashDatumFailsClosed() {
    Scenario s = fullMatchScenario();
    FixedIndex index =
        new FixedIndex(s.index().matches(), Map.of(HEX.formatHex(ORDER_B_DATUM_HASH), new byte[] {1}));

    assertTrue(
        DECODER.decode(s.slot(), s.blockNo(), s.tx(), index).isEmpty(),
        "malformed resolved order datums must not produce fill rows");
  }

  @Test
  void hashOnlyDatumMismatchFailsClosed() {
    Scenario s = fullMatchScenario();
    FixedIndex index =
        new FixedIndex(
            s.index().matches(), Map.of(HEX.formatHex(ORDER_B_DATUM_HASH), withTrailingByte(ORDER_B_DATUM)));

    assertTrue(
        DECODER.decode(s.slot(), s.blockNo(), s.tx(), index).isEmpty(),
        "resolved hash-only order datum bytes must match the datum hash on the spent output");
  }

  @Test
  void spentRedeemerIndexDoesNotNeedToMatchRawInputPosition() {
    Scenario s =
        fullMatchScenario(
            Redeemer.FULL_MATCH, Redeemer.FULL_MATCH, "v1", ADA_AMOUNT, 1, 0);

    assertEquals(2, DECODER.decode(s.slot(), s.blockNo(), s.tx(), s.index()).size());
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
        DECODER.decode(
            base.slot(), base.blockNo(), tx, new FixedIndex(matches, base.index().datums()));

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
        DECODER
            .decode(s.slot(), s.blockNo(), s.tx(), new FixedIndex(matches, s.index().datums()))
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
        DECODER.decode(
                base.slot(), base.blockNo(), tx, new FixedIndex(matches, base.index().datums()))
            .isEmpty());
  }

  private static Scenario fullMatchScenario() {
    return fullMatchScenario(Redeemer.FULL_MATCH, Redeemer.FULL_MATCH, "v1", ADA_AMOUNT);
  }

  private static Scenario fullMatchScenario(
      Redeemer orderARedeemer, Redeemer orderBRedeemer, String orderBVersion, BigInteger adaPayout) {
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
                    CREATOR_A, new Transaction.Value(adaPayout.longValueExact(), MultiAsset.EMPTY)),
                new Transaction.Output(
                    CREATOR_B,
                    new Transaction.Value(
                        nativePayoutAda, nativePayoutAssets))),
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
            Match.DatumRef.ofInline(Fixtures.hash32((int) ref.index() + 0x20), inlineDatum),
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

  private static byte[] orderDatum(byte[] creator, Optional<AssetId> requestedAsset, BigInteger amount) {
    CborWriter w = new CborWriter();
    writeConstr(w, 0, 3);
    w.writeBytes(creator);
    writeAsset(w, requestedAsset);
    w.writeInteger(amount);
    return w.toByteArray();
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
