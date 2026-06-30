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
package com.zw3rk.bean.index.utxorpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IngestBlock;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** UtxoRPC Connect-protocol (JSON over HTTP POST) transport e2e (ADR-0011; rules 4/8). */
final class UtxoRpcServerTest {

  private static final Base64.Encoder B64 = Base64.getEncoder();
  private final byte[] addrA = Fixtures.baseAddress(0x01, 0x02);
  private UtxoRpcServer server;
  private HttpClient client;
  private String base;

  @BeforeEach
  void setUp() throws Exception {
    server = new UtxoRpcServer(sampleIndex());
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

  private HttpResponse<String> post(String path, String body) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create(base + path))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void readTip() throws Exception {
    HttpResponse<String> r = post("/utxorpc.v1alpha.sync.SyncService/ReadTip", "{}");
    assertEquals(200, r.statusCode());
    assertTrue(r.body().contains("\"slot\":100"), r.body());
  }

  @Test
  void readUtxos() throws Exception {
    String body =
        "{\"keys\":[{\"hash\":\"" + B64.encodeToString(Fixtures.txId(0x10)) + "\",\"index\":0}]}";
    String r = post("/utxorpc.v1alpha.query.QueryService/ReadUtxos", body).body();
    assertTrue(r.contains("\"coin\":\"1000000\""), r);
    assertTrue(r.contains(B64.encodeToString(addrA)));
  }

  @Test
  void searchUtxosByAddress() throws Exception {
    String body = "{\"predicate\":{\"address\":\"" + B64.encodeToString(addrA) + "\"}}";
    String r = post("/utxorpc.v1alpha.query.QueryService/SearchUtxos", body).body();
    assertTrue(r.contains("\"coin\":\"1000000\""), r);
  }

  @Test
  void searchUtxosRejectsWildcardUnlessExplicitlyAllowed() throws Exception {
    HttpResponse<String> rejected =
        post("/utxorpc.v1alpha.query.QueryService/SearchUtxos", "{\"predicate\":{}}");
    assertEquals(400, rejected.statusCode());
    assertTrue(rejected.body().contains("allowFullScan=true"), rejected.body());

    HttpResponse<String> allowed =
        post(
            "/utxorpc.v1alpha.query.QueryService/SearchUtxos",
            "{\"predicate\":{},\"allowFullScan\":true}");
    assertEquals(200, allowed.statusCode());
    assertTrue(allowed.body().contains("\"coin\":\"1000000\""), allowed.body());
  }

  @Test
  void unknownRpcIs404() throws Exception {
    assertEquals(404, post("/utxorpc.v1alpha.query.QueryService/Nope", "{}").statusCode());
  }

  /**
   * #32 crosscheck: the UtxoRPC JSON surface returns a byte-identical status + body whether served by
   * the default Helidon transport or the legacy JDK transport ({@code --legacy-http}). (The binary
   * application/proto path is cross-checked in {@code UtxoRpcBinaryTest}.)
   */
  @Test
  void respondsIdenticallyOnBothTransports() throws Exception {
    UtxoRpcServer helidon = new UtxoRpcServer(sampleIndex());
    UtxoRpcServer legacy = new UtxoRpcServer(sampleIndex());
    try {
      String hBase = "http://127.0.0.1:" + helidon.start(0, null, false);
      String jBase = "http://127.0.0.1:" + legacy.start(0, null, true);
      HttpClient c = HttpClient.newHttpClient();
      record Call(String path, String body) {}
      List<Call> calls =
          List.of(
              new Call("/utxorpc.v1alpha.sync.SyncService/ReadTip", "{}"),
              new Call(
                  "/utxorpc.v1alpha.query.QueryService/ReadUtxos",
                  "{\"keys\":[{\"hash\":\""
                      + B64.encodeToString(Fixtures.txId(0x10))
                      + "\",\"index\":0}]}"),
              new Call(
                  "/utxorpc.v1alpha.query.QueryService/SearchUtxos",
                  "{\"predicate\":{\"address\":\"" + B64.encodeToString(addrA) + "\"}}"),
              new Call("/utxorpc.v1alpha.query.QueryService/SearchUtxos", "{\"predicate\":{}}"), // 400
              new Call("/utxorpc.v1alpha.query.QueryService/Nope", "{}")); // 404
      for (Call call : calls) {
        HttpResponse<String> h = postTo(c, hBase, call.path(), call.body());
        HttpResponse<String> j = postTo(c, jBase, call.path(), call.body());
        assertEquals(j.statusCode(), h.statusCode(), "status mismatch for " + call.path());
        assertEquals(j.body(), h.body(), "body mismatch for " + call.path());
      }
    } finally {
      helidon.close();
      legacy.close();
    }
  }

  private static HttpResponse<String> postTo(HttpClient c, String base, String path, String body)
      throws Exception {
    return c.send(
        HttpRequest.newBuilder(URI.create(base + path))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }
}
