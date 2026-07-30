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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** Transaction-context SundaeSwap V3 scoop reconstruction from durable mainnet fixtures. */
final class SundaeSwapV3TradeDecoderTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final SundaeSwapV3 DEF = new SundaeSwapV3();
  private static final SundaeSwapV3TradeDecoder DECODER = new SundaeSwapV3TradeDecoder();
  private static final FixtureCase NIGHT_USDM =
      loadCase(
          "/dex/sundae-v3/pools/night-usdm-before-ecbc.properties",
          "/dex/sundae-v3/orders/swap-night-usdm-11cc.properties",
          "/dex/sundae-v3/scoops/night-usdm-ecbc.properties");
  private static final FixtureCase NIGHT_USDA =
      loadCase(
          "/dex/sundae-v3/pools/night-usda-before-9ecf.properties",
          "/dex/sundae-v3/orders/swap-night-usda-d442.properties",
          "/dex/sundae-v3/scoops/night-usda-9ecf.properties");
  private static final FixtureCase ADA_ROBERT_KENNEDY =
      loadCase(
          "/dex/sundae-v3/pools/ada-robertkennedy-before-8b48.properties",
          "/dex/sundae-v3/orders/swap-robertkennedy-8eee.properties",
          "/dex/sundae-v3/scoops/ada-robertkennedy-8b48.properties");
  private static final PoolFixture ADA_ROBERT_KENNEDY_AFTER =
      loadPoolFixture("/dex/sundae-v3/pools/ada-robertkennedy-asymmetric.properties");
  private static final BigInteger ROBERT_KENNEDY_PAYOUT_OUTPUT_MIN_ADA =
      BigInteger.valueOf(2_000_000L);

  @Test
  void decodesRealNightUsdmScoopWhenConsumedOrderMatchesPoolDelta() {
    assertTrade(NIGHT_USDM);
  }

  @Test
  void decodesSameScoopFromDijkstraThreeElementProjection() {
    byte[] dijkstraStandalone = dijkstraStandalone(NIGHT_USDM.scoop().txCbor());
    assertEquals((byte) 0x83, dijkstraStandalone[0], "fixture is a three-element envelope");
    LedgerTransactionProjection.TransactionView projected =
        LedgerTransactionProjection.fromEraNeutralStandalone(dijkstraStandalone);

    DexTrade dijkstraTrade =
        DECODER
            .decodeConsumedOrders(
                NIGHT_USDM.scoop().slot(),
                NIGHT_USDM.scoop().blockNo(),
                NIGHT_USDM.tx(),
                projected,
                NIGHT_USDM.previousPool(),
                List.of(
                    new SundaeSwapV3TradeDecoder.ConsumedOrder(
                        NIGHT_USDM.order().ref(), NIGHT_USDM.order().inlineDatum())))
            .orElseThrow();

    assertEquals(
        decode(NIGHT_USDM, List.of(NIGHT_USDM.order().inlineDatum())).orElseThrow(),
        dijkstraTrade,
        "Conway and Dijkstra envelopes expose identical pool facts");
  }

  @Test
  void decodesRealNightUsdaScoopWhenConsumedOrderMatchesPoolDelta() {
    assertTrade(NIGHT_USDA);
  }

  @Test
  void decodesRealAdaRobertKennedyScoopWithAskFeeSide() {
    DexTrade trade =
        decode(ADA_ROBERT_KENNEDY, List.of(ADA_ROBERT_KENNEDY.order().inlineDatum())).orElseThrow();
    PoolState current = decodePool(ADA_ROBERT_KENNEDY_AFTER);

    assertEquals(Dex.SUNDAESWAP_V3, trade.dex());
    assertEquals(ADA_ROBERT_KENNEDY.previousPool().poolId(), trade.poolId());
    assertTrue(ADA_ROBERT_KENNEDY.previousPool().isAdaA());
    assertEquals(ADA_ROBERT_KENNEDY.order().offerAsset(), trade.assetIn(), "RobertKennedy in");
    assertEquals(ADA_ROBERT_KENNEDY.previousPool().assetB(), trade.assetIn());
    assertEquals(ADA_ROBERT_KENNEDY.scoop().expectedDeltaB(), trade.amountIn());
    assertEquals(ADA_ROBERT_KENNEDY.order().minimumReceiveAsset(), trade.assetOut(), "ADA out");
    assertEquals(ADA_ROBERT_KENNEDY.previousPool().assetA(), trade.assetOut());
    assertEquals(ADA_ROBERT_KENNEDY.scoop().expectedDeltaA().negate(), trade.amountOut());
    assertEquals(
        ADA_ROBERT_KENNEDY.scoop().expectedDeltaA(),
        current.reserveA().subtract(ADA_ROBERT_KENNEDY.previousPool().reserveA()));
    assertEquals(
        ADA_ROBERT_KENNEDY.scoop().expectedDeltaB(),
        current.reserveB().subtract(ADA_ROBERT_KENNEDY.previousPool().reserveB()));

    DexTrade.OrderDetail detail = trade.orderDetail().orElseThrow();
    assertEquals(ADA_ROBERT_KENNEDY.order().ref(), detail.orderRef());
    assertEquals(ADA_ROBERT_KENNEDY.order().offerAmount(), detail.grossInputAmount());
    assertEquals(trade.amountOut(), detail.grossOutputAmount());
    assertEquals(ADA_ROBERT_KENNEDY.order().minimumReceiveAmount(), detail.minimumOutputAmount());
    assertEquals(trade.amountOut(), detail.payoutAmount());
    assertEquals("ask", detail.feeSide(), "Sundae contracts define B -> A swaps as ask side");
    assertEquals(100, ADA_ROBERT_KENNEDY.previousPool().bidFeeNumerator());
    assertEquals(30, ADA_ROBERT_KENNEDY.previousPool().askFeeNumerator());
    assertTrue(ADA_ROBERT_KENNEDY.previousPool().hasDirectionalFees());
    assertEquals(
        ADA_ROBERT_KENNEDY.order().offerAmount().subtract(trade.amountIn()),
        ADA_ROBERT_KENNEDY
            .scoop()
            .orderOfferAmount()
            .subtract(ADA_ROBERT_KENNEDY.scoop().expectedDeltaB()),
        "fixture pins gross order offer minus net pool input");
    assertEquals(
        trade.amountOut().subtract(ADA_ROBERT_KENNEDY.order().minimumReceiveAmount()),
        ADA_ROBERT_KENNEDY
            .scoop()
            .expectedDeltaA()
            .negate()
            .subtract(ADA_ROBERT_KENNEDY.scoop().orderMinimumReceiveAmount()),
        "fixture pins actual payout above the order minimum receive");
  }

  @Test
  void matchesOfficialHistoricalGrossOutputOracleForAdaRobertKennedyScoop() {
    DexTrade trade =
        decode(ADA_ROBERT_KENNEDY, List.of(ADA_ROBERT_KENNEDY.order().inlineDatum())).orElseThrow();
    DexTrade.OrderDetail detail = trade.orderDetail().orElseThrow();
    ScoopFixture oracle = ADA_ROBERT_KENNEDY.scoop();

    assertEquals(oracle.oraclePoolId().orElseThrow(), trade.poolId());
    assertEquals(oracle.oracleOrderRef().orElseThrow(), detail.orderRef());
    assertEquals(oracle.oracleSpentTxId().orElseThrow(), trade.txId());
    assertEquals(oracle.oracleSlot().orElseThrow(), trade.slot());
    assertEquals(oracle.oracleOfferAmount().orElseThrow(), detail.grossInputAmount());
    assertEquals(oracle.oracleMinimumReceiveAmount().orElseThrow(), detail.minimumOutputAmount());
    assertEquals(oracle.oracleReceivedAmount().orElseThrow(), detail.grossOutputAmount());
    assertEquals(oracle.oracleReceivedAmount().orElseThrow(), detail.payoutAmount());
    assertEquals(oracle.oracleReceivedAmount().orElseThrow(), trade.amountOut());
  }

  @Test
  void rawScoopTransactionCborFixturesPinExpectedShapeAndSpendRedeemers() {
    for (FixtureCase c : List.of(NIGHT_USDM, NIGHT_USDA, ADA_ROBERT_KENNEDY)) {
      ConwayTx.DecodedTransaction decoded = ConwayTx.decodeTransaction(c.scoop().txCbor());
      Transaction tx = decoded.body();
      WitnessSet wits = decoded.witnessSet();

      assertTrue(decoded.valid(), c.scoop().txId());
      assertEquals(c.scoop().txId(), HEX.formatHex(tx.txId()), c.scoop().txId());
      assertEquals(c.scoop().expectedInputCount(), tx.inputs().size(), c.scoop().txId());
      assertEquals(c.scoop().expectedOutputCount(), tx.outputs().size(), c.scoop().txId());
      assertTrue(
          tx.inputs().stream()
              .map(Transaction.Input::toString)
              .anyMatch(c.scoop().consumedOrderRef()::equals),
          "raw transaction consumes the pinned order ref: " + c.scoop().txId());
      assertEquals(c.scoop().expectedRedeemerCount(), wits.redeemers().size(), c.scoop().txId());
      assertEquals(
          c.scoop().expectedSpendRedeemerIndices(),
          wits.redeemers().stream()
              .filter(r -> r.tag() == WitnessSet.Redeemer.Tag.SPEND)
              .map(WitnessSet.Redeemer::index)
              .sorted()
              .toList(),
          "spend redeemer indices: " + c.scoop().txId());
      assertTrue(
          wits.redeemers().stream()
              .filter(r -> r.tag() == WitnessSet.Redeemer.Tag.SPEND)
              .allMatch(r -> r.redeemerCbor() != null && r.redeemerCbor().length > 0),
          "spend redeemers retain raw Plutus data: " + c.scoop().txId());
    }
  }

  @Test
  void pinsOnChainPayoutOutputAnatomyForAdaRobertKennedyOracleRow() {
    DexTrade trade =
        decode(ADA_ROBERT_KENNEDY, List.of(ADA_ROBERT_KENNEDY.order().inlineDatum())).orElseThrow();
    ScoopFixture oracle = ADA_ROBERT_KENNEDY.scoop();
    Transaction tx = ADA_ROBERT_KENNEDY.tx();

    assertEquals(3, tx.outputs().size(), "fixture pins the full raw transaction output set");
    Transaction.Output payout = tx.outputs().get(1);
    BigInteger payoutCoin = BigInteger.valueOf(payout.value().coin());
    BigInteger returnedOfferRemainder =
        ADA_ROBERT_KENNEDY.order().offerAmount().subtract(trade.amountIn());

    assertEquals(
        oracle.oracleReceivedAmount().orElseThrow(),
        payoutCoin.subtract(ROBERT_KENNEDY_PAYOUT_OUTPUT_MIN_ADA),
        "official gross received amount is the lovelace above the returned payout min-ADA");
    assertEquals(
        returnedOfferRemainder,
        payout
            .value()
            .multiAsset()
            .quantities()
            .get(KalxasFixtures.toLedger(ADA_ROBERT_KENNEDY.order().offerAsset().orElseThrow())),
        "payout output returns the offer remainder not consumed by the pool");
    assertEquals(1, payout.value().multiAsset().quantities().size(), "no other payout assets");
    assertEquals(trade.amountOut(), oracle.oracleReceivedAmount().orElseThrow());
  }

  @Test
  void rejectsReserveDeltaOnlyTradeWithoutConsumedOrderDatum() {
    assertTrue(decode(NIGHT_USDM, List.of()).isEmpty());
  }

  @Test
  void rejectsConsumedOrderDatumForDifferentPoolOrOutputAsset() {
    assertTrue(decode(NIGHT_USDM, List.of(NIGHT_USDA.order().inlineDatum())).isEmpty());
  }

  @Test
  void rejectsDuplicateMatchingOrdersBecauseCurrentTradeShapeIsAggregateOnly() {
    byte[] datum = NIGHT_USDM.order().inlineDatum();

    assertTrue(decode(NIGHT_USDM, List.of(datum, datum)).isEmpty());
  }

  @Test
  void rejectsOrderWhoseOfferDoesNotCoverNetPoolInput() {
    PoolState previous = NIGHT_USDM.previousPool();
    PoolState adjustedPrevious =
        new PoolState(
            previous.dex(),
            previous.poolId(),
            previous.assetA(),
            previous.reserveA().subtract(BigInteger.valueOf(2)),
            previous.assetB(),
            previous.reserveB(),
            previous.feeNumerator(),
            previous.feeDenominator(),
            previous.bidFeeNumerator(),
            previous.bidFeeDenominator(),
            previous.askFeeNumerator(),
            previous.askFeeDenominator(),
            previous.slot(),
            previous.blockNo(),
            previous.txId());

    assertTrue(
        DECODER
            .decode(
                NIGHT_USDM.scoop().slot(),
                NIGHT_USDM.scoop().blockNo(),
                NIGHT_USDM.tx(),
                DexTestProjection.of(NIGHT_USDM.tx()),
                adjustedPrevious,
                List.of(NIGHT_USDM.order().inlineDatum()))
            .isEmpty());
  }

  @Test
  void rejectsNonSwapOrderVariantsEvenWhenPoolIdMatchesTheScoop() {
    for (long alternative : List.of(0L, 2L, 3L, 4L, 5L)) {
      assertTrue(
          decode(NIGHT_USDM, List.of(nonSwapOrderDatum(NIGHT_USDM, alternative))).isEmpty(),
          "non-swap order alternative " + alternative + " must not reconstruct a trade");
    }
  }

  @Test
  void rejectsMalformedConsumedOrderDatumWithoutThrowing() {
    assertTrue(decode(NIGHT_USDM, List.of(new byte[] {0x01, 0x02})).isEmpty());
    assertTrue(decode(NIGHT_USDM, List.of(orderDatumWithPoolIdLength(27))).isEmpty());
  }

  @Test
  void rejectsMalformedCurrentPoolDatumWithoutThrowing() {
    Transaction malformedCurrentPool = withOutputDatum(NIGHT_USDM.tx(), 0, new byte[] {0x01, 0x02});

    assertTrue(
        DECODER
            .decode(
                NIGHT_USDM.scoop().slot(),
                NIGHT_USDM.scoop().blockNo(),
                malformedCurrentPool,
                DexTestProjection.of(malformedCurrentPool),
                NIGHT_USDM.previousPool(),
                List.of(NIGHT_USDM.order().inlineDatum()))
            .isEmpty());
  }

  @Test
  void rejectsRealScoopRedeemerPayloadsAsOrderDatumEvidence() {
    List<byte[]> redeemers =
        ConwayTx.decodeTransaction(NIGHT_USDM.scoop().txCbor()).witnessSet().redeemers().stream()
            .filter(r -> r.tag() == WitnessSet.Redeemer.Tag.SPEND)
            .map(WitnessSet.Redeemer::redeemerCbor)
            .toList();
    assertTrue(redeemers.size() >= 2, "fixture must include spend redeemers");

    for (byte[] redeemer : redeemers) {
      assertTrue(
          decode(NIGHT_USDM, List.of(redeemer)).isEmpty(),
          "redeemer payload is not a consumed order datum");
    }
  }

  private static void assertTrade(FixtureCase c) {
    DexTrade trade = decode(c, List.of(c.order().inlineDatum())).orElseThrow();

    assertEquals(Dex.SUNDAESWAP_V3, trade.dex());
    assertEquals(c.previousPool().poolId(), trade.poolId());
    assertEquals(c.previousPool().assetA(), trade.assetIn(), "these fixtures are NIGHT in");
    assertEquals(c.order().offerAsset(), trade.assetIn());
    assertEquals(c.scoop().expectedDeltaA(), trade.amountIn());
    assertEquals(c.previousPool().assetB(), trade.assetOut(), "these fixtures are stablecoin out");
    assertEquals(c.order().minimumReceiveAsset(), trade.assetOut());
    assertEquals(c.scoop().expectedDeltaB().negate(), trade.amountOut());
    assertEquals(c.scoop().slot(), trade.slot());
    assertEquals(c.scoop().blockNo(), trade.blockNo());
    assertEquals(c.scoop().txId(), trade.txId());
    assertEquals(c.scoop().consumedOrderRef(), c.order().ref());
    DexTrade.OrderDetail detail = trade.orderDetail().orElseThrow();
    assertEquals(c.order().ref(), detail.orderRef());
    assertEquals(c.order().offerAmount(), detail.grossInputAmount());
    assertEquals(trade.amountOut(), detail.grossOutputAmount());
    assertEquals(c.order().minimumReceiveAmount(), detail.minimumOutputAmount());
    assertEquals(trade.amountOut(), detail.payoutAmount());
    assertEquals("symmetric", detail.feeSide());
    assertEquals(
        c.previousPoolFixture().bidFee(),
        c.previousPoolFixture().askFee(),
        "current real scoop fixtures stay inside the symmetric-fee gate");
    assertEquals(c.previousPoolFixture().bidFee(), c.previousPool().feeNumerator());
    assertEquals(10_000, c.previousPool().feeDenominator());
    assertEquals(c.previousPoolFixture().bidFee(), c.previousPool().bidFeeNumerator());
    assertEquals(c.previousPoolFixture().askFee(), c.previousPool().askFeeNumerator());
    assertEquals(c.scoop().orderOfferAmount(), c.order().offerAmount());
    assertEquals(c.scoop().orderMinimumReceiveAmount(), c.order().minimumReceiveAmount());
    assertEquals(
        c.order().offerAmount().subtract(trade.amountIn()),
        c.scoop().orderOfferAmount().subtract(c.scoop().expectedDeltaA()),
        "fixture pins gross order offer minus net pool input");
    assertEquals(
        trade.amountOut().subtract(c.order().minimumReceiveAmount()),
        c.scoop().expectedDeltaB().negate().subtract(c.scoop().orderMinimumReceiveAmount()),
        "fixture pins actual payout above the order minimum receive");
    assertTrue(
        c.order().offerAmount().compareTo(trade.amountIn()) >= 0,
        "current DexTrade stores net pool input, not exact gross order input");
    assertTrue(
        trade.amountOut().compareTo(c.order().minimumReceiveAmount()) >= 0,
        "current DexTrade stores observed pool output, not just the order minimum");
  }

  private static Optional<DexTrade> decode(FixtureCase c, List<byte[]> orderDatums) {
    return DECODER.decodeConsumedOrders(
        c.scoop().slot(),
        c.scoop().blockNo(),
        c.tx(),
        LedgerTransactionProjection.fromEraNeutralStandalone(c.scoop().txCbor()),
        c.previousPool(),
        orderDatums.stream()
            .map(datum -> new SundaeSwapV3TradeDecoder.ConsumedOrder(orderRef(c, datum), datum))
            .toList());
  }

  private static byte[] dijkstraStandalone(byte[] conwayStandalone) {
    ConwayTx.DecodedTransaction decoded = ConwayTx.decodeTransaction(conwayStandalone);
    CborWriter writer =
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(decoded.rawBody())
            .writeEncoded(decoded.rawWitnessSet());
    if (decoded.rawAuxiliaryData() == null) {
      writer.writeNull();
    } else {
      writer.writeEncoded(decoded.rawAuxiliaryData());
    }
    return writer.toByteArray();
  }

  private static String orderRef(FixtureCase c, byte[] datum) {
    return java.util.Arrays.equals(datum, c.order().inlineDatum()) ? c.order().ref() : "";
  }

  private static FixtureCase loadCase(
      String beforePoolResource, String orderResource, String scoopResource) {
    PoolFixture before = loadPoolFixture(beforePoolResource);
    OrderFixture order = loadOrderFixture(orderResource);
    ScoopFixture scoop = loadScoopFixture(scoopResource);
    PoolState previousPool = decodePool(before);
    Transaction tx = ConwayTx.decodeTransaction(scoop.txCbor()).body();
    assertEquals(scoop.txId(), HEX.formatHex(tx.txId()));
    assertEquals(before.poolIdHex(), previousPool.poolId());
    assertEquals(Optional.of(before.poolIdHex()), order.poolId());
    assertEquals(
        scoop.consumedOrderRef(), order.ref(), "fixture files agree on consumed order ref");
    return new FixtureCase(before, previousPool, order, scoop, tx);
  }

  private static PoolState decodePool(PoolFixture fixture) {
    return DEF.decodePool(
            fixture.value(),
            fixture.coin(),
            fixture.inlineDatum(),
            fixture.slot(),
            fixture.blockNo(),
            fixture.txId())
        .orElseThrow();
  }

  private static PoolFixture loadPoolFixture(String resource) {
    Properties p = load(resource);
    return new PoolFixture(
        required(p, "tx_id"),
        required(p, "pool_id"),
        asset(SundaeSwapV3.POOL_POLICY, hex(p, "pool_nft_name")),
        assetRef(p, "asset_a"),
        bigInt(p, "asset_a_quantity"),
        assetRef(p, "asset_b"),
        bigInt(p, "asset_b_quantity"),
        longValue(p, "coin"),
        intValue(p, "bid_fee"),
        intValue(p, "ask_fee"),
        hex(p, "inline_datum"),
        longValue(p, "slot"),
        longValue(p, "block_no"));
  }

  private static OrderFixture loadOrderFixture(String resource) {
    Properties p = load(resource);
    String txId = required(p, "tx_id");
    long outputIndex = longValue(p, "output_index");
    return new OrderFixture(
        txId + "#" + outputIndex,
        Optional.of(required(p, "pool_id")),
        hex(p, "inline_datum"),
        assetRef(p, "offer"),
        bigInt(p, "offer_amount"),
        assetRef(p, "minimum_receive"),
        bigInt(p, "minimum_receive_amount"));
  }

  private static ScoopFixture loadScoopFixture(String resource) {
    Properties p = load(resource);
    return new ScoopFixture(
        required(p, "tx_id"),
        required(p, "consumed_order_ref"),
        longValue(p, "slot"),
        longValue(p, "block_no"),
        bigInt(p, "expected_delta_a"),
        bigInt(p, "expected_delta_b"),
        bigInt(p, "order_offer_amount"),
        bigInt(p, "order_minimum_receive_amount"),
        optional(p, "oracle_pool_id"),
        optional(p, "oracle_order_ref"),
        optional(p, "oracle_spent_tx_id"),
        optionalLong(p, "oracle_slot"),
        optionalBigInt(p, "oracle_offer_amount"),
        optionalBigInt(p, "oracle_minimum_receive_amount"),
        optionalBigInt(p, "oracle_received_amount"),
        intValue(p, "expected_input_count"),
        intValue(p, "expected_output_count"),
        intValue(p, "expected_redeemer_count"),
        intList(p, "expected_spend_redeemer_indices"),
        hex(p, "tx_cbor"));
  }

  private static byte[] nonSwapOrderDatum(FixtureCase c, long orderAlternative) {
    CborWriter w = new CborWriter();
    w.writeTag(121).writeArrayHeader(6);
    writePoolIdent(w, Optional.of(HEX.parseHex(c.previousPool().poolId())));
    writeIgnoredOwner(w);
    w.writeUInt(2_000_000L);
    writeIgnoredDestination(w);
    writeConstr(w, orderAlternative, 0);
    w.writeUInt(0);
    return w.toByteArray();
  }

  private static byte[] orderDatumWithPoolIdLength(int n) {
    CborWriter w = new CborWriter();
    w.writeTag(121).writeArrayHeader(6);
    writePoolIdent(w, Optional.of(new byte[n]));
    writeIgnoredOwner(w);
    w.writeUInt(2_000_000L);
    writeIgnoredDestination(w);
    writeConstr(w, 1, 2);
    writeSingleton(w, Optional.empty(), 1);
    writeSingleton(w, NIGHT_USDM.previousPool().assetB(), 1);
    w.writeUInt(0);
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

  private static void writeSingleton(CborWriter w, Optional<AssetId> asset, long amount) {
    w.writeArrayHeader(3);
    if (asset.isEmpty()) {
      w.writeBytes(new byte[0]).writeBytes(new byte[0]);
    } else {
      w.writeBytes(asset.get().policyId()).writeBytes(asset.get().assetName());
    }
    w.writeUInt(amount);
  }

  private static Transaction withOutputDatum(Transaction tx, int outputIndex, byte[] inlineDatum) {
    List<Transaction.Output> outputs = new ArrayList<>(tx.outputs());
    Transaction.Output original = outputs.get(outputIndex);
    outputs.set(
        outputIndex,
        new Transaction.Output(
            original.address(),
            original.value(),
            original.serializedSize(),
            original.valueSize(),
            original.referenceScript(),
            original.referenceScriptHash(),
            new Transaction.Output.OutputDatum(null, inlineDatum),
            original.refScriptSize()));
    return new Transaction(
        tx.txId(),
        tx.inputs(),
        List.copyOf(outputs),
        tx.fee(),
        tx.withdrawals(),
        tx.donation(),
        tx.certificates(),
        tx.collateral(),
        tx.requiredSigners(),
        tx.validityInterval(),
        tx.mint(),
        tx.referenceInputs(),
        tx.networkId(),
        tx.currentTreasuryValue(),
        tx.requiredKeyWitnesses(),
        tx.withdrawalEntries(),
        tx.requiredScriptWitnesses(),
        tx.hasGovernanceActions(),
        tx.governance());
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

  private static Properties load(String resource) {
    Properties p = new Properties();
    try (InputStream in = SundaeSwapV3TradeDecoderTest.class.getResourceAsStream(resource)) {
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

  private static long longValue(Properties p, String key) {
    return Long.parseLong(required(p, key));
  }

  private static int intValue(Properties p, String key) {
    return Integer.parseInt(required(p, key));
  }

  private static List<Integer> intList(Properties p, String key) {
    return Arrays.stream(required(p, key).split(","))
        .map(String::trim)
        .map(Integer::parseInt)
        .toList();
  }

  private static BigInteger bigInt(Properties p, String key) {
    return new BigInteger(required(p, key));
  }

  private static Optional<BigInteger> optionalBigInt(Properties p, String key) {
    return optional(p, key).map(BigInteger::new);
  }

  private static Optional<Long> optionalLong(Properties p, String key) {
    return optional(p, key).map(Long::parseLong);
  }

  private static Optional<String> optional(Properties p, String key) {
    String value = p.getProperty(key);
    return value == null || value.isBlank() ? Optional.empty() : Optional.of(value.trim());
  }

  private static String required(Properties p, String key) {
    String value = p.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("missing " + key);
    }
    return value.trim();
  }

  private record FixtureCase(
      PoolFixture previousPoolFixture,
      PoolState previousPool,
      OrderFixture order,
      ScoopFixture scoop,
      Transaction tx) {}

  private record PoolFixture(
      String txId,
      String poolIdHex,
      AssetId poolNft,
      Optional<AssetId> assetA,
      BigInteger assetAQuantity,
      Optional<AssetId> assetB,
      BigInteger assetBQuantity,
      long coin,
      int bidFee,
      int askFee,
      byte[] inlineDatum,
      long slot,
      long blockNo) {
    MultiAsset value() {
      Map<AssetId, BigInteger> quantities = new LinkedHashMap<>();
      quantities.put(poolNft, BigInteger.ONE);
      assetA.ifPresent(asset -> quantities.put(asset, assetAQuantity));
      assetB.ifPresent(asset -> quantities.put(asset, assetBQuantity));
      return new MultiAsset(quantities);
    }
  }

  private record OrderFixture(
      String ref,
      Optional<String> poolId,
      byte[] inlineDatum,
      Optional<AssetId> offerAsset,
      BigInteger offerAmount,
      Optional<AssetId> minimumReceiveAsset,
      BigInteger minimumReceiveAmount) {}

  private record ScoopFixture(
      String txId,
      String consumedOrderRef,
      long slot,
      long blockNo,
      BigInteger expectedDeltaA,
      BigInteger expectedDeltaB,
      BigInteger orderOfferAmount,
      BigInteger orderMinimumReceiveAmount,
      Optional<String> oraclePoolId,
      Optional<String> oracleOrderRef,
      Optional<String> oracleSpentTxId,
      Optional<Long> oracleSlot,
      Optional<BigInteger> oracleOfferAmount,
      Optional<BigInteger> oracleMinimumReceiveAmount,
      Optional<BigInteger> oracleReceivedAmount,
      int expectedInputCount,
      int expectedOutputCount,
      int expectedRedeemerCount,
      List<Integer> expectedSpendRedeemerIndices,
      byte[] txCbor) {}
}
