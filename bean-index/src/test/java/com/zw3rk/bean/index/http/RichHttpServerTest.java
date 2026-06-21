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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.HandleIndex;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.cnt.AdaHandle;
import com.zw3rk.bean.index.cnt.AssetFingerprint;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Rich entity HTTP surface e2e — address/transaction/asset/policy/output (ADR-0011; rules 4/8). */
final class RichHttpServerTest {

  private static final HexFormat HEX = HexFormat.of();
  private final byte[] addrA = Fixtures.baseAddress(0x01, 0x02);
  private final byte[] addrB = Fixtures.baseAddress(0x03, 0x04);
  private final AssetId bean = Fixtures.asset(0x0A, "BEAN");
  private RichHttpServer server;
  private HttpClient client;
  private String base;

  @BeforeEach
  void setUp() throws Exception {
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
    server = new RichHttpServer(index);
    base = "http://127.0.0.1:" + server.start(0);
    client = HttpClient.newHttpClient();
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
    assertTrue(asset.contains(AssetFingerprint.of(bean)), asset);
    assertTrue(asset.contains("\"total_supply\":7"));

    String policy = get("/policy/" + HEX.formatHex(bean.policyId())).body();
    assertTrue(policy.contains("\"asset_count\":1"));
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

  private HttpResponse<String> getAt(String base, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }
}
