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
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.KalxasFixtures;
import com.zw3rk.bean.index.cnt.AssetFingerprint;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.http.scan.ScanAddressApi;
import com.zw3rk.bean.index.http.scan.ScanAssetApi;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * cardanoscan address + asset/token reshapers (Phase 2) over a synthetic minting block. Rules 4/8.
 */
final class ScanAddressAssetTest {

  private static final HexFormat HEX = HexFormat.of();
  private final byte[] addrA = Fixtures.baseAddress(0x01, 0x02);
  private final byte[] addrB = Fixtures.baseAddress(0x03, 0x04);
  private final AssetId bean = Fixtures.asset(0x0A, "BEAN");

  /** One block: an ada output to A and a 7-BEAN output to B (BEAN minted in the same tx). */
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

  @Test
  void addressBalanceUtxoAndStake() {
    ScanAddressApi api = new ScanAddressApi(sampleIndex());

    String a = api.address(addrA);
    assertTrue(a.contains("\"balance\":{\"coin\":1000000"), a);
    assertTrue(a.contains("\"utxoCount\":1"), a);
    assertTrue(a.contains("\"stakeAddress\":\"stake"), a);

    assertTrue(api.balance(addrA).contains("\"balance\":1000000"));

    String utxos = api.utxoList(addrB);
    assertTrue(utxos.contains("\"coin\":2000000"), utxos);
    assertTrue(utxos.contains("\"quantity\":7"), utxos); // the BEAN token in the value
    assertTrue(utxos.contains(AssetFingerprint.of(KalxasFixtures.asset(bean))), utxos);
  }

  @Test
  void assetSupplyHoldersAndPolicy() {
    ScanAssetApi api = new ScanAssetApi(sampleIndex());

    String asset = api.asset(KalxasFixtures.asset(bean));
    assertTrue(asset.contains(AssetFingerprint.of(KalxasFixtures.asset(bean))), asset);
    assertTrue(asset.contains("\"totalSupply\":7"), asset);
    assertTrue(asset.contains("\"holderCount\":1"), asset);
    assertTrue(asset.contains("\"metadata\":null"), asset); // stubbed enrichment

    String holders = api.holdersByAsset(KalxasFixtures.asset(bean));
    assertTrue(holders.contains(CardanoAddress.toBech32(addrB)), holders);
    assertTrue(holders.contains("\"quantity\":7"), holders);

    String policy = api.assetsByPolicy(bean.policyId());
    assertTrue(policy.contains("\"assetCount\":1"), policy);
    assertTrue(policy.contains("\"supply\":7"), policy);
  }

  @Test
  void routesResolveAddressAndToken() throws Exception {
    HttpClient client = HttpClient.newHttpClient();
    try (CardanoscanHttpServer s = new CardanoscanHttpServer(sampleIndex(), null)) {
      String base = "http://127.0.0.1:" + s.start(0);
      // Web address route.
      String addr = get(client, base, "/address/" + CardanoAddress.toBech32(addrA));
      assertTrue(addr.contains("\"balance\":{\"coin\":1000000"), addr);
      // Web token route (policy.name form) + REST asset selector.
      String assetPath =
          "/token/" + HEX.formatHex(bean.policyId()) + "." + HEX.formatHex(bean.assetName());
      assertTrue(get(client, base, assetPath).contains("\"totalSupply\":7"));
      String assetId = HEX.formatHex(bean.policyId()) + HEX.formatHex(bean.assetName());
      assertTrue(
          get(client, base, "/api/v1/asset?assetId=" + assetId)
              .contains(AssetFingerprint.of(KalxasFixtures.asset(bean))));
      // REST balance + utxo list.
      assertTrue(
          get(client, base, "/api/v1/address/balance?address=" + CardanoAddress.toBech32(addrA))
              .contains("\"balance\":1000000"));
      // A fingerprint selector is explicitly unsupported → 400.
      assertEquals(
          400,
          status(
              client,
              base,
              "/api/v1/asset?fingerprint="
                  + URLEncoder.encode("asset1abc", StandardCharsets.UTF_8)));
    }
  }

  private static String get(HttpClient client, String base, String path) throws Exception {
    return client
        .send(
            HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
            HttpResponse.BodyHandlers.ofString())
        .body();
  }

  private static int status(HttpClient client, String base, String path) throws Exception {
    return client
        .send(
            HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
            HttpResponse.BodyHandlers.ofString())
        .statusCode();
  }
}
