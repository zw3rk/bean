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
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/** Local synthetic GeniusYield V2 fixed-price order-book fill coverage. */
final class GeniusYieldOrderBookFillDecoderTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final GeniusYieldOrderBookFillDecoder DECODER =
      new GeniusYieldOrderBookFillDecoder();

  private static List<DexOrderBookFill> decode(
      long slot, long blockNo, Transaction tx, QueryIndex index) {
    return DECODER.decode(slot, blockNo, tx, DexTestProjection.of(tx), index);
  }

  private static final AssetId NIGHT = KalxasFixtures.asset(0xA1, "NIGHT");
  private static final AssetId USDA = KalxasFixtures.asset(0xB2, "USDA");
  private static final AssetId EXTRA = KalxasFixtures.asset(0xE3, "EXTRA");
  private static final byte[] ORDER_NFT_NAME = HEX.parseHex("4f52444552303031");
  private static final byte[] ORDER_NFT_NAME_TWO = HEX.parseHex("4f52444552303032");
  private static final byte[] WRONG_ORDER_NFT_NAME = HEX.parseHex("4f52444552303033");
  private static final byte[] ORDER_NFT_POLICY =
      HEX.parseHex(GeniusYieldOrderBookAudit.V2_ORDER_MINT_HASH);
  private static final BigInteger ADA_AMOUNT = new BigInteger("6131300006");
  private static final BigInteger NIGHT_AMOUNT = new BigInteger("7219555968259");
  private static final BigInteger USDA_AMOUNT = new BigInteger("224013540182");
  private static final long MIN_DEPOSIT = 2_000_000L;
  private static final long MAKER_FLAT_FEE = 12L;
  private static final long TAKER_FEE = 34L;
  private static final long TX_SLOT = 13_598_080L;
  private static final long VALID_FROM = 13_598_000L;
  private static final long VALID_UNTIL = 13_598_200L;
  private static final byte[] CREATOR = Fixtures.baseAddress(0x31, 0x41);
  private static final byte[] CREATOR_TWO = Fixtures.baseAddress(0x32, 0x42);
  private static final byte[] ORDER_DATUM =
      orderDatum(CREATOR, Optional.of(NIGHT), NIGHT_AMOUNT, Optional.of(USDA), USDA_AMOUNT, 0);
  private static final byte[] ORDER_DATUM_HASH = Blake2b.hash256(ORDER_DATUM);
  private static final AssetId CONFIG_REF_NFT_V1 =
      GeniusYieldOrderBookAudit.refNft(GeniusYieldOrderBookAudit.REF_NFT_V1_NAME);
  private static final AssetId CONFIG_REF_NFT_V1_1 =
      GeniusYieldOrderBookAudit.refNft(GeniusYieldOrderBookAudit.REF_NFT_V1_1_NAME);

  @Test
  void decodesSyntheticV2FixedPriceFillFromTransactionContext() {
    Scenario s = scenario();

    List<DexOrderBookFill> fills = decode(s.slot(), s.blockNo(), s.tx(), s.index());

    assertEquals(1, fills.size());
    DexOrderBookFill fill = fills.getFirst();
    assertEquals(Dex.GENIUSYIELD, fill.dex());
    assertEquals(HEX.formatHex(s.tx().txId()), fill.txId());
    assertEquals(s.orderRef().txIdHex() + "#" + s.orderRef().index(), fill.orderRef());
    assertEquals(0, fill.fillIndex());
    assertEquals("v2-fixed", fill.orderVersion());
    assertEquals("FillOrder", fill.redeemerAction());
    assertEquals(s.configRef().txIdHex() + "#" + s.configRef().index(), fill.configRef());
    assertEquals(Optional.of(NIGHT), fill.assetIn());
    assertEquals(NIGHT_AMOUNT, fill.amountIn());
    assertEquals(Optional.of(USDA), fill.assetOut());
    assertEquals(USDA_AMOUNT, fill.amountOut());
    assertEquals(BigInteger.valueOf(MAKER_FLAT_FEE), fill.makerFee());
    assertEquals(BigInteger.valueOf(TAKER_FEE), fill.takerFee());
    assertEquals(BigInteger.valueOf(MAKER_FLAT_FEE + TAKER_FEE), fill.containedFee());
    assertEquals(HEX.formatHex(CREATOR), fill.payoutAddress());
    assertEquals(HEX.formatHex(s.tx().txId()) + "#0", fill.payoutRef());
    assertTrue(fill.oracleRef().isEmpty());
    assertEquals(s.slot(), fill.slot());
    assertEquals(s.blockNo(), fill.blockNo());
    assertFalse(DexRegistry.mainnet().defs().stream().anyMatch(d -> d.dex() == Dex.GENIUSYIELD));
  }

  @Test
  void decodesSyntheticAdaOfferFixedPriceFillFromTransactionContext() {
    Scenario s =
        scenario(
            orderDatum(CREATOR, Optional.empty(), ADA_AMOUNT, Optional.of(USDA), USDA_AMOUNT, 0),
            ADA_AMOUNT.add(BigInteger.valueOf(MIN_DEPOSIT)).longValueExact(),
            MultiAsset.EMPTY,
            MIN_DEPOSIT,
            new MultiAsset(Map.of(USDA, USDA_AMOUNT)));

    List<DexOrderBookFill> fills = decode(s.slot(), s.blockNo(), s.tx(), s.index());

    assertEquals(1, fills.size());
    DexOrderBookFill fill = fills.getFirst();
    assertTrue(fill.assetIn().isEmpty(), "ADA offer renders as empty asset_in");
    assertEquals(ADA_AMOUNT, fill.amountIn());
    assertEquals(Optional.of(USDA), fill.assetOut());
    assertEquals(USDA_AMOUNT, fill.amountOut());
    assertEquals(ADA_AMOUNT, fill.adaVolume().orElseThrow());
  }

  @Test
  void decodesSyntheticAdaPayoutFixedPriceFillFromTransactionContext() {
    Scenario s =
        scenario(
            orderDatum(CREATOR, Optional.of(NIGHT), NIGHT_AMOUNT, Optional.empty(), ADA_AMOUNT, 0),
            MIN_DEPOSIT,
            new MultiAsset(Map.of(NIGHT, NIGHT_AMOUNT)),
            ADA_AMOUNT.longValueExact(),
            MultiAsset.EMPTY);

    List<DexOrderBookFill> fills = decode(s.slot(), s.blockNo(), s.tx(), s.index());

    assertEquals(1, fills.size());
    DexOrderBookFill fill = fills.getFirst();
    assertEquals(Optional.of(NIGHT), fill.assetIn());
    assertEquals(NIGHT_AMOUNT, fill.amountIn());
    assertTrue(fill.assetOut().isEmpty(), "ADA payout renders as empty asset_out");
    assertEquals(ADA_AMOUNT, fill.amountOut());
    assertEquals(ADA_AMOUNT, fill.adaVolume().orElseThrow());
  }

  @Test
  void decodesMultipleSyntheticV2FixedPriceFillsFromOneTransactionContext() {
    OutputRef firstOrderRef = new OutputRef(Fixtures.txId(0xA1), 0);
    OutputRef secondOrderRef = new OutputRef(Fixtures.txId(0xA2), 1);
    OutputRef configRef = new OutputRef(Fixtures.txId(0xC1), 0);
    OutputRef referenceRef = new OutputRef(Fixtures.txId(0xC2), 1);
    byte[] secondDatum =
        orderDatum(
            CREATOR_TWO,
            ORDER_NFT_NAME_TWO,
            Optional.empty(),
            ADA_AMOUNT,
            Optional.of(USDA),
            USDA_AMOUNT,
            0);
    Transaction tx =
        tx(
            List.of(
                new Transaction.Input(firstOrderRef.txId(), firstOrderRef.index()),
                new Transaction.Input(secondOrderRef.txId(), secondOrderRef.index())),
            List.of(
                new Transaction.Input(configRef.txId(), configRef.index()),
                new Transaction.Input(referenceRef.txId(), referenceRef.index())),
            List.of(
                new Transaction.Output(
                    CREATOR,
                    transactionValue(MIN_DEPOSIT, new MultiAsset(Map.of(USDA, USDA_AMOUNT)))),
                new Transaction.Output(
                    CREATOR_TWO,
                    transactionValue(MIN_DEPOSIT, new MultiAsset(Map.of(USDA, USDA_AMOUNT))))));
    Map<OutputRef, Match> matches = new LinkedHashMap<>();
    matches.put(
        firstOrderRef,
        spentOrder(
            firstOrderRef,
            scriptAddress(HEX.parseHex(GeniusYieldOrderBookAudit.V2_ORDER_SPEND_CRED_HEX)),
            OrderDatumMode.INLINE,
            0,
            tx,
            Redeemer.FILL,
            MIN_DEPOSIT,
            new MultiAsset(Map.of(NIGHT, NIGHT_AMOUNT))));
    matches.put(
        secondOrderRef,
        spentOrder(
            secondOrderRef,
            scriptAddress(HEX.parseHex(GeniusYieldOrderBookAudit.V2_ORDER_SPEND_CRED_HEX)),
            OrderDatumMode.INLINE,
            0,
            tx,
            Redeemer.FILL,
            ADA_AMOUNT.add(BigInteger.valueOf(MIN_DEPOSIT)).longValueExact(),
            MultiAsset.EMPTY,
            ORDER_NFT_NAME_TWO,
            secondDatum));
    addConfigAndReference(matches, configRef, referenceRef);

    List<DexOrderBookFill> fills =
        decode(13_598_080L, 11_223_344L, tx, new FixedIndex(matches, Map.of()));

    assertEquals(2, fills.size());
    assertEquals(0, fills.get(0).fillIndex());
    assertEquals(firstOrderRef.txIdHex() + "#" + firstOrderRef.index(), fills.get(0).orderRef());
    assertEquals(HEX.formatHex(tx.txId()) + "#0", fills.get(0).payoutRef());
    assertEquals(Optional.of(NIGHT), fills.get(0).assetIn());
    assertEquals(1, fills.get(1).fillIndex());
    assertEquals(secondOrderRef.txIdHex() + "#" + secondOrderRef.index(), fills.get(1).orderRef());
    assertEquals(HEX.formatHex(tx.txId()) + "#1", fills.get(1).payoutRef());
    assertTrue(fills.get(1).assetIn().isEmpty());
    assertEquals(ADA_AMOUNT, fills.get(1).adaVolume().orElseThrow());
  }

  @Test
  void fillIndexesAreStableDecoderOutputOrdinalsNotRawInputPositions() {
    OutputRef firstNoiseRef = new OutputRef(Fixtures.txId(0x90), 0);
    OutputRef firstOrderRef = new OutputRef(Fixtures.txId(0xA1), 0);
    OutputRef secondNoiseRef = new OutputRef(Fixtures.txId(0x91), 1);
    OutputRef secondOrderRef = new OutputRef(Fixtures.txId(0xA2), 1);
    OutputRef configRef = new OutputRef(Fixtures.txId(0xC1), 0);
    OutputRef referenceRef = new OutputRef(Fixtures.txId(0xC2), 1);
    byte[] secondDatum =
        orderDatum(
            CREATOR_TWO,
            ORDER_NFT_NAME_TWO,
            Optional.empty(),
            ADA_AMOUNT,
            Optional.of(USDA),
            USDA_AMOUNT,
            0);
    Transaction tx =
        tx(
            List.of(
                new Transaction.Input(firstNoiseRef.txId(), firstNoiseRef.index()),
                new Transaction.Input(firstOrderRef.txId(), firstOrderRef.index()),
                new Transaction.Input(secondNoiseRef.txId(), secondNoiseRef.index()),
                new Transaction.Input(secondOrderRef.txId(), secondOrderRef.index())),
            List.of(
                new Transaction.Input(configRef.txId(), configRef.index()),
                new Transaction.Input(referenceRef.txId(), referenceRef.index())),
            List.of(
                new Transaction.Output(
                    CREATOR,
                    transactionValue(MIN_DEPOSIT, new MultiAsset(Map.of(USDA, USDA_AMOUNT)))),
                new Transaction.Output(
                    CREATOR_TWO,
                    transactionValue(MIN_DEPOSIT, new MultiAsset(Map.of(USDA, USDA_AMOUNT))))));
    Map<OutputRef, Match> matches = new LinkedHashMap<>();
    matches.put(
        firstNoiseRef,
        spentOrder(
            firstNoiseRef,
            scriptAddress(Fixtures.hash28(0x70)),
            OrderDatumMode.INLINE,
            0,
            tx,
            Redeemer.FILL,
            MIN_DEPOSIT,
            new MultiAsset(Map.of(NIGHT, NIGHT_AMOUNT))));
    matches.put(
        firstOrderRef,
        spentOrder(
            firstOrderRef,
            scriptAddress(HEX.parseHex(GeniusYieldOrderBookAudit.V2_ORDER_SPEND_CRED_HEX)),
            OrderDatumMode.INLINE,
            0,
            tx,
            Redeemer.FILL,
            MIN_DEPOSIT,
            new MultiAsset(Map.of(NIGHT, NIGHT_AMOUNT))));
    matches.put(
        secondNoiseRef,
        spentOrder(
            secondNoiseRef,
            scriptAddress(Fixtures.hash28(0x71)),
            OrderDatumMode.INLINE,
            0,
            tx,
            Redeemer.FILL,
            MIN_DEPOSIT,
            new MultiAsset(Map.of(NIGHT, NIGHT_AMOUNT))));
    matches.put(
        secondOrderRef,
        spentOrder(
            secondOrderRef,
            scriptAddress(HEX.parseHex(GeniusYieldOrderBookAudit.V2_ORDER_SPEND_CRED_HEX)),
            OrderDatumMode.INLINE,
            0,
            tx,
            Redeemer.FILL,
            ADA_AMOUNT.add(BigInteger.valueOf(MIN_DEPOSIT)).longValueExact(),
            MultiAsset.EMPTY,
            ORDER_NFT_NAME_TWO,
            secondDatum));
    addConfigAndReference(matches, configRef, referenceRef);

    List<DexOrderBookFill> fills =
        decode(13_598_080L, 11_223_344L, tx, new FixedIndex(matches, Map.of()));

    assertEquals(2, fills.size());
    assertEquals(0, fills.get(0).fillIndex());
    assertEquals(firstOrderRef.txIdHex() + "#" + firstOrderRef.index(), fills.get(0).orderRef());
    assertEquals(1, fills.get(1).fillIndex());
    assertEquals(secondOrderRef.txIdHex() + "#" + secondOrderRef.index(), fills.get(1).orderRef());
  }

  @Test
  void dexCntEnricherCanEmitLocalGeniusYieldRowsWithoutPoolsOrSwaps() {
    Scenario s = scenario();
    DexCntEnricher enricher =
        new DexCntEnricher(
            DexRegistry.empty(),
            s.index(),
            DexTransactionContextTradeDecoders.none(),
            DexTransactionContextOrderBookFillDecoders.geniusYieldOrderBook());

    DexCntEnricher.BlockDexRows rows = enricher.enrich(s.block());

    assertTrue(rows.pools().isEmpty());
    assertTrue(rows.swaps().isEmpty());
    assertEquals(1, rows.orderBookFills().size());
    String row = DexCntEnricher.orderBookFillRow("mainnet", rows.orderBookFills().getFirst());
    assertTrue(row.contains("\"dex\":\"GENIUSYIELD\""), row);
    assertTrue(row.contains("\"order_version\":\"v2-fixed\""), row);
    assertTrue(row.contains("\"amount_in\":7219555968259"), row);
    assertFalse(row.contains("\"pool_id\""), row);
  }

  @Test
  void defaultFactoryDoesNotEnableGeniusYieldFills() {
    Scenario s = scenario();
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
  }

  @Test
  void v11ConfigCredentialWithPinnedRefNftDecodesSyntheticFill() {
    Scenario s =
        withConfig(
            scenario(),
            GeniusYieldOrderBookAudit.CONFIG_V1_1_CRED_HEX,
            configValue(CONFIG_REF_NFT_V1_1, BigInteger.ONE));

    List<DexOrderBookFill> fills = decode(s.slot(), s.blockNo(), s.tx(), s.index());

    assertEquals(1, fills.size());
    assertEquals(
        s.configRef().txIdHex() + "#" + s.configRef().index(), fills.getFirst().configRef());
  }

  @Test
  void resolvesHashOnlyOrderDatumFromContextIndex() {
    Scenario s = scenario(OrderDatumMode.HASH, Redeemer.FILL, 0, true, true, false);

    assertEquals(1, decode(s.slot(), s.blockNo(), s.tx(), s.index()).size());
  }

  @Test
  void hashOnlyOrderDatumMismatchFailsClosed() {
    Scenario s = scenario(OrderDatumMode.HASH, Redeemer.FILL, 0, true, true, false);
    FixedIndex index =
        new FixedIndex(
            s.index().matches(),
            Map.of(HEX.formatHex(ORDER_DATUM_HASH), withTrailingByte(ORDER_DATUM)));

    assertTrue(
        decode(s.slot(), s.blockNo(), s.tx(), index).isEmpty(),
        "resolved hash-only order datum bytes must match the datum hash on the spent output");
  }

  @Test
  void cancelRedeemerFailsClosed() {
    Scenario s = scenario(OrderDatumMode.INLINE, Redeemer.CANCEL, 0, true, true, false);

    assertTrue(decode(s.slot(), s.blockNo(), s.tx(), s.index()).isEmpty());
  }

  @Test
  void malformedOrMissingDatumFailsClosed() {
    Scenario malformed = scenario(OrderDatumMode.MALFORMED, Redeemer.FILL, 0, true, true, false);
    Scenario missing = scenario(OrderDatumMode.NONE, Redeemer.FILL, 0, true, true, false);

    assertTrue(
        decode(malformed.slot(), malformed.blockNo(), malformed.tx(), malformed.index()).isEmpty());
    assertTrue(decode(missing.slot(), missing.blockNo(), missing.tx(), missing.index()).isEmpty());
  }

  @Test
  void unsupportedOraclePricingFailsClosed() {
    Scenario s = scenario(OrderDatumMode.INLINE, Redeemer.FILL, 1, true, true, false);

    assertTrue(decode(s.slot(), s.blockNo(), s.tx(), s.index()).isEmpty());
  }

  @Test
  void validityWindowMustContainTransactionSlot() {
    Scenario valid =
        scenarioWithDatum(
            orderDatum(
                CREATOR,
                Optional.of(NIGHT),
                NIGHT_AMOUNT,
                Optional.of(USDA),
                USDA_AMOUNT,
                0,
                TX_SLOT - 1,
                TX_SLOT + 1));
    Scenario notYetValid =
        scenarioWithDatum(
            orderDatum(
                CREATOR,
                Optional.of(NIGHT),
                NIGHT_AMOUNT,
                Optional.of(USDA),
                USDA_AMOUNT,
                0,
                TX_SLOT + 1,
                TX_SLOT + 100));
    Scenario expired =
        scenarioWithDatum(
            orderDatum(
                CREATOR,
                Optional.of(NIGHT),
                NIGHT_AMOUNT,
                Optional.of(USDA),
                USDA_AMOUNT,
                0,
                TX_SLOT - 100,
                TX_SLOT - 1));

    assertEquals(1, decode(valid.slot(), valid.blockNo(), valid.tx(), valid.index()).size());
    assertTrue(
        decode(notYetValid.slot(), notYetValid.blockNo(), notYetValid.tx(), notYetValid.index())
            .isEmpty());
    assertTrue(decode(expired.slot(), expired.blockNo(), expired.tx(), expired.index()).isEmpty());
  }

  @Test
  void missingOrMalformedValidityWindowFailsClosed() {
    Scenario missing = scenarioWithDatum(orderDatumWithoutValidity());
    Scenario negativeStart =
        scenarioWithDatum(
            orderDatum(
                CREATOR,
                Optional.of(NIGHT),
                NIGHT_AMOUNT,
                Optional.of(USDA),
                USDA_AMOUNT,
                0,
                -1,
                TX_SLOT + 1));
    Scenario startAfterEnd =
        scenarioWithDatum(
            orderDatum(
                CREATOR,
                Optional.of(NIGHT),
                NIGHT_AMOUNT,
                Optional.of(USDA),
                USDA_AMOUNT,
                0,
                TX_SLOT + 2,
                TX_SLOT + 1));

    assertTrue(decode(missing.slot(), missing.blockNo(), missing.tx(), missing.index()).isEmpty());
    assertTrue(
        decode(
                negativeStart.slot(),
                negativeStart.blockNo(),
                negativeStart.tx(),
                negativeStart.index())
            .isEmpty());
    assertTrue(
        decode(
                startAfterEnd.slot(),
                startAfterEnd.blockNo(),
                startAfterEnd.tx(),
                startAfterEnd.index())
            .isEmpty());
  }

  @Test
  void wrongOrderCredentialFailsClosed() {
    Scenario s = scenario(OrderDatumMode.INLINE, Redeemer.FILL, 0, true, true, true);

    assertTrue(decode(s.slot(), s.blockNo(), s.tx(), s.index()).isEmpty());
  }

  @Test
  void foreignSpendMetadataFailsClosed() {
    Scenario s = scenario();
    Transaction foreignSpendTx =
        tx(Fixtures.txId(0xE1), s.tx().inputs(), s.tx().referenceInputs(), s.tx().outputs());
    Map<OutputRef, Match> matches = new LinkedHashMap<>(s.index().matches());
    matches.put(
        s.orderRef(),
        spentOrder(
            s.orderRef(),
            scriptAddress(HEX.parseHex(GeniusYieldOrderBookAudit.V2_ORDER_SPEND_CRED_HEX)),
            OrderDatumMode.INLINE,
            0,
            foreignSpendTx,
            Redeemer.FILL,
            MIN_DEPOSIT,
            new MultiAsset(Map.of(NIGHT, NIGHT_AMOUNT))));

    assertTrue(
        decode(s.slot(), s.blockNo(), s.tx(), new FixedIndex(matches, s.index().datums()))
            .isEmpty(),
        "redeemers from a different spending transaction must not produce fill rows");
  }

  @Test
  void orderNftBoundaryFailsClosed() {
    Scenario s = scenario();
    AssetId correctOrderNft = new AssetId(ORDER_NFT_POLICY, ORDER_NFT_NAME);
    AssetId wrongPolicyOrderNft = new AssetId(Fixtures.hash28(0xE8), ORDER_NFT_NAME);
    AssetId wrongNameOrderNft = new AssetId(ORDER_NFT_POLICY, WRONG_ORDER_NFT_NAME);

    assertNoFillWithOrderValue(s, new MultiAsset(Map.of(NIGHT, NIGHT_AMOUNT)), "missing order NFT");
    assertNoFillWithOrderValue(
        s,
        new MultiAsset(Map.of(NIGHT, NIGHT_AMOUNT, wrongPolicyOrderNft, BigInteger.ONE)),
        "wrong order NFT policy");
    assertNoFillWithOrderValue(
        s,
        new MultiAsset(Map.of(NIGHT, NIGHT_AMOUNT, wrongNameOrderNft, BigInteger.ONE)),
        "wrong order NFT name");

    Map<AssetId, BigInteger> duplicatePolicy = new LinkedHashMap<>();
    duplicatePolicy.put(NIGHT, NIGHT_AMOUNT);
    duplicatePolicy.put(correctOrderNft, BigInteger.ONE);
    duplicatePolicy.put(wrongNameOrderNft, BigInteger.ONE);
    assertNoFillWithOrderValue(s, new MultiAsset(duplicatePolicy), "extra order-mint-policy asset");

    for (BigInteger quantity : List.of(BigInteger.ZERO, BigInteger.valueOf(-1))) {
      Map<AssetId, BigInteger> nonPositive = new LinkedHashMap<>();
      nonPositive.put(NIGHT, NIGHT_AMOUNT);
      nonPositive.put(correctOrderNft, quantity);
      assertNoFillWithOrderValue(
          s, new MultiAsset(nonPositive), "non-positive order NFT quantity: " + quantity);
    }
  }

  @Test
  void missingConfigOrReferenceContextFailsClosed() {
    Scenario noConfig = scenario(OrderDatumMode.INLINE, Redeemer.FILL, 0, false, true, false);
    Scenario noReference = scenario(OrderDatumMode.INLINE, Redeemer.FILL, 0, true, false, false);

    assertTrue(
        decode(noConfig.slot(), noConfig.blockNo(), noConfig.tx(), noConfig.index()).isEmpty());
    assertTrue(
        decode(noReference.slot(), noReference.blockNo(), noReference.tx(), noReference.index())
            .isEmpty());
  }

  @Test
  void configAndReferenceMustBeReferenceInputs() {
    Scenario s = scenario();
    Transaction normalInputContext =
        tx(
            List.of(
                new Transaction.Input(s.orderRef().txId(), s.orderRef().index()),
                new Transaction.Input(s.configRef().txId(), s.configRef().index()),
                new Transaction.Input(s.referenceRef().txId(), s.referenceRef().index())),
            List.of(),
            s.tx().outputs());

    assertTrue(
        decode(s.slot(), s.blockNo(), normalInputContext, s.index()).isEmpty(),
        "config and reference context must come from reference inputs, not spent inputs");
  }

  @Test
  void configReferenceMustCarryExpectedVersionRefNft() {
    Scenario s = scenario();
    AssetId wrongPolicy = new AssetId(Fixtures.hash28(0xC9), CONFIG_REF_NFT_V1.assetName());
    AssetId wrongName =
        new AssetId(CONFIG_REF_NFT_V1.policyId(), mutated(CONFIG_REF_NFT_V1.assetName()));

    assertNoFillWithConfigValue(s, MultiAsset.EMPTY, "missing config ref NFT");
    assertNoFillWithConfigValue(
        s, configValue(wrongPolicy, BigInteger.ONE), "wrong config ref NFT policy");
    assertNoFillWithConfigValue(
        s, configValue(wrongName, BigInteger.ONE), "wrong config ref NFT name");
    for (BigInteger quantity : List.of(BigInteger.ZERO, BigInteger.TWO)) {
      assertNoFillWithConfigValue(
          s, configValue(CONFIG_REF_NFT_V1, quantity), "non-unit config ref NFT quantity");
    }
    Map<AssetId, BigInteger> pollutedConfig = new LinkedHashMap<>();
    pollutedConfig.put(CONFIG_REF_NFT_V1, BigInteger.ONE);
    pollutedConfig.put(EXTRA, BigInteger.ONE);
    assertNoFillWithConfigValue(s, new MultiAsset(pollutedConfig), "extra config reference asset");

    Scenario v11WithV1Nft =
        withConfig(
            s,
            GeniusYieldOrderBookAudit.CONFIG_V1_1_CRED_HEX,
            configValue(CONFIG_REF_NFT_V1, BigInteger.ONE));
    assertTrue(
        decode(v11WithV1Nft.slot(), v11WithV1Nft.blockNo(), v11WithV1Nft.tx(), v11WithV1Nft.index())
            .isEmpty(),
        "V1.1 config credential must require the V1.1 ref NFT name");
  }

  @Test
  void malformedConfigOrWrongReferenceCredentialFailsClosed() {
    Scenario s = scenario();
    Map<OutputRef, Match> malformedConfigMatches = new LinkedHashMap<>(s.index().matches());
    malformedConfigMatches.put(
        s.configRef(),
        unspent(
            s.configRef(),
            scriptAddress(HEX.parseHex(GeniusYieldOrderBookAudit.CONFIG_V1_CRED_HEX)),
            Match.DatumRef.ofInline(Fixtures.hash32(0xC5), new byte[] {0x01, 0x02}),
            configValue(CONFIG_REF_NFT_V1, BigInteger.ONE),
            0));

    assertTrue(
        decode(
                s.slot(),
                s.blockNo(),
                s.tx(),
                new FixedIndex(malformedConfigMatches, s.index().datums()))
            .isEmpty(),
        "malformed config reference input must not produce fill rows");

    Map<OutputRef, Match> wrongReferenceMatches = new LinkedHashMap<>(s.index().matches());
    wrongReferenceMatches.put(
        s.referenceRef(),
        unspent(
            s.referenceRef(),
            scriptAddress(Fixtures.hash28(0xC5)),
            Match.DatumRef.NONE,
            MultiAsset.EMPTY,
            0));

    assertTrue(
        decode(
                s.slot(),
                s.blockNo(),
                s.tx(),
                new FixedIndex(wrongReferenceMatches, s.index().datums()))
            .isEmpty(),
        "reference input must use the pinned GeniusYield reference credential");
  }

  @Test
  void duplicateConfigOrReferenceContextFailsClosed() {
    Scenario s = scenario();
    OutputRef duplicateConfigRef = new OutputRef(Fixtures.txId(0xC3), 2);
    Transaction duplicateConfigTx =
        tx(
            s.tx().inputs(),
            List.of(
                new Transaction.Input(s.configRef().txId(), s.configRef().index()),
                new Transaction.Input(duplicateConfigRef.txId(), duplicateConfigRef.index()),
                new Transaction.Input(s.referenceRef().txId(), s.referenceRef().index())),
            s.tx().outputs());
    Map<OutputRef, Match> configMatches = new LinkedHashMap<>(s.index().matches());
    configMatches.put(
        duplicateConfigRef,
        unspent(
            duplicateConfigRef,
            scriptAddress(HEX.parseHex(GeniusYieldOrderBookAudit.CONFIG_V1_1_CRED_HEX)),
            Match.DatumRef.ofInline(Fixtures.hash32(0xC3), configDatum()),
            configValue(CONFIG_REF_NFT_V1_1, BigInteger.ONE),
            0));

    assertTrue(
        decode(
                s.slot(),
                s.blockNo(),
                duplicateConfigTx,
                new FixedIndex(configMatches, s.index().datums()))
            .isEmpty());

    OutputRef duplicateReferenceRef = new OutputRef(Fixtures.txId(0xC4), 3);
    Transaction duplicateReferenceTx =
        tx(
            s.tx().inputs(),
            List.of(
                new Transaction.Input(s.configRef().txId(), s.configRef().index()),
                new Transaction.Input(s.referenceRef().txId(), s.referenceRef().index()),
                new Transaction.Input(duplicateReferenceRef.txId(), duplicateReferenceRef.index())),
            s.tx().outputs());
    Map<OutputRef, Match> referenceMatches = new LinkedHashMap<>(s.index().matches());
    referenceMatches.put(
        duplicateReferenceRef,
        unspent(
            duplicateReferenceRef,
            scriptAddress(HEX.parseHex(GeniusYieldOrderBookAudit.REFERENCE_CRED_HEX)),
            Match.DatumRef.NONE,
            MultiAsset.EMPTY,
            0));

    assertTrue(
        decode(
                s.slot(),
                s.blockNo(),
                duplicateReferenceTx,
                new FixedIndex(referenceMatches, s.index().datums()))
            .isEmpty());
  }

  @Test
  void ambiguousPayoutFailsClosed() {
    Scenario s = scenario();
    Transaction ambiguous =
        tx(
            s.tx().inputs(),
            s.tx().referenceInputs(),
            List.of(s.tx().outputs().getFirst(), s.tx().outputs().getFirst()));

    assertTrue(decode(s.slot(), s.blockNo(), ambiguous, s.index()).isEmpty());
  }

  @Test
  void partialFillShapedValuesFailClosedUntilRealSemanticsArePinned() {
    Scenario partialNativeOffer =
        scenario(
            ORDER_DATUM,
            MIN_DEPOSIT,
            new MultiAsset(Map.of(NIGHT, NIGHT_AMOUNT.subtract(BigInteger.ONE))),
            MIN_DEPOSIT,
            new MultiAsset(Map.of(USDA, USDA_AMOUNT)));
    Scenario partialNativePayout =
        scenario(
            ORDER_DATUM,
            MIN_DEPOSIT,
            new MultiAsset(Map.of(NIGHT, NIGHT_AMOUNT)),
            MIN_DEPOSIT,
            new MultiAsset(Map.of(USDA, USDA_AMOUNT.subtract(BigInteger.ONE))));
    Scenario partialAdaOffer =
        scenario(
            orderDatum(CREATOR, Optional.empty(), ADA_AMOUNT, Optional.of(USDA), USDA_AMOUNT, 0),
            ADA_AMOUNT
                .add(BigInteger.valueOf(MIN_DEPOSIT))
                .subtract(BigInteger.ONE)
                .longValueExact(),
            MultiAsset.EMPTY,
            MIN_DEPOSIT,
            new MultiAsset(Map.of(USDA, USDA_AMOUNT)));
    Scenario partialAdaPayout =
        scenario(
            orderDatum(CREATOR, Optional.of(NIGHT), NIGHT_AMOUNT, Optional.empty(), ADA_AMOUNT, 0),
            MIN_DEPOSIT,
            new MultiAsset(Map.of(NIGHT, NIGHT_AMOUNT)),
            ADA_AMOUNT.subtract(BigInteger.ONE).longValueExact(),
            MultiAsset.EMPTY);

    for (Scenario s :
        List.of(partialNativeOffer, partialNativePayout, partialAdaOffer, partialAdaPayout)) {
      assertTrue(
          decode(s.slot(), s.blockNo(), s.tx(), s.index()).isEmpty(),
          "partial-fill-shaped synthetic values must stay fail-closed until real vectors define"
              + " them");
    }
  }

  @Test
  void nonPositiveOfferAssetClutterFailsClosed() {
    for (BigInteger clutter : List.of(BigInteger.ZERO, BigInteger.valueOf(-1))) {
      Scenario s = scenario();
      Map<AssetId, BigInteger> assets = new LinkedHashMap<>(Map.of(NIGHT, NIGHT_AMOUNT));
      assets.put(EXTRA, clutter);
      Map<OutputRef, Match> matches = new LinkedHashMap<>(s.index().matches());
      matches.put(
          s.orderRef(),
          spentOrder(
              s.orderRef(),
              scriptAddress(HEX.parseHex(GeniusYieldOrderBookAudit.V2_ORDER_SPEND_CRED_HEX)),
              OrderDatumMode.INLINE,
              0,
              s.tx(),
              Redeemer.FILL,
              MIN_DEPOSIT,
              new MultiAsset(assets)));

      assertTrue(
          decode(s.slot(), s.blockNo(), s.tx(), new FixedIndex(matches, s.index().datums()))
              .isEmpty(),
          "non-positive asset clutter on the order value must fail closed: " + clutter);
    }
  }

  @Test
  void nonPositivePayoutAssetClutterFailsClosed() {
    for (BigInteger clutter : List.of(BigInteger.ZERO, BigInteger.valueOf(-1))) {
      Scenario s = scenario();
      Map<AssetId, BigInteger> assets = new LinkedHashMap<>(Map.of(USDA, USDA_AMOUNT));
      assets.put(EXTRA, clutter);
      Transaction pollutedPayout =
          tx(
              s.tx().inputs(),
              s.tx().referenceInputs(),
              List.of(
                  new Transaction.Output(
                      CREATOR, transactionValue(MIN_DEPOSIT, new MultiAsset(assets)))));

      assertTrue(
          decode(s.slot(), s.blockNo(), pollutedPayout, s.index()).isEmpty(),
          "non-positive asset clutter on the creator payout must fail closed: " + clutter);
    }
  }

  @Test
  void adaOfferWithNativeAssetClutterFailsClosed() {
    Scenario s =
        scenario(
            orderDatum(CREATOR, Optional.empty(), ADA_AMOUNT, Optional.of(USDA), USDA_AMOUNT, 0),
            ADA_AMOUNT.add(BigInteger.valueOf(MIN_DEPOSIT)).longValueExact(),
            new MultiAsset(Map.of(EXTRA, BigInteger.ONE)),
            MIN_DEPOSIT,
            new MultiAsset(Map.of(USDA, USDA_AMOUNT)));

    assertTrue(decode(s.slot(), s.blockNo(), s.tx(), s.index()).isEmpty());
  }

  @Test
  void adaPayoutWithWrongCoinOrAssetClutterFailsClosed() {
    for (long payoutCoin :
        List.of(ADA_AMOUNT.longValueExact() - 1, ADA_AMOUNT.longValueExact() + MIN_DEPOSIT)) {
      Scenario s =
          scenario(
              orderDatum(
                  CREATOR, Optional.of(NIGHT), NIGHT_AMOUNT, Optional.empty(), ADA_AMOUNT, 0),
              MIN_DEPOSIT,
              new MultiAsset(Map.of(NIGHT, NIGHT_AMOUNT)),
              payoutCoin,
              MultiAsset.EMPTY);

      assertTrue(
          decode(s.slot(), s.blockNo(), s.tx(), s.index()).isEmpty(),
          "ADA payout must match the requested amount exactly: " + payoutCoin);
    }

    Scenario cluttered =
        scenario(
            orderDatum(CREATOR, Optional.of(NIGHT), NIGHT_AMOUNT, Optional.empty(), ADA_AMOUNT, 0),
            MIN_DEPOSIT,
            new MultiAsset(Map.of(NIGHT, NIGHT_AMOUNT)),
            ADA_AMOUNT.longValueExact(),
            new MultiAsset(Map.of(EXTRA, BigInteger.ONE)));

    assertTrue(
        decode(cluttered.slot(), cluttered.blockNo(), cluttered.tx(), cluttered.index()).isEmpty());
  }

  private static void assertNoFillWithOrderValue(Scenario s, MultiAsset orderValue, String reason) {
    Map<OutputRef, Match> matches = new LinkedHashMap<>(s.index().matches());
    matches.put(
        s.orderRef(),
        spentOrderRawValue(
            s.orderRef(),
            scriptAddress(HEX.parseHex(GeniusYieldOrderBookAudit.V2_ORDER_SPEND_CRED_HEX)),
            OrderDatumMode.INLINE,
            0,
            s.tx(),
            Redeemer.FILL,
            MIN_DEPOSIT,
            orderValue,
            ORDER_DATUM));

    assertTrue(
        decode(s.slot(), s.blockNo(), s.tx(), new FixedIndex(matches, s.index().datums()))
            .isEmpty(),
        reason);
  }

  private static void assertNoFillWithConfigValue(
      Scenario s, MultiAsset configValue, String reason) {
    Scenario changed = withConfig(s, GeniusYieldOrderBookAudit.CONFIG_V1_CRED_HEX, configValue);

    assertTrue(
        decode(changed.slot(), changed.blockNo(), changed.tx(), changed.index()).isEmpty(), reason);
  }

  private static Scenario withConfig(Scenario s, String credentialHex, MultiAsset configValue) {
    Map<OutputRef, Match> matches = new LinkedHashMap<>(s.index().matches());
    matches.put(
        s.configRef(),
        unspent(
            s.configRef(),
            scriptAddress(HEX.parseHex(credentialHex)),
            Match.DatumRef.ofInline(Fixtures.hash32(0xC1), configDatum()),
            configValue,
            0));
    return new Scenario(
        s.slot(),
        s.blockNo(),
        s.orderRef(),
        s.configRef(),
        s.referenceRef(),
        s.tx(),
        new FixedIndex(matches, s.index().datums()));
  }

  private static Scenario scenario() {
    return scenario(OrderDatumMode.INLINE, Redeemer.FILL, 0, true, true, false);
  }

  private static Scenario scenarioWithDatum(byte[] inlineDatum) {
    return scenario(
        inlineDatum,
        MIN_DEPOSIT,
        new MultiAsset(Map.of(NIGHT, NIGHT_AMOUNT)),
        MIN_DEPOSIT,
        new MultiAsset(Map.of(USDA, USDA_AMOUNT)));
  }

  private static Scenario scenario(
      byte[] inlineDatum,
      long orderCoin,
      MultiAsset orderAssets,
      long payoutCoin,
      MultiAsset payoutAssets) {
    OutputRef orderRef = new OutputRef(Fixtures.txId(0xA1), 0);
    OutputRef configRef = new OutputRef(Fixtures.txId(0xC1), 0);
    OutputRef referenceRef = new OutputRef(Fixtures.txId(0xC2), 1);
    List<Transaction.Input> inputs =
        List.of(new Transaction.Input(orderRef.txId(), orderRef.index()));
    List<Transaction.Input> referenceInputs =
        List.of(
            new Transaction.Input(configRef.txId(), configRef.index()),
            new Transaction.Input(referenceRef.txId(), referenceRef.index()));
    Transaction tx =
        tx(
            inputs,
            referenceInputs,
            List.of(new Transaction.Output(CREATOR, transactionValue(payoutCoin, payoutAssets))));
    Map<OutputRef, Match> matches = new LinkedHashMap<>();
    matches.put(
        orderRef,
        spentOrder(
            orderRef,
            scriptAddress(HEX.parseHex(GeniusYieldOrderBookAudit.V2_ORDER_SPEND_CRED_HEX)),
            OrderDatumMode.INLINE,
            0,
            tx,
            Redeemer.FILL,
            orderCoin,
            orderAssets,
            inlineDatum));
    matches.put(
        configRef,
        unspent(
            configRef,
            scriptAddress(HEX.parseHex(GeniusYieldOrderBookAudit.CONFIG_V1_CRED_HEX)),
            Match.DatumRef.ofInline(Fixtures.hash32(0xC1), configDatum()),
            configValue(CONFIG_REF_NFT_V1, BigInteger.ONE),
            0));
    matches.put(
        referenceRef,
        unspent(
            referenceRef,
            scriptAddress(HEX.parseHex(GeniusYieldOrderBookAudit.REFERENCE_CRED_HEX)),
            Match.DatumRef.NONE,
            MultiAsset.EMPTY,
            0));
    return new Scenario(
        TX_SLOT,
        11_223_344L,
        orderRef,
        configRef,
        referenceRef,
        tx,
        new FixedIndex(matches, Map.of()));
  }

  private static Scenario scenario(
      OrderDatumMode datumMode,
      Redeemer redeemer,
      long priceAlternative,
      boolean includeConfig,
      boolean includeReference,
      boolean wrongOrderCredential) {
    OutputRef orderRef = new OutputRef(Fixtures.txId(0xA1), 0);
    OutputRef configRef = new OutputRef(Fixtures.txId(0xC1), 0);
    OutputRef referenceRef = new OutputRef(Fixtures.txId(0xC2), 1);
    List<Transaction.Input> inputs =
        List.of(new Transaction.Input(orderRef.txId(), orderRef.index()));
    List<Transaction.Input> referenceInputs = new ArrayList<>();
    if (includeConfig) {
      referenceInputs.add(new Transaction.Input(configRef.txId(), configRef.index()));
    }
    if (includeReference) {
      referenceInputs.add(new Transaction.Input(referenceRef.txId(), referenceRef.index()));
    }
    Transaction tx =
        tx(
            inputs,
            referenceInputs,
            List.of(
                new Transaction.Output(
                    CREATOR,
                    transactionValue(MIN_DEPOSIT, new MultiAsset(Map.of(USDA, USDA_AMOUNT))))));
    Match order =
        spentOrder(
            orderRef,
            scriptAddress(
                wrongOrderCredential
                    ? Fixtures.hash28(0x7E)
                    : HEX.parseHex(GeniusYieldOrderBookAudit.V2_ORDER_SPEND_CRED_HEX)),
            datumMode,
            priceAlternative,
            tx,
            redeemer);
    Map<OutputRef, Match> matches = new LinkedHashMap<>();
    matches.put(orderRef, order);
    if (includeConfig) {
      matches.put(
          configRef,
          unspent(
              configRef,
              scriptAddress(HEX.parseHex(GeniusYieldOrderBookAudit.CONFIG_V1_CRED_HEX)),
              Match.DatumRef.ofInline(Fixtures.hash32(0xC1), configDatum()),
              configValue(CONFIG_REF_NFT_V1, BigInteger.ONE),
              0));
    }
    if (includeReference) {
      matches.put(
          referenceRef,
          unspent(
              referenceRef,
              scriptAddress(HEX.parseHex(GeniusYieldOrderBookAudit.REFERENCE_CRED_HEX)),
              Match.DatumRef.NONE,
              MultiAsset.EMPTY,
              0));
    }
    Map<String, byte[]> datums =
        datumMode == OrderDatumMode.HASH
            ? Map.of(HEX.formatHex(ORDER_DATUM_HASH), ORDER_DATUM)
            : Map.of();
    return new Scenario(
        TX_SLOT,
        11_223_344L,
        orderRef,
        configRef,
        referenceRef,
        tx,
        new FixedIndex(matches, datums));
  }

  private static void addConfigAndReference(
      Map<OutputRef, Match> matches, OutputRef configRef, OutputRef referenceRef) {
    matches.put(
        configRef,
        unspent(
            configRef,
            scriptAddress(HEX.parseHex(GeniusYieldOrderBookAudit.CONFIG_V1_CRED_HEX)),
            Match.DatumRef.ofInline(Fixtures.hash32(0xC1), configDatum()),
            configValue(CONFIG_REF_NFT_V1, BigInteger.ONE),
            0));
    matches.put(
        referenceRef,
        unspent(
            referenceRef,
            scriptAddress(HEX.parseHex(GeniusYieldOrderBookAudit.REFERENCE_CRED_HEX)),
            Match.DatumRef.NONE,
            MultiAsset.EMPTY,
            0));
  }

  private static Transaction tx(
      List<Transaction.Input> inputs,
      List<Transaction.Input> referenceInputs,
      List<Transaction.Output> outputs) {
    return tx(Fixtures.txId(0xD1), inputs, referenceInputs, outputs);
  }

  private static Transaction.Value transactionValue(long coin, MultiAsset assets) {
    return new Transaction.Value(coin, KalxasFixtures.toLedger(assets));
  }

  private static Transaction tx(
      byte[] txId,
      List<Transaction.Input> inputs,
      List<Transaction.Input> referenceInputs,
      List<Transaction.Output> outputs) {
    return new Transaction(
        txId,
        inputs,
        outputs,
        0L,
        0L,
        0L,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        com.zw3rk.bean.ledger.conway.MultiAsset.EMPTY,
        referenceInputs,
        -1,
        -1,
        List.of(),
        List.of());
  }

  private static Match spentOrder(
      OutputRef ref,
      byte[] address,
      OrderDatumMode datumMode,
      long priceAlternative,
      Transaction spendingTx,
      Redeemer redeemer) {
    return spentOrder(
        ref,
        address,
        datumMode,
        priceAlternative,
        spendingTx,
        redeemer,
        MIN_DEPOSIT,
        new MultiAsset(Map.of(NIGHT, NIGHT_AMOUNT)));
  }

  private static Match spentOrder(
      OutputRef ref,
      byte[] address,
      OrderDatumMode datumMode,
      long priceAlternative,
      Transaction spendingTx,
      Redeemer redeemer,
      long coin,
      MultiAsset assets) {
    return spentOrder(
        ref,
        address,
        datumMode,
        priceAlternative,
        spendingTx,
        redeemer,
        coin,
        assets,
        priceAlternative == 0
            ? ORDER_DATUM
            : orderDatum(
                CREATOR,
                Optional.of(NIGHT),
                NIGHT_AMOUNT,
                Optional.of(USDA),
                USDA_AMOUNT,
                priceAlternative));
  }

  private static Match spentOrder(
      OutputRef ref,
      byte[] address,
      OrderDatumMode datumMode,
      long priceAlternative,
      Transaction spendingTx,
      Redeemer redeemer,
      long coin,
      MultiAsset assets,
      byte[] inlineDatum) {
    return spentOrder(
        ref,
        address,
        datumMode,
        priceAlternative,
        spendingTx,
        redeemer,
        coin,
        assets,
        ORDER_NFT_NAME,
        inlineDatum);
  }

  private static Match spentOrder(
      OutputRef ref,
      byte[] address,
      OrderDatumMode datumMode,
      long priceAlternative,
      Transaction spendingTx,
      Redeemer redeemer,
      long coin,
      MultiAsset assets,
      byte[] orderNftName,
      byte[] inlineDatum) {
    return spentOrderRawValue(
        ref,
        address,
        datumMode,
        priceAlternative,
        spendingTx,
        redeemer,
        coin,
        withOrderNft(assets, orderNftName),
        inlineDatum);
  }

  private static Match spentOrderRawValue(
      OutputRef ref,
      byte[] address,
      OrderDatumMode datumMode,
      long priceAlternative,
      Transaction spendingTx,
      Redeemer redeemer,
      long coin,
      MultiAsset assets,
      byte[] inlineDatum) {
    Match.DatumRef datum =
        switch (datumMode) {
          case INLINE ->
              Match.DatumRef.ofInline(
                  Fixtures.hash32(0x44),
                  priceAlternative == 0
                      ? inlineDatum
                      : orderDatum(
                          CREATOR,
                          Optional.of(NIGHT),
                          NIGHT_AMOUNT,
                          Optional.of(USDA),
                          USDA_AMOUNT,
                          priceAlternative));
          case HASH -> Match.DatumRef.ofHash(ORDER_DATUM_HASH);
          case MALFORMED -> Match.DatumRef.ofInline(Fixtures.hash32(0x45), new byte[] {1, 2});
          case NONE -> Match.DatumRef.NONE;
        };
    return Match.created(
            ref,
            0,
            address,
            coin,
            assets,
            datum,
            null,
            Fixtures.point(100 + ref.index(), 0xA0 + (int) ref.index()))
        .withSpend(
            new Match.Spend(
                Fixtures.point(13_598_080L, 0xD1), spendingTx.txId(), 0, redeemerDatum(redeemer)));
  }

  private static Match unspent(
      OutputRef ref, byte[] address, Match.DatumRef datum, MultiAsset value, long coin) {
    return Match.created(ref, 0, address, coin, value, datum, null, Fixtures.point(50, 0x50));
  }

  private static byte[] orderDatum(
      byte[] creator,
      Optional<AssetId> offerAsset,
      BigInteger offerAmount,
      Optional<AssetId> requestAsset,
      BigInteger requestAmount,
      long priceAlternative) {
    return orderDatum(
        creator,
        offerAsset,
        offerAmount,
        requestAsset,
        requestAmount,
        priceAlternative,
        VALID_FROM,
        VALID_UNTIL);
  }

  private static byte[] orderDatum(
      byte[] creator,
      Optional<AssetId> offerAsset,
      BigInteger offerAmount,
      Optional<AssetId> requestAsset,
      BigInteger requestAmount,
      long priceAlternative,
      long validFrom,
      long validUntil) {
    return orderDatum(
        creator,
        ORDER_NFT_NAME,
        offerAsset,
        offerAmount,
        requestAsset,
        requestAmount,
        priceAlternative,
        validFrom,
        validUntil);
  }

  private static byte[] orderDatum(
      byte[] creator,
      byte[] orderNftName,
      Optional<AssetId> offerAsset,
      BigInteger offerAmount,
      Optional<AssetId> requestAsset,
      BigInteger requestAmount,
      long priceAlternative) {
    return orderDatum(
        creator,
        orderNftName,
        offerAsset,
        offerAmount,
        requestAsset,
        requestAmount,
        priceAlternative,
        VALID_FROM,
        VALID_UNTIL);
  }

  private static byte[] orderDatum(
      byte[] creator,
      byte[] orderNftName,
      Optional<AssetId> offerAsset,
      BigInteger offerAmount,
      Optional<AssetId> requestAsset,
      BigInteger requestAmount,
      long priceAlternative,
      long validFrom,
      long validUntil) {
    CborWriter w = new CborWriter();
    writeConstr(w, 0, 9);
    w.writeBytes(creator);
    w.writeBytes(orderNftName);
    writeAsset(w, offerAsset);
    w.writeInteger(offerAmount);
    writeAsset(w, requestAsset);
    w.writeInteger(requestAmount);
    writeConstr(w, priceAlternative, 0);
    w.writeInt(validFrom);
    w.writeInt(validUntil);
    return w.toByteArray();
  }

  private static byte[] orderDatumWithoutValidity() {
    CborWriter w = new CborWriter();
    writeConstr(w, 0, 7);
    w.writeBytes(CREATOR);
    w.writeBytes(ORDER_NFT_NAME);
    writeAsset(w, Optional.of(NIGHT));
    w.writeInteger(NIGHT_AMOUNT);
    writeAsset(w, Optional.of(USDA));
    w.writeInteger(USDA_AMOUNT);
    writeConstr(w, 0, 0);
    return w.toByteArray();
  }

  private static MultiAsset withOrderNft(MultiAsset assets, byte[] orderNftName) {
    Map<AssetId, BigInteger> quantities = new LinkedHashMap<>(assets.quantities());
    quantities.put(new AssetId(ORDER_NFT_POLICY, orderNftName), BigInteger.ONE);
    return new MultiAsset(quantities);
  }

  private static MultiAsset configValue(AssetId refNft, BigInteger quantity) {
    return new MultiAsset(Map.of(refNft, quantity));
  }

  private static byte[] configDatum() {
    CborWriter w = new CborWriter();
    writeConstr(w, 0, 8);
    w.writeArrayHeader(1).writeBytes(Fixtures.hash28(0x51));
    w.writeInt(1);
    w.writeBytes(Fixtures.hash28(0x52));
    writeConstr(w, 0, 2);
    writeConstr(w, 0, 1);
    w.writeBytes(Fixtures.hash28(0x53));
    writeConstr(w, 0, 0);
    w.writeInt(MAKER_FLAT_FEE);
    writeConstr(w, 0, 2);
    w.writeInt(0);
    w.writeInt(1);
    w.writeInt(TAKER_FEE);
    w.writeInt(MIN_DEPOSIT);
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

  private static byte[] mutated(byte[] bytes) {
    byte[] out = bytes.clone();
    out[0] ^= 1;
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

  private static byte[] scriptAddress(byte[] paymentCredential) {
    byte[] address = new byte[29];
    address[0] = 0x71;
    System.arraycopy(paymentCredential, 0, address, 1, paymentCredential.length);
    return address;
  }

  private enum OrderDatumMode {
    INLINE,
    HASH,
    MALFORMED,
    NONE
  }

  private enum Redeemer {
    CANCEL,
    FILL
  }

  private record Scenario(
      long slot,
      long blockNo,
      OutputRef orderRef,
      OutputRef configRef,
      OutputRef referenceRef,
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
