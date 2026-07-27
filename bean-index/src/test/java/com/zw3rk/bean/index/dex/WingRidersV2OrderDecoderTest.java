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
import com.zw3rk.bean.dex.pending.WingRidersV2OrderDef;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.index.cnt.Bech32;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.Transaction.Value;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** WingRiders V2 request datum decoding for pending-order detection. */
final class WingRidersV2OrderDecoderTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final WingRidersV2OrderDef DEF = new WingRidersV2OrderDef();
  private static final RequestFixture WRT_TO_ADA =
      loadRequest("/dex/wingriders-v2/requests/swap-wrt-ada-d9c4.properties");
  private static final RequestFixture ADA_TO_WRT =
      loadRequest("/dex/wingriders-v2/requests/swap-ada-wrt-5b3f.properties");
  private static final RequestFixture ADA_TO_DJED =
      loadRequest("/dex/wingriders-v2/requests/constant-product-djed-d849.properties");
  private static final RawRequestFixture ADD_LIQUIDITY =
      loadRawRequest("/dex/wingriders-v2/requests/add-liquidity-ada-wrt-c175.properties");
  private static final RawRequestFixture WITHDRAW_LIQUIDITY =
      loadRawRequest("/dex/wingriders-v2/requests/withdraw-liquidity-ada-wrt-260b.properties");
  private static final RawRequestFixture STABLESWAP =
      loadRawRequest("/dex/wingriders-v2/requests/stableswap-djed-iusd-676f.properties");

  @Test
  void decodesRealWrtToAdaSwapRequestIntent() {
    DexOrderIntent intent =
        DEF.decodeOrderIntent(WRT_TO_ADA.value(), WRT_TO_ADA.coin(), WRT_TO_ADA.inlineDatum())
            .orElseThrow();

    assertEquals("swap_exact_in", intent.kind());
    assertTrue(intent.poolId().isEmpty(), "WingRiders request datum does not carry a pool id");
    assertEquals(WRT_TO_ADA.offerAsset().orElseThrow(), intent.offer().asset().orElseThrow());
    assertEquals(WRT_TO_ADA.offerQuantity(), intent.offer().amount());
    assertTrue(intent.minimumReceive().isAda());
    assertEquals(WRT_TO_ADA.minimumReceiveQuantity(), intent.minimumReceive().amount());
  }

  @Test
  void decodesRealAdaToWrtSwapRequestIntent() {
    DexOrderIntent intent =
        DEF.decodeOrderIntent(ADA_TO_WRT.value(), ADA_TO_WRT.coin(), ADA_TO_WRT.inlineDatum())
            .orElseThrow();

    assertEquals("swap_exact_in", intent.kind());
    assertTrue(intent.poolId().isEmpty(), "WingRiders request datum does not carry a pool id");
    assertTrue(intent.offer().isAda());
    assertEquals(ADA_TO_WRT.offerQuantity(), intent.offer().amount());
    assertEquals(
        ADA_TO_WRT.minimumReceiveAsset().orElseThrow(),
        intent.minimumReceive().asset().orElseThrow());
    assertEquals(ADA_TO_WRT.minimumReceiveQuantity(), intent.minimumReceive().amount());
  }

  @Test
  void pendingOrderDetectorUsesWingRidersRegistryAndKeepsInlineDatum() {
    Transaction tx =
        Fixtures.tx(
            0x61,
            List.of(),
            List.of(
                datumOut(
                    orderAddress(),
                    WRT_TO_ADA.coin(),
                    WRT_TO_ADA.value(),
                    new Transaction.Output.OutputDatum(null, WRT_TO_ADA.inlineDatum()))));

    List<PendingDexOrder> orders =
        new PendingOrderTransactionDetector().detect(tx, "tx-wingriders");

    assertEquals(1, orders.size());
    assertEquals(Dex.WINGRIDERS_V2, orders.get(0).dex());
    assertEquals("tx-wingriders", orders.get(0).txId());
    assertArrayEquals(WRT_TO_ADA.inlineDatum(), orders.get(0).datum().orElseThrow());
    assertEquals(WRT_TO_ADA.offerQuantity(), orders.get(0).intent().orElseThrow().offer().amount());
  }

  @Test
  void pendingOrderDetectorDecodesRealAdaToWrtIntent() {
    Transaction tx =
        Fixtures.tx(
            0x63,
            List.of(),
            List.of(
                datumOut(
                    orderAddress(),
                    ADA_TO_WRT.coin(),
                    ADA_TO_WRT.value(),
                    new Transaction.Output.OutputDatum(null, ADA_TO_WRT.inlineDatum()))));

    List<PendingDexOrder> orders =
        new PendingOrderTransactionDetector().detect(tx, "tx-wingriders-ada");

    assertEquals(1, orders.size());
    DexOrderIntent intent = orders.get(0).intent().orElseThrow();
    assertArrayEquals(ADA_TO_WRT.inlineDatum(), orders.get(0).datum().orElseThrow());
    assertTrue(intent.offer().isAda());
    assertEquals(ADA_TO_WRT.offerQuantity(), intent.offer().amount());
    assertEquals(
        ADA_TO_WRT.minimumReceiveAsset().orElseThrow(),
        intent.minimumReceive().asset().orElseThrow());
  }

  @Test
  void decodesRealAdaToDjedConstantProductRequestIntent() {
    DexOrderIntent intent =
        DEF.decodeOrderIntent(ADA_TO_DJED.value(), ADA_TO_DJED.coin(), ADA_TO_DJED.inlineDatum())
            .orElseThrow();

    assertEquals("swap_exact_in", intent.kind());
    assertTrue(intent.offer().isAda());
    assertEquals(ADA_TO_DJED.offerQuantity(), intent.offer().amount());
    assertEquals(
        ADA_TO_DJED.minimumReceiveAsset().orElseThrow(),
        intent.minimumReceive().asset().orElseThrow());
    assertEquals(ADA_TO_DJED.minimumReceiveQuantity(), intent.minimumReceive().amount());
  }

  @Test
  void pendingOrderDetectorDecodesRealAdaToDjedVariant() {
    Transaction tx =
        Fixtures.tx(
            0x66,
            List.of(),
            List.of(
                datumOut(
                    orderAddress(),
                    ADA_TO_DJED.coin(),
                    ADA_TO_DJED.value(),
                    new Transaction.Output.OutputDatum(null, ADA_TO_DJED.inlineDatum()))));

    List<PendingDexOrder> orders =
        new PendingOrderTransactionDetector().detect(tx, "tx-wingriders-djed");

    assertEquals(1, orders.size());
    DexOrderIntent intent = orders.getFirst().intent().orElseThrow();
    assertArrayEquals(ADA_TO_DJED.inlineDatum(), orders.getFirst().datum().orElseThrow());
    assertTrue(intent.offer().isAda());
    assertEquals(ADA_TO_DJED.offerQuantity(), intent.offer().amount());
    assertEquals(
        ADA_TO_DJED.minimumReceiveAsset().orElseThrow(),
        intent.minimumReceive().asset().orElseThrow());
  }

  @Test
  void syntheticAdaToWrtRequestSubtractsOilAndBatcherFeeFromCoinOffer() {
    BigInteger adaOffer = BigInteger.valueOf(12_345_678L);
    byte[] datum = requestDatum(Optional.empty(), WRT_TO_ADA.offerAsset(), 0, BigInteger.ONE);
    DexOrderIntent intent =
        DEF.decodeOrderIntent(
                MultiAsset.EMPTY,
                adaOffer
                    .add(BigInteger.valueOf(WingRidersV2.REQUEST_OIL_ADA))
                    .add(BigInteger.valueOf(WingRidersV2.REQUEST_BATCHER_FEE_ADA))
                    .longValueExact(),
                datum)
            .orElseThrow();

    assertTrue(intent.offer().isAda());
    assertEquals(adaOffer, intent.offer().amount());
    assertEquals(
        WRT_TO_ADA.offerAsset().orElseThrow(), intent.minimumReceive().asset().orElseThrow());
  }

  @Test
  void adaOfferWithNativeAssetsOrInsufficientCoinFailsClosed() {
    assertTrue(
        DEF.decodeOrderIntent(WRT_TO_ADA.value(), ADA_TO_WRT.coin(), ADA_TO_WRT.inlineDatum())
            .isEmpty(),
        "ADA-offer requests must not carry positive native assets");
    assertTrue(
        DEF.decodeOrderIntent(
                MultiAsset.EMPTY,
                WingRidersV2.REQUEST_OIL_ADA + WingRidersV2.REQUEST_BATCHER_FEE_ADA,
                ADA_TO_WRT.inlineDatum())
            .isEmpty(),
        "ADA-offer requests need positive coin after WingRiders oil and batcher fee");
  }

  @Test
  void nativeOfferRequiresExactOilBatcherFeeAndNoExtraNativeAssets() {
    AssetId offeredAsset = WRT_TO_ADA.offerAsset().orElseThrow();
    Map<AssetId, BigInteger> zeroNative = Map.of(offeredAsset, BigInteger.ZERO);
    Map<AssetId, BigInteger> extraNative = new LinkedHashMap<>(WRT_TO_ADA.value().quantities());
    extraNative.put(
        new AssetId(
            HEX.parseHex("11111111111111111111111111111111111111111111111111111111"),
            HEX.parseHex("58545241")),
        BigInteger.ONE);

    assertTrue(
        DEF.decodeOrderIntent(
                WRT_TO_ADA.value(),
                WingRidersV2.REQUEST_OIL_ADA + WingRidersV2.REQUEST_BATCHER_FEE_ADA - 1,
                WRT_TO_ADA.inlineDatum())
            .isEmpty(),
        "native-asset requests still need ADA oil plus batcher fee");
    assertTrue(
        DEF.decodeOrderIntent(
                WRT_TO_ADA.value(),
                WingRidersV2.REQUEST_OIL_ADA + WingRidersV2.REQUEST_BATCHER_FEE_ADA + 1,
                WRT_TO_ADA.inlineDatum())
            .isEmpty(),
        "native-asset requests must not treat extra ADA as part of the native swap offer");
    assertTrue(
        DEF.decodeOrderIntent(MultiAsset.EMPTY, WRT_TO_ADA.coin(), WRT_TO_ADA.inlineDatum())
            .isEmpty(),
        "native-asset requests must carry the datum-selected native asset");
    assertTrue(
        DEF.decodeOrderIntent(
                new MultiAsset(zeroNative), WRT_TO_ADA.coin(), WRT_TO_ADA.inlineDatum())
            .isEmpty(),
        "native-asset requests must carry a positive quantity of the datum-selected native asset");
    assertTrue(
        DEF.decodeOrderIntent(
                new MultiAsset(extraNative), WRT_TO_ADA.coin(), WRT_TO_ADA.inlineDatum())
            .isEmpty(),
        "native-asset requests must offer exactly the datum-selected native asset");
  }

  @Test
  void realAddLiquidityRequestDoesNotDecodeAsSwapIntent() {
    assertTrue(
        DEF.decodeOrderIntent(
                ADD_LIQUIDITY.value(), ADD_LIQUIDITY.coin(), ADD_LIQUIDITY.inlineDatum())
            .isEmpty(),
        "add-liquidity requests are not pending swaps");

    Transaction tx =
        Fixtures.tx(
            0x64,
            List.of(),
            List.of(
                datumOut(
                    orderAddress(),
                    ADD_LIQUIDITY.coin(),
                    ADD_LIQUIDITY.value(),
                    new Transaction.Output.OutputDatum(null, ADD_LIQUIDITY.inlineDatum()))));

    List<PendingDexOrder> orders =
        new PendingOrderTransactionDetector().detect(tx, "tx-wingriders-add");

    assertEquals(1, orders.size(), "known request address is still detected");
    assertTrue(orders.getFirst().intent().isEmpty(), "non-swap request has no swap intent");
    assertArrayEquals(ADD_LIQUIDITY.inlineDatum(), orders.getFirst().datum().orElseThrow());
  }

  @Test
  void realWithdrawLiquidityRequestDoesNotDecodeAsSwapIntent() {
    assertTrue(
        DEF.decodeOrderIntent(
                WITHDRAW_LIQUIDITY.value(),
                WITHDRAW_LIQUIDITY.coin(),
                WITHDRAW_LIQUIDITY.inlineDatum())
            .isEmpty(),
        "withdraw-liquidity requests are not pending swaps");

    Transaction tx =
        Fixtures.tx(
            0x65,
            List.of(),
            List.of(
                datumOut(
                    orderAddress(),
                    WITHDRAW_LIQUIDITY.coin(),
                    WITHDRAW_LIQUIDITY.value(),
                    new Transaction.Output.OutputDatum(null, WITHDRAW_LIQUIDITY.inlineDatum()))));

    List<PendingDexOrder> orders =
        new PendingOrderTransactionDetector().detect(tx, "tx-wingriders-withdraw");

    assertEquals(1, orders.size(), "known request address is still detected");
    assertTrue(orders.getFirst().intent().isEmpty(), "non-swap request has no swap intent");
    assertArrayEquals(WITHDRAW_LIQUIDITY.inlineDatum(), orders.getFirst().datum().orElseThrow());
  }

  @Test
  void realStableswapRequestIsNotConstantProductPendingOrder() {
    assertTrue(
        DEF.decodeOrderIntent(STABLESWAP.value(), STABLESWAP.coin(), STABLESWAP.inlineDatum())
            .isEmpty(),
        "stableswap request fixture must not decode as a constant-product swap intent");

    Transaction tx =
        Fixtures.tx(
            0x67,
            List.of(),
            List.of(
                datumOut(
                    scriptAddress(STABLESWAP.paymentCredential()),
                    STABLESWAP.coin(),
                    STABLESWAP.value(),
                    new Transaction.Output.OutputDatum(null, STABLESWAP.inlineDatum()))));

    assertTrue(
        new PendingOrderTransactionDetector().detect(tx, "tx-wingriders-stableswap").isEmpty(),
        "stableswap request credential is intentionally not registered for constant-product pending"
            + " orders");
  }

  @Test
  void pendingOrderDetectorAcceptsRealRequestAddressesAndRejectsStableswapAddress() {
    assertEquals(29, WRT_TO_ADA.addressBytes().length, "swap fixture uses enterprise address");
    assertEquals(29, ADD_LIQUIDITY.addressBytes().length, "add-liquidity uses enterprise address");
    assertEquals(57, WITHDRAW_LIQUIDITY.addressBytes().length, "withdraw uses base address");
    assertEquals(
        29, STABLESWAP.addressBytes().length, "stableswap fixture uses enterprise address");

    Transaction tx =
        Fixtures.tx(
            0x6C,
            List.of(),
            List.of(
                datumOut(
                    WRT_TO_ADA.addressBytes(),
                    WRT_TO_ADA.coin(),
                    WRT_TO_ADA.value(),
                    new Transaction.Output.OutputDatum(null, WRT_TO_ADA.inlineDatum())),
                datumOut(
                    ADA_TO_WRT.addressBytes(),
                    ADA_TO_WRT.coin(),
                    ADA_TO_WRT.value(),
                    new Transaction.Output.OutputDatum(null, ADA_TO_WRT.inlineDatum())),
                datumOut(
                    ADD_LIQUIDITY.addressBytes(),
                    ADD_LIQUIDITY.coin(),
                    ADD_LIQUIDITY.value(),
                    new Transaction.Output.OutputDatum(null, ADD_LIQUIDITY.inlineDatum())),
                datumOut(
                    WITHDRAW_LIQUIDITY.addressBytes(),
                    WITHDRAW_LIQUIDITY.coin(),
                    WITHDRAW_LIQUIDITY.value(),
                    new Transaction.Output.OutputDatum(null, WITHDRAW_LIQUIDITY.inlineDatum())),
                datumOut(
                    STABLESWAP.addressBytes(),
                    STABLESWAP.coin(),
                    STABLESWAP.value(),
                    new Transaction.Output.OutputDatum(null, STABLESWAP.inlineDatum()))));

    List<PendingDexOrder> orders =
        new PendingOrderTransactionDetector().detect(tx, "tx-wingriders-real-addresses");

    assertEquals(4, orders.size(), "stableswap request address is not constant-product coverage");
    assertEquals(List.of(0, 1, 2, 3), orders.stream().map(PendingDexOrder::outputIndex).toList());
    assertEquals(
        List.of(Dex.WINGRIDERS_V2, Dex.WINGRIDERS_V2, Dex.WINGRIDERS_V2, Dex.WINGRIDERS_V2),
        orders.stream().map(PendingDexOrder::dex).toList());

    DexOrderIntent wrtToAda = orders.get(0).intent().orElseThrow();
    assertArrayEquals(WRT_TO_ADA.inlineDatum(), orders.get(0).datum().orElseThrow());
    assertEquals(WRT_TO_ADA.offerAsset().orElseThrow(), wrtToAda.offer().asset().orElseThrow());
    assertEquals(WRT_TO_ADA.offerQuantity(), wrtToAda.offer().amount());
    assertTrue(wrtToAda.minimumReceive().isAda());

    DexOrderIntent adaToWrt = orders.get(1).intent().orElseThrow();
    assertArrayEquals(ADA_TO_WRT.inlineDatum(), orders.get(1).datum().orElseThrow());
    assertTrue(adaToWrt.offer().isAda());
    assertEquals(ADA_TO_WRT.offerQuantity(), adaToWrt.offer().amount());
    assertEquals(
        ADA_TO_WRT.minimumReceiveAsset().orElseThrow(),
        adaToWrt.minimumReceive().asset().orElseThrow());

    assertArrayEquals(ADD_LIQUIDITY.inlineDatum(), orders.get(2).datum().orElseThrow());
    assertTrue(orders.get(2).intent().isEmpty(), "add-liquidity is visible but not a swap intent");
    assertArrayEquals(WITHDRAW_LIQUIDITY.inlineDatum(), orders.get(3).datum().orElseThrow());
    assertTrue(orders.get(3).intent().isEmpty(), "withdraw is visible but not a swap intent");
  }

  @ParameterizedTest
  @ValueSource(longs = {1, 2, 3, 4, 5, 6, 42})
  void unsupportedCompactRequestActionsStayVisibleButHaveNoSwapIntent(long actionAlternative) {
    byte[] inlineDatum =
        requestDatum(Optional.empty(), WRT_TO_ADA.offerAsset(), actionAlternative, BigInteger.ONE);

    assertTrue(
        DEF.decodeOrderIntent(WRT_TO_ADA.value(), WRT_TO_ADA.coin(), inlineDatum).isEmpty(),
        "only action alternative 0 is a supported swap intent");

    Transaction tx =
        Fixtures.tx(
            0x68,
            List.of(),
            List.of(
                datumOut(
                    orderAddress(),
                    WRT_TO_ADA.coin(),
                    WRT_TO_ADA.value(),
                    new Transaction.Output.OutputDatum(null, inlineDatum))));

    List<PendingDexOrder> orders =
        new PendingOrderTransactionDetector().detect(tx, "tx-wingriders-action");

    assertEquals(1, orders.size(), "known request address is still detected");
    assertTrue(orders.getFirst().intent().isEmpty(), "unsupported action has no swap intent");
    assertArrayEquals(inlineDatum, orders.getFirst().datum().orElseThrow());
  }

  @ParameterizedTest
  @ValueSource(longs = {2, 3, 42})
  void unsupportedSwapDirectionsStayVisibleButHaveNoSwapIntent(long directionAlternative) {
    byte[] inlineDatum =
        requestDatum(
            Optional.empty(), WRT_TO_ADA.offerAsset(), 0, BigInteger.ONE, directionAlternative);

    assertTrue(
        DEF.decodeOrderIntent(WRT_TO_ADA.value(), WRT_TO_ADA.coin(), inlineDatum).isEmpty(),
        "only swap direction alternatives 0 and 1 are supported");

    Transaction tx =
        Fixtures.tx(
            0x6A,
            List.of(),
            List.of(
                datumOut(
                    orderAddress(),
                    WRT_TO_ADA.coin(),
                    WRT_TO_ADA.value(),
                    new Transaction.Output.OutputDatum(null, inlineDatum))));

    List<PendingDexOrder> orders =
        new PendingOrderTransactionDetector().detect(tx, "tx-wingriders-direction");

    assertEquals(1, orders.size(), "known request address is still detected");
    assertTrue(orders.getFirst().intent().isEmpty(), "unsupported direction has no swap intent");
    assertArrayEquals(inlineDatum, orders.getFirst().datum().orElseThrow());
  }

  @ParameterizedTest
  @ValueSource(longs = {0, -1})
  void swapRequestsWithNonPositiveMinimumStayVisibleButHaveNoIntent(long minimum) {
    byte[] inlineDatum =
        requestDatum(Optional.empty(), WRT_TO_ADA.offerAsset(), 0, BigInteger.valueOf(minimum));

    assertTrue(
        DEF.decodeOrderIntent(WRT_TO_ADA.value(), WRT_TO_ADA.coin(), inlineDatum).isEmpty(),
        "swap requests must have a positive minimum wanted amount");

    Transaction tx =
        Fixtures.tx(
            0x6B,
            List.of(),
            List.of(
                datumOut(
                    orderAddress(),
                    WRT_TO_ADA.coin(),
                    WRT_TO_ADA.value(),
                    new Transaction.Output.OutputDatum(null, inlineDatum))));

    List<PendingDexOrder> orders =
        new PendingOrderTransactionDetector().detect(tx, "tx-wingriders-minimum");

    assertEquals(1, orders.size(), "known request address is still detected");
    assertTrue(orders.getFirst().intent().isEmpty(), "non-positive minimum has no swap intent");
    assertArrayEquals(inlineDatum, orders.getFirst().datum().orElseThrow());
  }

  @Test
  void duplicateDatumAssetsStayVisibleButHaveNoSwapIntent() {
    byte[] duplicateAdaDatum = requestDatum(Optional.empty(), Optional.empty(), 0, BigInteger.ONE);
    byte[] duplicateNativeDatum =
        requestDatum(WRT_TO_ADA.offerAsset(), WRT_TO_ADA.offerAsset(), 0, BigInteger.ONE);

    assertTrue(
        DEF.decodeOrderIntent(MultiAsset.EMPTY, ADA_TO_WRT.coin(), duplicateAdaDatum).isEmpty(),
        "request datum must not decode ADA/ADA as a swap");
    assertTrue(
        DEF.decodeOrderIntent(WRT_TO_ADA.value(), WRT_TO_ADA.coin(), duplicateNativeDatum)
            .isEmpty(),
        "request datum must not decode a native asset against itself as a swap");

    Transaction tx =
        Fixtures.tx(
            0x6D,
            List.of(),
            List.of(
                datumOut(
                    orderAddress(),
                    ADA_TO_WRT.coin(),
                    MultiAsset.EMPTY,
                    new Transaction.Output.OutputDatum(null, duplicateAdaDatum)),
                datumOut(
                    orderAddress(),
                    WRT_TO_ADA.coin(),
                    WRT_TO_ADA.value(),
                    new Transaction.Output.OutputDatum(null, duplicateNativeDatum))));

    List<PendingDexOrder> orders =
        new PendingOrderTransactionDetector().detect(tx, "tx-wingriders-duplicate");

    assertEquals(2, orders.size(), "known request address outputs are still visible");
    assertArrayEquals(duplicateAdaDatum, orders.get(0).datum().orElseThrow());
    assertTrue(orders.get(0).intent().isEmpty(), "duplicate ADA side has no swap intent");
    assertArrayEquals(duplicateNativeDatum, orders.get(1).datum().orElseThrow());
    assertTrue(orders.get(1).intent().isEmpty(), "duplicate native side has no swap intent");
  }

  @Test
  void hashOnlyRequestOutputStaysVisibleButHasNoDecodedIntent() {
    Transaction tx =
        Fixtures.tx(
            0x69,
            List.of(),
            List.of(
                datumOut(
                    orderAddress(),
                    WRT_TO_ADA.coin(),
                    WRT_TO_ADA.value(),
                    new Transaction.Output.OutputDatum(new byte[32], null))));

    List<PendingDexOrder> orders =
        new PendingOrderTransactionDetector().detect(tx, "tx-wingriders-hash-only");

    assertEquals(1, orders.size(), "known request address is still detected");
    assertTrue(orders.getFirst().datum().isEmpty(), "hash-only datum is not an inline datum");
    assertTrue(orders.getFirst().intent().isEmpty(), "hash-only request cannot decode intent");
  }

  @Test
  void unsupportedActionsMalformedDatumAndWrongCredentialFailClosed() {
    assertTrue(
        DEF.decodeOrderIntent(WRT_TO_ADA.value(), WRT_TO_ADA.coin(), new byte[] {0x01}).isEmpty());
    assertTrue(
        DEF.decodeOrderIntent(
                WRT_TO_ADA.value(),
                WRT_TO_ADA.coin(),
                requestDatum(Optional.empty(), WRT_TO_ADA.offerAsset(), 1, BigInteger.ONE))
            .isEmpty(),
        "add-liquidity is not a swap intent");
    assertTrue(
        DEF.decodeOrderIntent(
                WRT_TO_ADA.value(),
                WRT_TO_ADA.coin(),
                requestDatum(Optional.empty(), WRT_TO_ADA.offerAsset(), 2, BigInteger.ONE))
            .isEmpty(),
        "withdraw-liquidity is not a swap intent");

    byte[] wrong = HEX.parseHex(WingRidersV2.REQUEST_CRED_HEX);
    wrong[0] ^= 1;
    Transaction tx =
        Fixtures.tx(
            0x62,
            List.of(),
            List.of(
                datumOut(
                    scriptAddress(wrong),
                    WRT_TO_ADA.coin(),
                    WRT_TO_ADA.value(),
                    new Transaction.Output.OutputDatum(null, WRT_TO_ADA.inlineDatum()))));
    assertTrue(new PendingOrderTransactionDetector().detect(tx, "tx-wrong").isEmpty());
  }

  private static RequestFixture loadRequest(String resource) {
    Properties p = load(resource);
    return new RequestFixture(
        required(p, "address"),
        longValue(p, "coin"),
        hex(p, "inline_datum"),
        assetRef(p, "offer"),
        bigInt(p, "offer_quantity"),
        assetRef(p, "minimum_receive"),
        bigInt(p, "minimum_receive_quantity"));
  }

  private static RawRequestFixture loadRawRequest(String resource) {
    Properties p = load(resource);
    return new RawRequestFixture(
        required(p, "address"),
        hex(p, "payment_credential"),
        longValue(p, "coin"),
        hex(p, "inline_datum"),
        assetRef(p, "asset_b").or(() -> assetRef(p, "lp_token")),
        optionalBigInt(p, "asset_b_quantity").or(() -> optionalBigInt(p, "lp_token_quantity")));
  }

  private static byte[] requestDatum(
      Optional<AssetId> assetA, Optional<AssetId> assetB, long actionAlternative, BigInteger min) {
    return requestDatum(assetA, assetB, actionAlternative, min, 0);
  }

  private static byte[] requestDatum(
      Optional<AssetId> assetA,
      Optional<AssetId> assetB,
      long actionAlternative,
      BigInteger min,
      long directionAlternative) {
    CborWriter w = new CborWriter();
    w.writeTag(121).writeArrayHeader(2);
    w.writeTag(121).writeArrayHeader(4);
    writeIgnoredAddress(w);
    w.writeBytes(HEX.parseHex("01010101010101010101010101010101010101010101010101010101"));
    w.writeUInt(1);
    writeAssetPair(w, assetA, assetB);
    writeConstr(w, actionAlternative, actionAlternative == 0 ? 2 : 1);
    if (actionAlternative == 0) {
      writeConstr(w, directionAlternative, 0);
    }
    w.writeInteger(min);
    return w.toByteArray();
  }

  private static Transaction.Output datumOut(
      byte[] address, long coin, MultiAsset assets, Transaction.Output.OutputDatum datum) {
    return new Transaction.Output(
        address, new Value(coin, KalxasFixtures.toLedger(assets)), 0, 0, null, datum);
  }

  private static void writeIgnoredAddress(CborWriter w) {
    w.writeTag(121).writeArrayHeader(2);
    w.writeTag(121).writeArrayHeader(1);
    w.writeBytes(HEX.parseHex("02020202020202020202020202020202020202020202020202020202"));
    w.writeTag(122).writeArrayHeader(0);
  }

  private static void writeAssetPair(
      CborWriter w, Optional<AssetId> assetA, Optional<AssetId> assetB) {
    w.writeTag(121).writeArrayHeader(2);
    writeAsset(w, assetA);
    writeAsset(w, assetB);
  }

  private static void writeAsset(CborWriter w, Optional<AssetId> asset) {
    w.writeTag(121).writeArrayHeader(2);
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

  private static byte[] orderAddress() {
    return scriptAddress(HEX.parseHex(WingRidersV2.REQUEST_CRED_HEX));
  }

  private static byte[] scriptAddress(byte[] paymentCredential) {
    byte[] address = new byte[29];
    address[0] = 0x71;
    System.arraycopy(paymentCredential, 0, address, 1, paymentCredential.length);
    return address;
  }

  private static Optional<AssetId> assetRef(Properties p, String prefix) {
    String policy = p.getProperty(prefix + "_policy", "").trim();
    String name = p.getProperty(prefix + "_name", "").trim();
    if (policy.isEmpty() && name.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(new AssetId(HEX.parseHex(policy), HEX.parseHex(name)));
  }

  private static Properties load(String resource) {
    Properties p = new Properties();
    try (InputStream in = WingRidersV2OrderDecoderTest.class.getResourceAsStream(resource)) {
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

  private static BigInteger bigInt(Properties p, String key) {
    return new BigInteger(required(p, key));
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

  private record RequestFixture(
      String address,
      long coin,
      byte[] inlineDatum,
      Optional<AssetId> offerAsset,
      BigInteger offerQuantity,
      Optional<AssetId> minimumReceiveAsset,
      BigInteger minimumReceiveQuantity) {
    byte[] addressBytes() {
      return Bech32.decode(address).data();
    }

    MultiAsset value() {
      return offerAsset
          .map(asset -> new MultiAsset(Map.of(asset, offerQuantity)))
          .orElse(MultiAsset.EMPTY);
    }
  }

  private record RawRequestFixture(
      String address,
      byte[] paymentCredential,
      long coin,
      byte[] inlineDatum,
      Optional<AssetId> asset,
      Optional<BigInteger> quantity) {
    byte[] addressBytes() {
      return Bech32.decode(address).data();
    }

    MultiAsset value() {
      if (asset.isEmpty() || quantity.isEmpty()) {
        return MultiAsset.EMPTY;
      }
      return new MultiAsset(Map.of(asset.get(), quantity.get()));
    }
  }
}
