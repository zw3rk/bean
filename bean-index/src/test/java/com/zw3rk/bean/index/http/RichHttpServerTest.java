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
package com.zw3rk.bean.index.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.HandleIndex;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.cnt.AdaHandle;
import com.zw3rk.bean.index.cnt.AssetFingerprint;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.dex.DexPoolTracker;
import com.zw3rk.bean.index.dex.DexTradeTracker;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Rich entity HTTP surface e2e — address/transaction/asset/policy/output (ADR-0011; rules 4/8). */
final class RichHttpServerTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] MINSWAP_V1_POOL_NFT =
      HEX.parseHex("0be55d262b29f564998ff81efe21bdc0022621c12f15af08d0f2ddb1");
  private static final byte[] MINSWAP_V2_AUTHEN_POLICY =
      HEX.parseHex("f5808c2c990d86da54bfc97d89cee6efa20cd8461616359478d96b4c");
  private static final byte[] MINSWAP_V2_MSP = HEX.parseHex("4d5350");
  private final byte[] addrA = Fixtures.baseAddress(0x01, 0x02);
  private final byte[] addrB = Fixtures.baseAddress(0x03, 0x04);
  private final AssetId bean = Fixtures.asset(0x0A, "BEAN");
  private final AssetId min = Fixtures.asset(0x0B, "MIN");
  private RichHttpServer server;
  private HttpClient client;
  private String base;

  @BeforeEach
  void setUp() throws Exception {
    server = new RichHttpServer(sampleIndex());
    base = "http://127.0.0.1:" + server.start(0);
    client = HttpClient.newHttpClient();
  }

  /** The shared fixture index: one minting block with an ada output and a BEAN asset output. */
  private InMemoryIndex sampleIndex() {
    InMemoryIndex index = new InMemoryIndex();
    index.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x10,
                        List.of(),
                        List.of(
                            Fixtures.adaOut(addrA, 1_000_000L),
                            Fixtures.assetOut(addrB, 2_000_000L, Fixtures.oneAsset(bean, 7))),
                        Fixtures.oneAsset(bean, 7))))));
    return index;
  }

  @AfterEach
  void tearDown() {
    server.close();
  }

  private HttpResponse<String> get(String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void addressEntity() throws Exception {
    String r = get("/address/" + CardanoAddress.toBech32(addrA)).body();
    assertTrue(r.contains("\"coins\":1000000"), r);
    assertTrue(r.contains("\"stake_address\":\"stake_test1"));
  }

  @Test
  void transactionEntity() throws Exception {
    HttpResponse<String> r = get("/transaction/" + HEX.formatHex(Fixtures.txId(0x10)));
    assertEquals(200, r.statusCode());
    assertTrue(r.body().contains("\"slot_no\":100"));
    assertEquals(404, get("/transaction/" + "00".repeat(32)).statusCode());
  }

  @Test
  void assetAndPolicyEntities() throws Exception {
    String asset =
        get("/asset/" + HEX.formatHex(bean.policyId()) + "." + HEX.formatHex(bean.assetName()))
            .body();
    assertTrue(asset.contains(AssetFingerprint.of(KalxasFixtures.asset(bean))), asset);
    assertTrue(asset.contains("\"total_supply\":7"));

    String policy = get("/policy/" + HEX.formatHex(bean.policyId())).body();
    assertTrue(policy.contains("\"asset_count\":1"));
  }

  @Test
  void cntTokenLeaderboardRoute() throws Exception {
    HttpResponse<String> r = get("/cnt/tokens?ranking=top_supply&limit=10");
    assertEquals(200, r.statusCode());
    assertTrue(
        r.body().contains(AssetFingerprint.of(KalxasFixtures.asset(bean))), r.body());
    assertTrue(r.body().contains("\"supply\":7"), r.body());

    String newest = get("/tokens?ranking=newest&limit=10").body();
    assertTrue(newest.contains(AssetFingerprint.of(KalxasFixtures.asset(bean))), newest);

    String mostHolders = get("/tokens?ranking=most_holders&limit=10").body();
    assertTrue(
        mostHolders.contains(AssetFingerprint.of(KalxasFixtures.asset(bean))), mostHolders);
    assertTrue(mostHolders.contains("\"holder_count\":1"), mostHolders);
  }

  @Test
  void cntTokenLeaderboardRejectsNegativeLimit() throws Exception {
    HttpResponse<String> r = get("/cnt/tokens?limit=-1");
    assertEquals(400, r.statusCode());
    assertTrue(r.body().contains("limit must be >= 0"), r.body());
  }

  @Test
  void dexRoutesWhenEnabled() throws Exception {
    InMemoryIndex idx = new InMemoryIndex();
    DexPoolTracker pools = new DexPoolTracker();
    DexTradeTracker trades = new DexTradeTracker();
    IngestBlock first = poolBlock(100, 0xA1, 1, 0x50, "pool-a", 1_000_000L, 1000);
    IngestBlock second = poolBlock(200, 0xB2, 2, 0x51, "pool-a", 1_100_000L, 900);
    idx.apply(first);
    idx.apply(second);
    pools.apply(first);
    pools.apply(second);
    trades.apply(first);
    trades.apply(second);

    RichHttpServer s = new RichHttpServer(idx, null, new DexApi(pools, trades));
    try {
      String bu = "http://127.0.0.1:" + s.start(0);
      String poolId = HEX.formatHex("pool-a".getBytes(StandardCharsets.UTF_8));
      assertTrue(getAt(bu, "/dex/pools").body().contains("\"pool_id\":\"" + poolId + "\""));
      assertTrue(getAt(bu, "/dex/pool/" + poolId).body().contains("\"reserve_a\":1100000"));
      assertTrue(getAt(bu, "/dex/pairs").body().contains("\"pool_count\":1"));
      assertTrue(getAt(bu, "/dex/volume").body().contains("\"trade_count\":1"));

      String pair = trades.pairs().iterator().next();
      String encodedPair = URLEncoder.encode(pair, StandardCharsets.UTF_8);
      assertTrue(getAt(bu, "/dex/trades/" + encodedPair).body().contains("\"ada_volume\":100000"));
      assertTrue(
          getAt(bu, "/dex/ohlc/" + encodedPair + "?interval_slots=1000")
              .body()
              .contains("\"trades\":1"));
    } finally {
      s.close();
    }
  }

  @Test
  void minswapV2PoolPairResolverRouteUsesLiveIndexTip() throws Exception {
    InMemoryIndex idx = new InMemoryIndex();
    AssetId lp = new AssetId(MINSWAP_V2_AUTHEN_POLICY, HEX.parseHex("01020304"));
    IngestBlock block =
        new IngestBlock(
            Fixtures.point(123, 0xA1),
            7,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(
                        0x52,
                        List.of(),
                        List.of(minswapV2PoolOutput(lp, minswapV2PoolAddress()))))));
    idx.apply(block);

    RichHttpServer s = new RichHttpServer(idx);
    try {
      String bu = "http://127.0.0.1:" + s.start(0);
      String body = getAt(bu, "/dex/minswap-v2/pool-pair/" + assetId(lp)).body();
      assertTrue(body.contains("\"status\":\"CURRENT_UNAMBIGUOUS\""), body);
      assertTrue(body.contains("\"slot\":123"), body);
      assertTrue(body.contains("\"pool_id\":\"01020304\""), body);
      assertTrue(body.contains("\"lp_asset\":\"" + assetId(lp) + "\""), body);
      assertTrue(body.contains("\"asset_a\":{\"ada\":true}"), body);
      assertTrue(body.contains("\"asset_id\":\"" + assetId(min) + "\""), body);

      String snapshot = getAt(bu, "/dex/minswap-v2/pool-pairs").body();
      assertTrue(snapshot.contains("\"pair_count\":1"), snapshot);
      assertTrue(snapshot.contains("\"slot\":123"), snapshot);
      assertTrue(snapshot.contains("\"pairs\":[{"), snapshot);
      assertTrue(snapshot.contains("\"pool_id\":\"01020304\""), snapshot);
      assertTrue(snapshot.contains("\"lp_asset\":\"" + assetId(lp) + "\""), snapshot);

      AssetId unknown = new AssetId(MINSWAP_V2_AUTHEN_POLICY, HEX.parseHex("01020305"));
      String missing = getAt(bu, "/dex/minswap-v2/pool-pair/" + assetId(unknown)).body();
      assertTrue(missing.contains("\"status\":\"MISSING\""), missing);
      assertFalse(missing.contains("\"pool_pair\""), missing);
    } finally {
      s.close();
    }
  }

  @Test
  void dexRoutesReturnBadRequestWhenNotEnabled() throws Exception {
    HttpResponse<String> r = get("/dex/pools");
    assertEquals(400, r.statusCode());
    assertTrue(r.body().contains("dex API is not enabled"), r.body());
  }

  @Test
  void projectionRoutesReturnServiceUnavailableWhenBundleIsNotReady() throws Exception {
    InMemoryIndex idx = new InMemoryIndex();
    idx.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(
                        0x42,
                        List.of(),
                        List.of(Fixtures.adaOut(addrA, 1_000_000L)))))));
    RichHttpServer s =
        new RichHttpServer(
            idx,
            new HandleIndex(),
            new DexApi(new DexPoolTracker(), new DexTradeTracker()),
            new LedgerProjection(),
            0,
            null,
            null,
            false);
    try {
      String bu = "http://127.0.0.1:" + s.start(0);

      assertEquals(200, getAt(bu, "/address/" + CardanoAddress.toBech32(addrA)).statusCode());

      HttpResponse<String> dex = getAt(bu, "/dex/pools");
      assertEquals(503, dex.statusCode());
      assertTrue(dex.body().contains("DEX projection is warming"), dex.body());

      HttpResponse<String> ledger = getAt(bu, "/pools");
      assertEquals(503, ledger.statusCode());
      assertTrue(ledger.body().contains("ledger projection is warming"), ledger.body());

      HttpResponse<String> handleHistory = getAt(bu, "/handle/$cardano?at_slot=100");
      assertEquals(503, handleHistory.statusCode());
      assertTrue(
          handleHistory.body().contains("historical handle projection is warming"),
          handleHistory.body());
    } finally {
      s.close();
    }
  }

  @Test
  void outputEntity() throws Exception {
    String r = get("/output/0@" + HEX.formatHex(Fixtures.txId(0x10))).body();
    assertTrue(r.contains(CardanoAddress.toBech32(addrA)));
  }

  @Test
  void handleResolutionEntity() throws Exception {
    byte[] holder = Fixtures.baseAddress(0x05, 0x06);
    AssetId handleNft =
        new AssetId(AdaHandle.mainnetPolicy(), AdaHandle.classicAssetName("cardano"));
    InMemoryIndex idx = new InMemoryIndex();
    idx.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x20,
                        List.of(),
                        List.of(
                            Fixtures.assetOut(holder, 2_000_000L, Fixtures.oneAsset(handleNft, 1))),
                        Fixtures.oneAsset(handleNft, 1))))));
    RichHttpServer s = new RichHttpServer(idx);
    try {
      String b = "http://127.0.0.1:" + s.start(0);
      // Forward: $cardano → the holder address.
      HttpResponse<String> fwd =
          client.send(
              HttpRequest.newBuilder(URI.create(b + "/handle/$cardano")).GET().build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(200, fwd.statusCode());
      assertTrue(fwd.body().contains(CardanoAddress.toBech32(holder)), fwd.body());
      assertTrue(fwd.body().contains("\"handle\":\"$cardano\""), fwd.body());
      // Reverse: the address lists the handle it holds.
      String addr =
          client
              .send(
                  HttpRequest.newBuilder(
                          URI.create(b + "/address/" + CardanoAddress.toBech32(holder)))
                      .GET()
                      .build(),
                  HttpResponse.BodyHandlers.ofString())
              .body();
      assertTrue(addr.contains("\"$cardano\""), addr);
      // Unregistered handle → 404.
      int notFound =
          client
              .send(
                  HttpRequest.newBuilder(URI.create(b + "/handle/$nobody")).GET().build(),
                  HttpResponse.BodyHandlers.ofString())
              .statusCode();
      assertEquals(404, notFound);
    } finally {
      s.close();
    }
  }

  @Test
  void handleAtSlotResolvesHistorically() throws Exception {
    byte[] a = Fixtures.baseAddress(0x07, 0x08);
    byte[] b = Fixtures.baseAddress(0x09, 0x0A);
    AssetId h = new AssetId(AdaHandle.mainnetPolicy(), AdaHandle.classicAssetName("cardano"));
    IngestBlock mint =
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x40,
                        List.of(),
                        List.of(Fixtures.assetOut(a, 2_000_000L, Fixtures.oneAsset(h, 1))),
                        Fixtures.oneAsset(h, 1)))));
    IngestBlock move =
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(
                        0x41,
                        List.of(Fixtures.input(0x40, 0)),
                        List.of(Fixtures.assetOut(b, 2_000_000L, Fixtures.oneAsset(h, 1)))))));
    InMemoryIndex idx = new InMemoryIndex();
    HandleIndex handles = new HandleIndex();
    idx.apply(mint);
    idx.apply(move);
    handles.apply(mint);
    handles.apply(move);

    RichHttpServer s = new RichHttpServer(idx, handles);
    try {
      String bu = "http://127.0.0.1:" + s.start(0);
      HttpResponse<String> at150 = getAt(bu, "/handle/$cardano?at_slot=150");
      assertEquals(200, at150.statusCode());
      assertTrue(at150.body().contains(CardanoAddress.toBech32(a)), at150.body());
      assertTrue(at150.body().contains("\"at_slot\":150"));
      assertTrue(
          getAt(bu, "/handle/$cardano?at_slot=250").body().contains(CardanoAddress.toBech32(b)),
          "B held it at slot 250");
      // No at_slot → the current holder (B), via the live index.
      assertTrue(
          getAt(bu, "/handle/$cardano").body().contains(CardanoAddress.toBech32(b)),
          "current holder is B");
    } finally {
      s.close();
    }
  }

  /**
   * #32 crosscheck: the rich entity surface returns a byte-identical status + body whether served by
   * the default Helidon transport or the legacy JDK transport ({@code --legacy-http}).
   */
  @Test
  void respondsIdenticallyOnBothTransports() throws Exception {
    RichHttpServer helidon = new RichHttpServer(sampleIndex());
    RichHttpServer legacy = new RichHttpServer(sampleIndex());
    try {
      String hBase = "http://127.0.0.1:" + helidon.start(0, null, false);
      String jBase = "http://127.0.0.1:" + legacy.start(0, null, true);
      String beanAsset = HEX.formatHex(bean.policyId()) + "." + HEX.formatHex(bean.assetName());
      List<String> paths =
          List.of(
              "/address/" + CardanoAddress.toBech32(addrA),
              "/transaction/" + HEX.formatHex(Fixtures.txId(0x10)),
              "/transaction/" + "00".repeat(32), // 404
              "/asset/" + beanAsset,
              "/policy/" + HEX.formatHex(bean.policyId()),
              "/cnt/tokens?ranking=top_supply&limit=10",
              "/cnt/tokens?limit=-1", // 400
              "/dex/pools", // 400 dex not enabled
              "/unknown"); // 404
      for (String path : paths) {
        HttpResponse<String> h = getAt(hBase, path);
        HttpResponse<String> j = getAt(jBase, path);
        assertEquals(j.statusCode(), h.statusCode(), "status mismatch for " + path);
        assertEquals(j.body(), h.body(), "body mismatch for " + path);
      }
    } finally {
      helidon.close();
      legacy.close();
    }
  }

  private HttpResponse<String> getAt(String base, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private IngestBlock poolBlock(
      long slot, int hashFill, long blockNo, int txid, String poolId, long ada, long reserve) {
    MultiAsset value =
        new MultiAsset(
            Map.of(
                new AssetId(MINSWAP_V1_POOL_NFT, poolId.getBytes(StandardCharsets.UTF_8)),
                BigInteger.ONE,
                min,
                BigInteger.valueOf(reserve)));
    Transaction.Output out = Fixtures.assetOut(Fixtures.baseAddress(0x09, 0x09), ada, value);
    return new IngestBlock(
        Fixtures.point(slot, hashFill),
        blockNo,
        List.of(Fixtures.btx(Fixtures.tx(txid, List.of(), List.of(out)))));
  }

  private Transaction.Output minswapV2PoolOutput(AssetId lp, byte[] address) {
    return new Transaction.Output(
        address,
        new Transaction.Value(
            2_000_000L,
            new MultiAsset(
                Map.of(
                    new AssetId(MINSWAP_V2_AUTHEN_POLICY, MINSWAP_V2_MSP),
                    BigInteger.ONE,
                    lp,
                    BigInteger.valueOf(500),
                    min,
                    BigInteger.valueOf(200)))),
        0,
        0,
        null,
        new Transaction.Output.OutputDatum(null, new byte[] {(byte) 0xd8, 0x79, (byte) 0x80}));
  }

  private static byte[] minswapV2PoolAddress() {
    byte[] credential = HEX.parseHex("ea07b733d932129c378af627436e7cbc2ef0bf96e0036bb51b3bde6b");
    byte[] address = new byte[57];
    address[0] = 0x31;
    System.arraycopy(credential, 0, address, 1, credential.length);
    Arrays.fill(address, 29, address.length, (byte) 0x07);
    return address;
  }

  private static String assetId(AssetId asset) {
    return HEX.formatHex(asset.policyId()) + "." + HEX.formatHex(asset.assetName());
  }
}
