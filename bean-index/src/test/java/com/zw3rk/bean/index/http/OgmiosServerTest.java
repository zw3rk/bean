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
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Ogmios JSON-RPC bridge over HTTP POST — tip / utxo / method-not-found (rules 4/8). */
final class OgmiosServerTest {

  private final byte[] addrA = Fixtures.baseAddress(0x01, 0x02);
  private OgmiosServer server;
  private HttpClient client;
  private String base;

  @BeforeEach
  void setUp() throws Exception {
    server = new OgmiosServer(sampleIndex());
    base = "http://127.0.0.1:" + server.start(0);
    client = HttpClient.newHttpClient();
  }

  /** The shared fixture index: one block with a single ada output to {@code addrA}. */
  private InMemoryIndex sampleIndex() {
    InMemoryIndex index = new InMemoryIndex();
    index.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(0x10, List.of(), List.of(Fixtures.adaOut(addrA, 1_000_000L)))))));
    return index;
  }

  @AfterEach
  void tearDown() {
    server.close();
  }

  private String post(String body) throws Exception {
    return postAt(base, body);
  }

  private String postAt(String endpoint, String body) throws Exception {
    return client
        .send(
            HttpRequest.newBuilder(URI.create(endpoint))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString())
        .body();
  }

  @Test
  void queryNetworkTip() throws Exception {
    String r = post("{\"jsonrpc\":\"2.0\",\"method\":\"queryNetwork/tip\",\"id\":1}");
    assertTrue(r.contains("\"slot\":100"), r);
    assertTrue(r.contains("\"id\":1"), "echoes the request id");
  }

  @Test
  void queryLedgerStateUtxoByAddress() throws Exception {
    String body =
        "{\"jsonrpc\":\"2.0\",\"method\":\"queryLedgerState/utxo\",\"params\":{\"addresses\":[\""
            + CardanoAddress.toBech32(addrA)
            + "\"]},\"id\":2}";
    String r = post(body);
    assertTrue(r.contains("\"lovelace\":1000000"), r);
    assertTrue(r.contains(CardanoAddress.toBech32(addrA)));
  }

  @Test
  void unknownMethodReturnsJsonRpcError() throws Exception {
    String r =
        post(
            "{\"jsonrpc\":\"2.0\",\"method\":\"queryLedgerState/rewardAccountSummaries\",\"id\":3}");
    assertTrue(r.contains("-32601"), r);
    assertTrue(r.contains("\"error\""));
  }

  @Test
  void governanceProjectionReturnsWarmingErrorWhenBundleIsNotReady() throws Exception {
    InMemoryIndex index = new InMemoryIndex();
    index.apply(new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of()));
    try (OgmiosServer s = new OgmiosServer(index, new LedgerProjection(), null, null, false)) {
      String endpoint = "http://127.0.0.1:" + s.start(0);
      String r =
          postAt(
              endpoint,
              "{\"jsonrpc\":\"2.0\",\"method\":\"queryLedgerState/governanceProposals\",\"id\":4}");
      assertTrue(r.contains("-32000"), r);
      assertTrue(r.contains("ledger projection is warming"), r);
    }
  }

  @Test
  void getHealthReturnsHealthJson_notAParseError() throws Exception {
    // H9: GET /health is a real health document, not the JSON-RPC parser's -32700.
    String r =
        client
            .send(
                HttpRequest.newBuilder(URI.create(base + "/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString())
            .body();
    assertTrue(r.contains("connectionStatus"), r);
    assertTrue(!r.contains("parse error"), "must not be a JSON-RPC parse error: " + r);
  }

  /**
   * #32 crosscheck: the Ogmios surface returns a byte-identical body whether served by the default
   * Helidon transport or the legacy JDK transport ({@code --legacy-http}).
   */
  @Test
  void respondsIdenticallyOnBothTransports() throws Exception {
    OgmiosServer helidon = new OgmiosServer(sampleIndex());
    OgmiosServer legacy = new OgmiosServer(sampleIndex());
    try {
      String hBase = "http://127.0.0.1:" + helidon.start(0, null, false);
      String jBase = "http://127.0.0.1:" + legacy.start(0, null, true);
      HttpClient c = HttpClient.newHttpClient();
      List<String> rpcBodies =
          List.of(
              "{\"jsonrpc\":\"2.0\",\"method\":\"queryNetwork/tip\",\"id\":1}",
              "{\"jsonrpc\":\"2.0\",\"method\":\"queryLedgerState/utxo\",\"params\":{\"addresses\":[\""
                  + CardanoAddress.toBech32(addrA)
                  + "\"]},\"id\":2}",
              "{\"jsonrpc\":\"2.0\",\"method\":\"nope/unknown\",\"id\":3}");
      for (String body : rpcBodies) {
        assertEquals(post(c, jBase, body), post(c, hBase, body), "RPC body mismatch: " + body);
      }
      assertEquals(getHealth(c, jBase), getHealth(c, hBase), "GET /health mismatch");
    } finally {
      helidon.close();
      legacy.close();
    }
  }

  private static String post(HttpClient c, String base, String body) throws Exception {
    return c.send(
            HttpRequest.newBuilder(URI.create(base))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString())
        .body();
  }

  private static String getHealth(HttpClient c, String base) throws Exception {
    return c.send(
            HttpRequest.newBuilder(URI.create(base + "/health")).GET().build(),
            HttpResponse.BodyHandlers.ofString())
        .body();
  }
}
