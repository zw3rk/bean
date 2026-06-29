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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.cnt.PlutusData;
import com.zw3rk.bean.index.http.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** Durable WingRiders V2 live datum seeds for the future decoder cycle. */
final class WingRidersV2FixtureSeedTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final Path OFFICIAL_ORACLE_FIXTURE =
      Path.of("lode/research/dex/oracle-fixtures/wingriders-ada-wrt-official-2026-06-29.json");
  private static final Path OFFICIAL_NON_SWAP_STATE_FIXTURE =
      Path.of(
          "lode/research/dex/oracle-fixtures/"
              + "wingriders-ada-wrt-nonswap-state-official-2026-06-29.json");
  private static final Path OFFICIAL_TREASURY_REWARD_FIXTURE =
      Path.of(
          "lode/research/dex/oracle-fixtures/"
              + "wingriders-ada-wrt-treasury-reward-official-2026-06-29.json");

  @Test
  void livePoolAndRequestDatumSeedsDecodeAndHashToRecordedDatumHash() {
    for (String resource :
        List.of(
            "/dex/wingriders-v2/pools/constant-product-ada-wrt-1e39.properties",
            "/dex/wingriders-v2/pools/constant-product-ada-wrt-8c09.properties",
            "/dex/wingriders-v2/pools/constant-product-ada-wrt-61d6.properties",
            "/dex/wingriders-v2/pools/constant-product-ada-wrt-before-8c09.properties",
            "/dex/wingriders-v2/pools/constant-product-ada-wrt-before-61d6.properties",
            "/dex/wingriders-v2/pools/constant-product-ada-wrt-before-9ab50.properties",
            "/dex/wingriders-v2/pools/constant-product-ada-wrt-before-reward-063b.properties",
            "/dex/wingriders-v2/pools/constant-product-ada-wrt-before-treasury-0c6d.properties",
            "/dex/wingriders-v2/pools/constant-product-ada-wrt-reward-063b.properties",
            "/dex/wingriders-v2/pools/constant-product-ada-wrt-treasury-0c6d.properties",
            "/dex/wingriders-v2/pools/stableswap-djed-usdm-b648.properties",
            "/dex/wingriders-v2/requests/add-liquidity-ada-wrt-c175.properties",
            "/dex/wingriders-v2/requests/add-staking-rewards-ada-wrt-9b00.properties",
            "/dex/wingriders-v2/requests/constant-product-djed-d849.properties",
            "/dex/wingriders-v2/requests/extract-treasury-ada-wrt-eaba.properties",
            "/dex/wingriders-v2/requests/swap-ada-wrt-5b3f.properties",
            "/dex/wingriders-v2/requests/swap-wrt-ada-d9c4.properties",
            "/dex/wingriders-v2/requests/withdraw-liquidity-ada-wrt-260b.properties",
            "/dex/wingriders-v2/requests/stableswap-djed-iusd-676f.properties")) {
      Fixture fixture = load(resource);

      assertTrue(fixture.ref().contains("#"), resource);
      assertTrue(fixture.address().startsWith("addr1"), resource);
      assertEquals(28, fixture.paymentCredential().length, resource);
      assertTrue(fixture.coin() > 0, resource);
      assertArrayEquals(fixture.datumHash(), Blake2b.hash256(fixture.inlineDatum()), resource);

      PlutusData data = PlutusData.decode(fixture.inlineDatum());
      assertTrue(data instanceof PlutusData.Constr, resource);
      PlutusData.Constr c = (PlutusData.Constr) data;
      assertEquals(fixture.expectedTopConstructor(), c.alternative(), resource);
      assertEquals(fixture.expectedTopFields(), c.fields().size(), resource);
    }
  }

  @Test
  void liveAdaWrtPoolUpdatePinsOldNewPoolDeltaAndConsumedRequest() {
    Fixture before = load("/dex/wingriders-v2/pools/constant-product-ada-wrt-before-8c09.properties");
    Fixture after = load("/dex/wingriders-v2/pools/constant-product-ada-wrt-8c09.properties");
    Fixture request = load("/dex/wingriders-v2/requests/swap-wrt-ada-d9c4.properties");
    ScoopFixture scoop = loadScoop("/dex/wingriders-v2/scoops/ada-wrt-8c09.properties");

    assertEquals(scoop.oldPoolRef(), before.ref());
    assertEquals(scoop.newPoolRef(), after.ref());
    assertEquals(scoop.consumedRequestRef(), request.ref());
    assertEquals(scoop.expectedDeltaCoin(), after.coin() - before.coin());
    assertEquals(
        scoop.expectedDeltaAssetB(),
        after.assetBQuantity().orElseThrow().subtract(before.assetBQuantity().orElseThrow()));
    assertEquals(
        scoop.requestOfferQuantity(), request.offerQuantity().orElseThrow());
    assertEquals(scoop.expectedDeltaAssetB(), request.offerQuantity().orElseThrow());
    assertEquals(
        scoop.requestMinimumReceiveQuantity(), request.minimumReceiveQuantity().orElseThrow());
    assertTrue(
        BigInteger.valueOf(scoop.observedPayoutCoin().orElseThrow())
                .compareTo(scoop.requestMinimumReceiveQuantity())
            >= 0,
        "observed ADA payout satisfies the request minimum");
  }

  @Test
  void liveAdaWrtAdaToTokenPoolUpdatePinsOldNewPoolDeltaAndConsumedRequest() {
    Fixture before =
        load("/dex/wingriders-v2/pools/constant-product-ada-wrt-before-9ab50.properties");
    Fixture after =
        load("/dex/wingriders-v2/pools/constant-product-ada-wrt-before-8c09.properties");
    Fixture request = load("/dex/wingriders-v2/requests/swap-ada-wrt-5b3f.properties");
    ScoopFixture scoop = loadScoop("/dex/wingriders-v2/scoops/ada-wrt-9ab50.properties");

    assertEquals(scoop.oldPoolRef(), before.ref());
    assertEquals(scoop.newPoolRef(), after.ref());
    assertEquals(scoop.consumedRequestRef(), request.ref());
    assertEquals(scoop.expectedDeltaCoin(), after.coin() - before.coin());
    assertEquals(
        scoop.expectedDeltaAssetB(),
        after.assetBQuantity().orElseThrow().subtract(before.assetBQuantity().orElseThrow()));
    assertTrue(scoop.expectedDeltaCoin() > 0, "ADA-to-WRT increases gross pool coin");
    assertTrue(scoop.expectedDeltaAssetB().signum() < 0, "ADA-to-WRT decreases gross WRT");
    assertTrue(scoop.expectedDeltaReserveA().signum() > 0, "ADA reserve increases");
    assertTrue(scoop.expectedDeltaReserveB().signum() < 0, "WRT reserve decreases");
    assertEquals(scoop.requestOfferQuantity(), request.offerQuantity().orElseThrow());
    assertEquals(
        scoop.requestOfferQuantity(),
        BigInteger.valueOf(
            request.coin() - WingRidersV2.REQUEST_OIL_ADA - WingRidersV2.REQUEST_BATCHER_FEE_ADA));
    assertEquals(
        scoop.requestMinimumReceiveQuantity(), request.minimumReceiveQuantity().orElseThrow());
    assertEquals(
        scoop.expectedDeltaAssetB().negate(), scoop.observedPayoutAssetB().orElseThrow());
    assertTrue(
        scoop.observedPayoutAssetB().orElseThrow().compareTo(scoop.requestMinimumReceiveQuantity())
            >= 0,
        "observed WRT payout satisfies the request minimum");
  }

  @Test
  void liveAdaWrtAddLiquidityPoolUpdatePinsSameSignDeltaAndLpPayout() {
    Fixture before = load("/dex/wingriders-v2/pools/constant-product-ada-wrt-before-61d6.properties");
    Fixture after = load("/dex/wingriders-v2/pools/constant-product-ada-wrt-61d6.properties");
    Fixture request = load("/dex/wingriders-v2/requests/add-liquidity-ada-wrt-c175.properties");
    AddLiquidityScoopFixture scoop =
        loadAddLiquidityScoop("/dex/wingriders-v2/scoops/add-liquidity-ada-wrt-61d6.properties");

    assertEquals(scoop.oldPoolRef(), before.ref());
    assertEquals(scoop.newPoolRef(), after.ref());
    assertEquals(scoop.consumedRequestRef(), request.ref());
    assertEquals(scoop.expectedDeltaCoin(), after.coin() - before.coin());
    assertEquals(
        scoop.expectedDeltaAssetB(),
        after.assetBQuantity().orElseThrow().subtract(before.assetBQuantity().orElseThrow()));
    assertTrue(scoop.expectedDeltaReserveA().signum() > 0, "add-liquidity increases ADA reserve");
    assertTrue(scoop.expectedDeltaReserveB().signum() > 0, "add-liquidity increases WRT reserve");
    assertEquals(scoop.requestCoin(), request.coin());
    assertEquals(scoop.requestAssetBQuantity(), request.assetBQuantity().orElseThrow());
    assertTrue(scoop.observedPayoutLpQuantity().signum() > 0, "LP token payout is present");
  }

  @Test
  void liveAdaWrtWithdrawLiquidityPoolUpdatePinsSameSignDeltaAndReturnedPayouts() {
    Fixture before = load("/dex/wingriders-v2/pools/constant-product-ada-wrt-61d6.properties");
    Fixture after = load("/dex/wingriders-v2/pools/constant-product-ada-wrt-1e39.properties");
    Fixture request = load("/dex/wingriders-v2/requests/withdraw-liquidity-ada-wrt-260b.properties");
    WithdrawLiquidityScoopFixture scoop =
        loadWithdrawLiquidityScoop(
            "/dex/wingriders-v2/scoops/withdraw-liquidity-ada-wrt-1e39.properties");

    assertEquals(scoop.oldPoolRef(), before.ref());
    assertEquals(scoop.newPoolRef(), after.ref());
    assertEquals(scoop.consumedRequestRef(), request.ref());
    assertEquals(scoop.expectedDeltaCoin(), after.coin() - before.coin());
    assertEquals(
        scoop.expectedDeltaAssetB(),
        after.assetBQuantity().orElseThrow().subtract(before.assetBQuantity().orElseThrow()));
    assertTrue(scoop.expectedDeltaReserveA().signum() < 0, "withdraw decreases ADA reserve");
    assertTrue(scoop.expectedDeltaReserveB().signum() < 0, "withdraw decreases WRT reserve");
    assertEquals(scoop.requestLpQuantity(), request.lpTokenQuantity().orElseThrow());
    assertTrue(scoop.observedPayoutCoin() >= scoop.minimumReceiveCoin());
    assertTrue(
        scoop.observedPayoutAssetB().compareTo(scoop.minimumReceiveAssetBQuantity()) >= 0,
        "observed WRT payout satisfies request minimum");
  }

  @Test
  void liveAdaWrtTreasuryExtractionPinsZeroedTreasuryAndUnchangedReserves() {
    Fixture before =
        load("/dex/wingriders-v2/pools/constant-product-ada-wrt-before-treasury-0c6d.properties");
    Fixture after =
        load("/dex/wingriders-v2/pools/constant-product-ada-wrt-treasury-0c6d.properties");
    Fixture request = load("/dex/wingriders-v2/requests/extract-treasury-ada-wrt-eaba.properties");
    Properties scoop =
        loadProperties("/dex/wingriders-v2/scoops/extract-treasury-ada-wrt-0c6d.properties");

    assertEquals(required(scoop, "old_pool_ref"), before.ref());
    assertEquals(required(scoop, "new_pool_ref"), after.ref());
    assertEquals(required(scoop, "consumed_request_ref"), request.ref());
    assertEquals(
        new BigInteger(required(scoop, "expected_delta_coin")),
        BigInteger.valueOf(after.coin() - before.coin()));
    assertEquals(
        new BigInteger(required(scoop, "expected_delta_asset_b")),
        after.assetBQuantity().orElseThrow().subtract(before.assetBQuantity().orElseThrow()));
    assertEquals(
        new BigInteger(required(scoop, "expected_delta_reserve_a")),
        after.expectedReserveA().orElseThrow().subtract(before.expectedReserveA().orElseThrow()));
    assertEquals(
        new BigInteger(required(scoop, "expected_delta_reserve_b")),
        after.expectedReserveB().orElseThrow().subtract(before.expectedReserveB().orElseThrow()));
    assertEquals(BigInteger.ZERO, after.treasuryA().orElseThrow());
    assertEquals(BigInteger.ZERO, after.treasuryB().orElseThrow());
    assertEquals(
        before.treasuryA().orElseThrow().toString(), required(scoop, "extracted_treasury_a"));
    assertEquals(
        before.treasuryB().orElseThrow().toString(), required(scoop, "extracted_treasury_b"));
    assertEquals(Long.parseLong(required(scoop, "request_coin")), request.coin());
    assertEquals(
        new BigInteger(required(scoop, "observed_payout_asset_b")),
        before.assetBQuantity().orElseThrow().subtract(after.assetBQuantity().orElseThrow()));
  }

  @Test
  void liveAdaWrtStakingRewardPinsOneSidedAdaReserveIncrease() {
    Fixture before =
        load("/dex/wingriders-v2/pools/constant-product-ada-wrt-before-reward-063b.properties");
    Fixture after = load("/dex/wingriders-v2/pools/constant-product-ada-wrt-reward-063b.properties");
    Fixture request =
        load("/dex/wingriders-v2/requests/add-staking-rewards-ada-wrt-9b00.properties");
    Properties scoop =
        loadProperties("/dex/wingriders-v2/scoops/add-staking-rewards-ada-wrt-063b.properties");

    assertEquals(required(scoop, "old_pool_ref"), before.ref());
    assertEquals(required(scoop, "new_pool_ref"), after.ref());
    assertEquals(required(scoop, "consumed_request_ref"), request.ref());
    assertEquals(
        new BigInteger(required(scoop, "expected_delta_coin")),
        BigInteger.valueOf(after.coin() - before.coin()));
    assertEquals(
        new BigInteger(required(scoop, "expected_delta_asset_b")),
        after.assetBQuantity().orElseThrow().subtract(before.assetBQuantity().orElseThrow()));
    assertEquals(
        new BigInteger(required(scoop, "expected_delta_reserve_a")),
        after.expectedReserveA().orElseThrow().subtract(before.expectedReserveA().orElseThrow()));
    assertEquals(
        new BigInteger(required(scoop, "expected_delta_reserve_b")),
        after.expectedReserveB().orElseThrow().subtract(before.expectedReserveB().orElseThrow()));
    assertEquals(before.treasuryA().orElseThrow(), after.treasuryA().orElseThrow());
    assertEquals(before.treasuryB().orElseThrow(), after.treasuryB().orElseThrow());
    assertEquals(required(scoop, "staking_rewards"), required(request.properties(), "staking_rewards"));
    assertEquals(Long.parseLong(required(scoop, "request_coin")), request.coin());
  }

  @Test
  void officialWingRidersOracleMatchesPinnedAdaWrtSwapFixtures() throws IOException {
    Map<String, Object> root =
        asMap(JsonParser.parse(readOfficialOracleFixture(OFFICIAL_ORACLE_FIXTURE)));
    assertEquals("official_wingriders_graphql", root.get("source"));
    assertEquals("https://api.mainnet.wingriders.com/graphql", root.get("endpoint"));
    assertEquals("mainnet", root.get("network"));

    Map<String, Object> data = asMap(asMap(root.get("response")).get("data"));
    List<Object> interactions = asList(data.get("poolInteractions"));
    List<Object> volumes = asList(data.get("poolVolumeHistory"));
    List<Object> states = asList(data.get("poolState"));

    Fixture wrtToAdaRequest = load("/dex/wingriders-v2/requests/swap-wrt-ada-d9c4.properties");
    ScoopFixture wrtToAdaScoop = loadScoop("/dex/wingriders-v2/scoops/ada-wrt-8c09.properties");
    Map<String, Object> wrtToAdaOracle = interactionByUtxo(interactions, wrtToAdaRequest.ref());
    assertOfficialSwapMatchesFixture(
        wrtToAdaOracle,
        wrtToAdaRequest,
        wrtToAdaScoop,
        Optional.of(wrtToAdaScoop.expectedDeltaReserveA().negate()),
        Optional.empty());

    Fixture adaToWrtRequest = load("/dex/wingriders-v2/requests/swap-ada-wrt-5b3f.properties");
    ScoopFixture adaToWrtScoop = loadScoop("/dex/wingriders-v2/scoops/ada-wrt-9ab50.properties");
    Map<String, Object> adaToWrtOracle = interactionByUtxo(interactions, adaToWrtRequest.ref());
    assertOfficialSwapMatchesFixture(
        adaToWrtOracle,
        adaToWrtRequest,
        adaToWrtScoop,
        Optional.empty(),
        Optional.of(adaToWrtScoop.expectedDeltaReserveB().negate()));

    assertEquals(1, volumes.size());
    Map<String, Object> volume = asMap(volumes.getFirst());
    assertEquals(190838711L, volume.get("startSlot"));
    assertEquals(190840644L, volume.get("endSlot"));
    assertEquals(adaToWrtRequest.offerQuantity().orElseThrow().toString(), volume.get("volumeA"));
    assertEquals(wrtToAdaRequest.offerQuantity().orElseThrow().toString(), volume.get("volumeB"));
    assertEquals(wrtToAdaScoop.expectedDeltaReserveA().negate().toString(), volume.get("outputVolumeA"));
    assertEquals(adaToWrtScoop.expectedDeltaReserveB().negate().toString(), volume.get("outputVolumeB"));

    Fixture finalPool = load("/dex/wingriders-v2/pools/constant-product-ada-wrt-8c09.properties");
    assertEquals(1, states.size());
    Map<String, Object> state = asMap(states.getFirst());
    assertEquals(
        finalPool.expectedReserveA().orElseThrow(),
        new BigInteger(string(state, "qtyPoolA")).add(BigInteger.valueOf(3_000_000L)),
        "official state excludes 3 ADA of pool minimum value from qtyPoolA");
    assertEquals(finalPool.expectedReserveB().orElseThrow(), new BigInteger(string(state, "qtyPoolB")));
    assertEquals(finalPool.treasuryA().orElseThrow().toString(), state.get("qtyTreasuryA"));
    assertEquals(finalPool.treasuryB().orElseThrow().toString(), state.get("qtyTreasuryB"));
  }

  @Test
  void officialWingRidersNonSwapStateOracleMatchesPinnedAdaWrtFixtures() throws IOException {
    Map<String, Object> root =
        asMap(JsonParser.parse(readOfficialOracleFixture(OFFICIAL_NON_SWAP_STATE_FIXTURE)));
    assertEquals("official_wingriders_graphql", root.get("source"));
    assertEquals("https://api.mainnet.wingriders.com/graphql", root.get("endpoint"));
    assertEquals("mainnet", root.get("network"));

    Map<String, Object> data = asMap(asMap(root.get("response")).get("data"));
    List<Object> interactions = asList(data.get("poolInteractions"));
    Map<String, Object> afterAdd = singleState(data, "addState");
    Map<String, Object> afterWithdraw = singleState(data, "withdrawState");

    Fixture addRequest = load("/dex/wingriders-v2/requests/add-liquidity-ada-wrt-c175.properties");
    AddLiquidityScoopFixture addScoop =
        loadAddLiquidityScoop("/dex/wingriders-v2/scoops/add-liquidity-ada-wrt-61d6.properties");
    Fixture addPool = load("/dex/wingriders-v2/pools/constant-product-ada-wrt-61d6.properties");
    Map<String, Object> addOracle = interactionByUtxo(interactions, addRequest.ref());
    assertOfficialAddLiquidityMatchesFixture(addOracle, addRequest, addScoop);

    Fixture withdrawRequest =
        load("/dex/wingriders-v2/requests/withdraw-liquidity-ada-wrt-260b.properties");
    Fixture withdrawPool = load("/dex/wingriders-v2/pools/constant-product-ada-wrt-1e39.properties");
    WithdrawLiquidityScoopFixture withdrawScoop =
        loadWithdrawLiquidityScoop(
            "/dex/wingriders-v2/scoops/withdraw-liquidity-ada-wrt-1e39.properties");
    Map<String, Object> withdrawOracle = interactionByUtxo(interactions, withdrawRequest.ref());
    assertOfficialWithdrawLiquidityMatchesFixture(withdrawOracle, withdrawRequest, withdrawScoop);

    assertOfficialPoolStateMatchesFixture(afterAdd, addPool);
    assertOfficialPoolStateMatchesFixture(afterWithdraw, withdrawPool);
    assertEquals(
        withdrawScoop.expectedDeltaReserveA(),
        normalizedOfficialReserveA(afterWithdraw).subtract(normalizedOfficialReserveA(afterAdd)));
    assertEquals(
        withdrawScoop.expectedDeltaReserveB(),
        new BigInteger(string(afterWithdraw, "qtyPoolB"))
            .subtract(new BigInteger(string(afterAdd, "qtyPoolB"))));
    assertEquals(
        withdrawScoop.requestLpQuantity().negate(),
        new BigInteger(string(afterWithdraw, "qtyIssuedShares"))
            .subtract(new BigInteger(string(afterAdd, "qtyIssuedShares"))));
  }

  @Test
  void officialWingRidersTreasuryRewardOracleMatchesPinnedAdaWrtFixtures() throws IOException {
    Map<String, Object> root =
        asMap(JsonParser.parse(readOfficialOracleFixture(OFFICIAL_TREASURY_REWARD_FIXTURE)));
    assertEquals("official_wingriders_graphql", root.get("source"));
    assertEquals("https://api.mainnet.wingriders.com/graphql", root.get("endpoint"));
    assertEquals("mainnet", root.get("network"));

    List<Object> interactions =
        asList(asMap(asMap(root.get("response")).get("data")).get("poolInteractions"));
    Fixture treasuryRequest =
        load("/dex/wingriders-v2/requests/extract-treasury-ada-wrt-eaba.properties");
    Properties treasuryScoop =
        loadProperties("/dex/wingriders-v2/scoops/extract-treasury-ada-wrt-0c6d.properties");
    assertOfficialExtractTreasuryMatchesFixture(
        interactionByUtxo(interactions, treasuryRequest.ref()), treasuryRequest, treasuryScoop);

    Fixture rewardRequest =
        load("/dex/wingriders-v2/requests/add-staking-rewards-ada-wrt-9b00.properties");
    Properties rewardScoop =
        loadProperties("/dex/wingriders-v2/scoops/add-staking-rewards-ada-wrt-063b.properties");
    assertOfficialAddStakingRewardsMatchesFixture(
        interactionByUtxo(interactions, rewardRequest.ref()), rewardRequest, rewardScoop);
  }

  private static Fixture load(String resource) {
    Properties p = loadProperties(resource);
    String txId = required(p, "tx_id");
    long outputIndex = Long.parseLong(required(p, "output_index"));
    return new Fixture(
        txId + "#" + outputIndex,
        required(p, "address"),
        hex(p, "payment_credential"),
        Long.parseLong(required(p, "coin")),
        hex(p, "datum_hash"),
        Integer.parseInt(required(p, "expected_top_constructor")),
        Integer.parseInt(required(p, "expected_top_fields")),
        hex(p, "inline_datum"),
        optionalBigInt(p, "asset_b_quantity"),
        optionalBigInt(p, "lp_token_quantity"),
        optionalBigInt(p, "offer_quantity"),
        optionalBigInt(p, "minimum_receive_quantity"),
        optionalBigInt(p, "expected_reserve_a"),
        optionalBigInt(p, "expected_reserve_b"),
        optionalBigInt(p, "treasury_a"),
        optionalBigInt(p, "treasury_b"),
        optionalBigInt(p, "requested_lp_quantity"),
        p);
  }

  private static Properties loadProperties(String resource) {
    Properties p = new Properties();
    try (InputStream in = WingRidersV2FixtureSeedTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + resource, e);
    }
    return p;
  }

  private static ScoopFixture loadScoop(String resource) {
    Properties p = new Properties();
    try (InputStream in = WingRidersV2FixtureSeedTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + resource, e);
    }
    return new ScoopFixture(
        required(p, "old_pool_ref"),
        required(p, "new_pool_ref"),
        required(p, "consumed_request_ref"),
        Long.parseLong(required(p, "expected_delta_coin")),
        new BigInteger(required(p, "expected_delta_asset_b")),
        new BigInteger(required(p, "expected_delta_reserve_a")),
        new BigInteger(required(p, "expected_delta_reserve_b")),
        new BigInteger(required(p, "request_offer_quantity")),
        new BigInteger(required(p, "request_minimum_receive_quantity")),
        optionalLong(p, "observed_payout_coin"),
        optionalBigInt(p, "observed_payout_asset_b"));
  }

  private static AddLiquidityScoopFixture loadAddLiquidityScoop(String resource) {
    Properties p = new Properties();
    try (InputStream in = WingRidersV2FixtureSeedTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + resource, e);
    }
    return new AddLiquidityScoopFixture(
        required(p, "old_pool_ref"),
        required(p, "new_pool_ref"),
        required(p, "consumed_request_ref"),
        Long.parseLong(required(p, "expected_delta_coin")),
        new BigInteger(required(p, "expected_delta_asset_b")),
        new BigInteger(required(p, "expected_delta_reserve_a")),
        new BigInteger(required(p, "expected_delta_reserve_b")),
        Long.parseLong(required(p, "request_coin")),
        new BigInteger(required(p, "request_asset_b_quantity")),
        new BigInteger(required(p, "observed_payout_lp_quantity")));
  }

  private static WithdrawLiquidityScoopFixture loadWithdrawLiquidityScoop(String resource) {
    Properties p = new Properties();
    try (InputStream in = WingRidersV2FixtureSeedTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + resource, e);
    }
    return new WithdrawLiquidityScoopFixture(
        required(p, "old_pool_ref"),
        required(p, "new_pool_ref"),
        required(p, "consumed_request_ref"),
        Long.parseLong(required(p, "expected_delta_coin")),
        new BigInteger(required(p, "expected_delta_asset_b")),
        new BigInteger(required(p, "expected_delta_reserve_a")),
        new BigInteger(required(p, "expected_delta_reserve_b")),
        new BigInteger(required(p, "request_lp_quantity")),
        Long.parseLong(required(p, "minimum_receive_coin")),
        new BigInteger(required(p, "minimum_receive_asset_b_quantity")),
        Long.parseLong(required(p, "observed_payout_coin")),
        new BigInteger(required(p, "observed_payout_asset_b")));
  }

  private static byte[] hex(Properties p, String key) {
    return HEX.parseHex(required(p, key));
  }

  private static String required(Properties p, String key) {
    String value = p.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("missing " + key);
    }
    return value.trim();
  }

  private static Optional<BigInteger> optionalBigInt(Properties p, String key) {
    String value = p.getProperty(key, "").trim();
    return value.isEmpty() ? Optional.empty() : Optional.of(new BigInteger(value));
  }

  private static Optional<Long> optionalLong(Properties p, String key) {
    String value = p.getProperty(key, "").trim();
    return value.isEmpty() ? Optional.empty() : Optional.of(Long.parseLong(value));
  }

  private static String readOfficialOracleFixture(Path fixture) throws IOException {
    for (Path path : List.of(fixture, Path.of("..").resolve(fixture))) {
      if (Files.exists(path)) {
        return Files.readString(path, StandardCharsets.UTF_8);
      }
    }
    throw new IOException("missing " + fixture);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> asMap(Object value) {
    return (Map<String, Object>) value;
  }

  @SuppressWarnings("unchecked")
  private static List<Object> asList(Object value) {
    return (List<Object>) value;
  }

  private static String string(Map<String, Object> map, String key) {
    Object value = map.get(key);
    if (!(value instanceof String s)) {
      throw new IllegalStateException("missing string " + key);
    }
    return s;
  }

  private static Map<String, Object> singleState(Map<String, Object> data, String key) {
    List<Object> states = asList(data.get(key));
    assertEquals(1, states.size(), key);
    return asMap(states.getFirst());
  }

  private static void assertOfficialPoolStateMatchesFixture(
      Map<String, Object> state, Fixture fixture) {
    Map<String, Object> asset = asMap(state.get("asset"));
    assertEquals(
        "026a18d04a0c642759bb3d83b12e3344894e5c1c7b2aeb1a2113a570",
        asset.get("policyId"));
    assertEquals(
        "dec347c549f618e80d97682b5b4c6985256503bbb3f3955831f5679cdb8de72f",
        asset.get("assetName"));
    assertEquals(
        fixture.expectedReserveA().orElseThrow(),
        normalizedOfficialReserveA(state),
        "official state excludes 3 ADA of pool minimum value from qtyPoolA");
    assertEquals(fixture.expectedReserveB().orElseThrow(), new BigInteger(string(state, "qtyPoolB")));
    assertEquals(fixture.treasuryA().orElseThrow().toString(), state.get("qtyTreasuryA"));
    assertEquals(fixture.treasuryB().orElseThrow().toString(), state.get("qtyTreasuryB"));
  }

  private static BigInteger normalizedOfficialReserveA(Map<String, Object> state) {
    return new BigInteger(string(state, "qtyPoolA")).add(BigInteger.valueOf(3_000_000L));
  }

  private static Map<String, Object> interactionByUtxo(List<Object> interactions, String utxoId) {
    return interactions.stream()
        .map(WingRidersV2FixtureSeedTest::asMap)
        .filter(row -> utxoId.equals(row.get("utxoId")))
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("missing oracle interaction " + utxoId));
  }

  private static void assertOfficialSwapMatchesFixture(
      Map<String, Object> oracle,
      Fixture request,
      ScoopFixture scoop,
      Optional<BigInteger> expectedAdaOut,
      Optional<BigInteger> expectedAssetBOut) {
    assertEquals("SwapInteraction", oracle.get("__typename"));
    assertEquals("SWAP", oracle.get("type"));
    assertEquals("APPLIED", oracle.get("status"));
    assertEquals("CONSTANT_PRODUCT", oracle.get("poolType"));
    assertEquals("V1", oracle.get("poolVersion"), "official app version label differs from local Dex enum");
    assertEquals(request.ref(), oracle.get("utxoId"));
    assertEquals(request.ref().substring(0, request.ref().indexOf('#')), oracle.get("txHash"));
    assertEquals(scoop.newPoolRef().substring(0, scoop.newPoolRef().indexOf('#')), oracle.get("outputTxHash"));

    Map<String, Object> lockedToken = asMap(oracle.get("lockedToken"));
    Map<String, Object> minWantedToken = asMap(oracle.get("minWantedToken"));
    assertEquals(request.offerQuantity().orElseThrow().toString(), lockedToken.get("quantity"));
    assertEquals(request.minimumReceiveQuantity().orElseThrow().toString(), minWantedToken.get("quantity"));

    List<Object> paidAgentFee = asList(oracle.get("paidAgentFee"));
    assertEquals(1, paidAgentFee.size());
    BigInteger requestOil = new BigInteger(string(oracle, "requestOilLovelace"));
    BigInteger agentFee = new BigInteger(string(asMap(paidAgentFee.getFirst()), "quantity"));
    BigInteger adaLocked =
        lockedToken.get("policyId").equals("") ? new BigInteger(string(lockedToken, "quantity")) : BigInteger.ZERO;
    assertEquals(BigInteger.valueOf(request.coin()), adaLocked.add(requestOil).add(agentFee));

    if (expectedAdaOut.isPresent()) {
      assertEquals(expectedAdaOut.orElseThrow().toString(), oracle.get("swappedQuantity"));
    }
    if (expectedAssetBOut.isPresent()) {
      assertEquals(expectedAssetBOut.orElseThrow().toString(), oracle.get("swappedQuantity"));
    }
  }

  private static void assertOfficialAddLiquidityMatchesFixture(
      Map<String, Object> oracle, Fixture request, AddLiquidityScoopFixture scoop) {
    assertEquals("AddLiquidityInteraction", oracle.get("__typename"));
    assertEquals("ADD_LIQUIDITY", oracle.get("type"));
    assertEquals("APPLIED", oracle.get("status"));
    assertEquals("CONSTANT_PRODUCT", oracle.get("poolType"));
    assertEquals("V1", oracle.get("poolVersion"), "official app version label differs from local Dex enum");
    assertEquals(request.ref(), oracle.get("utxoId"));
    assertEquals(request.ref().substring(0, request.ref().indexOf('#')), oracle.get("txHash"));
    assertEquals(scoop.newPoolRef().substring(0, scoop.newPoolRef().indexOf('#')), oracle.get("outputTxHash"));

    Map<String, Object> tokenA = asMap(oracle.get("tokenA"));
    Map<String, Object> tokenB = asMap(oracle.get("tokenB"));
    assertAssetQuantity(tokenA, "", "", scoop.expectedDeltaReserveA());
    assertAssetQuantity(
        tokenB,
        "c0ee29a85b13209423b10447d3c2e6a50641a15c57770e27cb9d5073",
        "57696e67526964657273",
        scoop.expectedDeltaReserveB());
    assertEquals(request.assetBQuantity().orElseThrow(), new BigInteger(string(tokenB, "quantity")));
    assertEquals(request.requestedLpQuantity().orElseThrow().toString(), oracle.get("minWantedShares"));
    assertEquals(scoop.observedPayoutLpQuantity().toString(), oracle.get("receivedShares"));

    BigInteger requestOil = new BigInteger(string(oracle, "requestOilLovelace"));
    BigInteger agentFee = singlePaidAgentFee(oracle);
    assertEquals(
        BigInteger.valueOf(request.coin()),
        new BigInteger(string(tokenA, "quantity")).add(requestOil).add(agentFee));
  }

  private static void assertOfficialWithdrawLiquidityMatchesFixture(
      Map<String, Object> oracle, Fixture request, WithdrawLiquidityScoopFixture scoop) {
    assertEquals("WithdrawLiquidityInteraction", oracle.get("__typename"));
    assertEquals("WITHDRAW_LIQUIDITY", oracle.get("type"));
    assertEquals("APPLIED", oracle.get("status"));
    assertEquals("CONSTANT_PRODUCT", oracle.get("poolType"));
    assertEquals("V1", oracle.get("poolVersion"), "official app version label differs from local Dex enum");
    assertEquals(request.ref(), oracle.get("utxoId"));
    assertEquals(request.ref().substring(0, request.ref().indexOf('#')), oracle.get("txHash"));
    assertEquals(scoop.newPoolRef().substring(0, scoop.newPoolRef().indexOf('#')), oracle.get("outputTxHash"));

    assertEquals(scoop.requestLpQuantity().toString(), oracle.get("withdrawnShares"));
    assertAssetQuantity(
        asMap(oracle.get("minWantedTokenA")),
        "",
        "",
        BigInteger.valueOf(scoop.minimumReceiveCoin()));
    assertAssetQuantity(
        asMap(oracle.get("minWantedTokenB")),
        "c0ee29a85b13209423b10447d3c2e6a50641a15c57770e27cb9d5073",
        "57696e67526964657273",
        scoop.minimumReceiveAssetBQuantity());
    assertEquals(scoop.expectedDeltaReserveA().negate().toString(), oracle.get("receivedA"));
    assertEquals(scoop.observedPayoutAssetB().toString(), oracle.get("receivedB"));

    BigInteger requestOil = new BigInteger(string(oracle, "requestOilLovelace"));
    BigInteger agentFee = singlePaidAgentFee(oracle);
    assertEquals(BigInteger.valueOf(request.coin()), requestOil.add(agentFee));
    assertEquals(
        BigInteger.valueOf(scoop.observedPayoutCoin()),
        new BigInteger(string(oracle, "receivedA")).add(requestOil));
  }

  private static void assertAssetQuantity(
      Map<String, Object> token, String policyId, String assetName, BigInteger quantity) {
    assertEquals(policyId, token.get("policyId"));
    assertEquals(assetName, token.get("assetName"));
    assertEquals(quantity.toString(), token.get("quantity"));
  }

  private static BigInteger singlePaidAgentFee(Map<String, Object> oracle) {
    List<Object> paidAgentFee = asList(oracle.get("paidAgentFee"));
    assertEquals(1, paidAgentFee.size());
    Map<String, Object> fee = asMap(paidAgentFee.getFirst());
    assertEquals("", fee.get("policyId"));
    assertEquals("", fee.get("assetName"));
    return new BigInteger(string(fee, "quantity"));
  }

  private static void assertOfficialExtractTreasuryMatchesFixture(
      Map<String, Object> oracle, Fixture request, Properties scoop) {
    assertEquals("ExtractTreasuryInteraction", oracle.get("__typename"));
    assertEquals("EXTRACT_TREASURY", oracle.get("type"));
    assertEquals("APPLIED", oracle.get("status"));
    assertEquals("CONSTANT_PRODUCT", oracle.get("poolType"));
    assertEquals("V1", oracle.get("poolVersion"), "official app version label differs from local Dex enum");
    assertEquals("PROTOCOL", oracle.get("treasuryType"));
    assertEquals(request.ref(), oracle.get("utxoId"));
    assertEquals(request.ref().substring(0, request.ref().indexOf('#')), oracle.get("txHash"));
    assertEquals(required(scoop, "tx_id"), oracle.get("outputTxHash"));
    assertEquals(required(scoop, "extracted_treasury_a"), oracle.get("extractedA"));
    assertEquals(required(scoop, "extracted_treasury_b"), oracle.get("extractedB"));

    BigInteger requestOil = new BigInteger(string(oracle, "requestOilLovelace"));
    BigInteger agentFee = singlePaidAgentFee(oracle);
    assertEquals(new BigInteger(required(scoop, "request_oil")), requestOil);
    assertEquals(new BigInteger(required(scoop, "agent_fee")), agentFee);
    assertEquals(BigInteger.valueOf(request.coin()), requestOil.add(agentFee));
  }

  private static void assertOfficialAddStakingRewardsMatchesFixture(
      Map<String, Object> oracle, Fixture request, Properties scoop) {
    assertEquals("AddStakingRewardsInteraction", oracle.get("__typename"));
    assertEquals("ADD_STAKING_REWARDS", oracle.get("type"));
    assertEquals("APPLIED", oracle.get("status"));
    assertEquals("CONSTANT_PRODUCT", oracle.get("poolType"));
    assertEquals("V1", oracle.get("poolVersion"), "official app version label differs from local Dex enum");
    assertEquals(request.ref(), oracle.get("utxoId"));
    assertEquals(request.ref().substring(0, request.ref().indexOf('#')), oracle.get("txHash"));
    assertEquals(required(scoop, "tx_id"), oracle.get("outputTxHash"));
    assertEquals(required(scoop, "staking_rewards"), oracle.get("stakingRewards"));

    BigInteger requestOil = new BigInteger(string(oracle, "requestOilLovelace"));
    BigInteger agentFee = singlePaidAgentFee(oracle);
    assertEquals(new BigInteger(required(scoop, "request_oil")), requestOil);
    assertEquals(new BigInteger(required(scoop, "agent_fee")), agentFee);
    assertEquals(
        BigInteger.valueOf(request.coin()),
        new BigInteger(required(scoop, "staking_rewards")).add(requestOil).add(agentFee));
  }

  private record Fixture(
      String ref,
      String address,
      byte[] paymentCredential,
      long coin,
      byte[] datumHash,
      int expectedTopConstructor,
      int expectedTopFields,
      byte[] inlineDatum,
      Optional<BigInteger> assetBQuantity,
      Optional<BigInteger> lpTokenQuantity,
      Optional<BigInteger> offerQuantity,
      Optional<BigInteger> minimumReceiveQuantity,
      Optional<BigInteger> expectedReserveA,
      Optional<BigInteger> expectedReserveB,
      Optional<BigInteger> treasuryA,
      Optional<BigInteger> treasuryB,
      Optional<BigInteger> requestedLpQuantity,
      Properties properties) {}

  private record ScoopFixture(
      String oldPoolRef,
      String newPoolRef,
      String consumedRequestRef,
      long expectedDeltaCoin,
      BigInteger expectedDeltaAssetB,
      BigInteger expectedDeltaReserveA,
      BigInteger expectedDeltaReserveB,
      BigInteger requestOfferQuantity,
      BigInteger requestMinimumReceiveQuantity,
      Optional<Long> observedPayoutCoin,
      Optional<BigInteger> observedPayoutAssetB) {}

  private record AddLiquidityScoopFixture(
      String oldPoolRef,
      String newPoolRef,
      String consumedRequestRef,
      long expectedDeltaCoin,
      BigInteger expectedDeltaAssetB,
      BigInteger expectedDeltaReserveA,
      BigInteger expectedDeltaReserveB,
      long requestCoin,
      BigInteger requestAssetBQuantity,
      BigInteger observedPayoutLpQuantity) {}

  private record WithdrawLiquidityScoopFixture(
      String oldPoolRef,
      String newPoolRef,
      String consumedRequestRef,
      long expectedDeltaCoin,
      BigInteger expectedDeltaAssetB,
      BigInteger expectedDeltaReserveA,
      BigInteger expectedDeltaReserveB,
      BigInteger requestLpQuantity,
      long minimumReceiveCoin,
      BigInteger minimumReceiveAssetBQuantity,
      long observedPayoutCoin,
      BigInteger observedPayoutAssetB) {}
}
