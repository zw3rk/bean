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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.WitnessSet.PlutusScript.Language;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** End-to-end test of the Kupo-compatible HTTP surface over an in-process index (rules 4/8). */
final class KupoHttpServerTest {

  private static final HexFormat HEX = HexFormat.of();
  private final byte[] addrA = Fixtures.baseAddress(0x01, 0x02);
  private final byte[] addrB = Fixtures.baseAddress(0x03, 0x04);
  private final AssetId bean = Fixtures.asset(0x0A, "BEAN");
  private final byte[] witnessDatum = {0x01};
  private final byte[] aux = {(byte) 0xa1, 0x00, 0x01};
  private final WitnessSet.PlutusScript script = Fixtures.plutusScript(Language.V2, 0x42);

  private KupoHttpServer server;
  private HttpClient client;
  private String base;

  @BeforeEach
  void setUp() throws IOException {
    server = new KupoHttpServer(sampleIndex());
    int port = server.start(0);
    base = "http://127.0.0.1:" + port;
    client = HttpClient.newHttpClient();
  }

  /** The shared fixture index: one block with an ada output, an asset output, a datum/script/metadata. */
  private InMemoryIndex sampleIndex() {
    InMemoryIndex index = new InMemoryIndex();
    WitnessSet wits =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(script),
            List.of(),
            List.of(witnessDatum),
            List.of());
    var tx =
        Fixtures.tx(
            0x10,
            List.of(),
            List.of(
                Fixtures.adaOut(addrA, 1_000_000L),
                Fixtures.assetOut(addrB, 2_000_000L, Fixtures.oneAsset(bean, 7))));
    index.apply(
        new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of(Fixtures.btx(tx, wits, aux, true))));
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
  void health() throws Exception {
    HttpResponse<String> r = get("/health");
    assertEquals(200, r.statusCode());
    assertTrue(r.body().contains("\"connected\":true"));
    assertTrue(r.body().contains("\"most_recent_checkpoint\":100"));
  }

  @Test
  void allMatchesAndByAddress() throws Exception {
    String all = get("/matches?allow_full_scan=true").body();
    assertTrue(all.contains(CardanoAddress.toBech32(addrA)));
    assertTrue(all.contains(CardanoAddress.toBech32(addrB)));

    String byA = get("/matches/" + CardanoAddress.toBech32(addrA)).body();
    assertTrue(byA.contains(CardanoAddress.toBech32(addrA)));
    assertTrue(byA.contains("\"coins\":1000000"));
    org.junit.jupiter.api.Assertions.assertFalse(byA.contains(CardanoAddress.toBech32(addrB)));
  }

  @Test
  void wildcardMatchesRequireExplicitFullScanOptIn() throws Exception {
    HttpResponse<String> r = get("/matches");
    assertEquals(400, r.statusCode());
    assertTrue(r.body().contains("wildcard matches require allow_full_scan=true"), r.body());
  }

  @Test
  void byAssetPolicy() throws Exception {
    String byAsset =
        get("/matches/" + HEX.formatHex(bean.policyId()) + "." + HEX.formatHex(bean.assetName()))
            .body();
    assertTrue(byAsset.contains(CardanoAddress.toBech32(addrB)), "the asset holder");
    assertTrue(
        byAsset.contains(HEX.formatHex(bean.policyId()) + "." + HEX.formatHex(bean.assetName())));
  }

  @Test
  void datumScriptMetadata() throws Exception {
    HttpResponse<String> datum = get("/datums/" + HEX.formatHex(Blake2b.hash256(witnessDatum)));
    assertEquals(200, datum.statusCode());
    assertTrue(datum.body().contains("\"datum\":\"01\""));

    HttpResponse<String> scriptResp = get("/scripts/" + HEX.formatHex(script.scriptHash()));
    assertEquals(200, scriptResp.statusCode());
    assertTrue(scriptResp.body().contains("plutus:v2"));

    assertTrue(get("/metadata/100").body().contains("\"raw_metadata\":\"a10001\""));
  }

  @Test
  void unknownDatumIs404() throws Exception {
    assertEquals(404, get("/datums/" + "00".repeat(32)).statusCode());
  }

  @Test
  void metrics() throws Exception {
    HttpResponse<String> r = get("/metrics");
    assertEquals(200, r.statusCode());
    assertTrue(r.body().contains("bean_index_matches_total 2"), r.body());
    assertTrue(r.body().contains("bean_index_tip_slot 100"));
  }

  /**
   * #32 crosscheck: every Kupo route returns a byte-identical status + body whether served by the
   * default Helidon transport or the legacy JDK transport ({@code --legacy-http}). Two servers over
   * the same fixture index are hit on a battery of representative paths and diffed.
   */
  @Test
  void respondsIdenticallyOnBothTransports() throws Exception {
    KupoHttpServer helidon = new KupoHttpServer(sampleIndex());
    KupoHttpServer legacy = new KupoHttpServer(sampleIndex());
    try {
      int hPort = helidon.start(0, null, false);
      int jPort = legacy.start(0, null, true);
      HttpClient c = HttpClient.newHttpClient();
      List<String> paths =
          List.of(
              "/health",
              "/matches?allow_full_scan=true",
              "/matches/" + CardanoAddress.toBech32(addrA),
              "/matches/" + HEX.formatHex(bean.policyId()) + "." + HEX.formatHex(bean.assetName()),
              "/matches", // 400 wildcard-without-opt-in
              "/datums/" + HEX.formatHex(Blake2b.hash256(witnessDatum)),
              "/datums/" + "00".repeat(32), // 404
              "/scripts/" + HEX.formatHex(script.scriptHash()),
              "/metadata/100",
              "/checkpoints",
              "/patterns",
              "/metrics",
              "/unknown"); // 404
      for (String path : paths) {
        HttpResponse<String> h = sendGet(c, hPort, path);
        HttpResponse<String> j = sendGet(c, jPort, path);
        assertEquals(j.statusCode(), h.statusCode(), "status mismatch for " + path);
        assertEquals(j.body(), h.body(), "body mismatch for " + path);
        assertEquals(
            j.headers().firstValue("content-type").orElse(""),
            h.headers().firstValue("content-type").orElse(""),
            "content-type mismatch for " + path);
      }
    } finally {
      helidon.close();
      legacy.close();
    }
  }

  private static HttpResponse<String> sendGet(HttpClient c, int port, String path) throws Exception {
    return c.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }
}
