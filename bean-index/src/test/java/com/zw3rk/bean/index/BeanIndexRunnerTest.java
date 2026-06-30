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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.node.ConwayGenTx;
import com.zw3rk.bean.index.node.TxSubmitter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * The runner glue wires all surfaces + the submitter (ADR-0011 — turn-key live runner) (rules 4/8).
 */
final class BeanIndexRunnerTest {

  private final byte[] addrA = Fixtures.baseAddress(0x01, 0x02);

  private InMemoryIndex index() {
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

  private static String get(String url) throws Exception {
    return HttpClient.newHttpClient()
        .send(
            HttpRequest.newBuilder(URI.create(url)).GET().build(),
            HttpResponse.BodyHandlers.ofString())
        .body();
  }

  private static String post(String url, String body) throws Exception {
    return HttpClient.newHttpClient()
        .send(
            HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString())
        .body();
  }

  @Test
  void wiresAllSurfacesAndTheSubmitter() throws Exception {
    AtomicReference<byte[]> submitted = new AtomicReference<>();
    TxSubmitter submitter =
        genTx -> {
          submitted.set(genTx);
          return Optional.empty(); // accept
        };

    try (BeanIndexMain.Servers servers =
        BeanIndexMain.Servers.start(
            index(), null, submitter, new BeanIndexMain.Ports(0, 0, 0, 0, 0))) {
      // Kupo /matches serves the ingested output.
      String kupo = get("http://127.0.0.1:" + servers.kupoPort() + "/matches?allow_full_scan=true");
      assertTrue(kupo.contains("transaction_id"), kupo);

      // Ogmios tip.
      String tip =
          post(
              "http://127.0.0.1:" + servers.ogmiosPort() + "/",
              "{\"jsonrpc\":\"2.0\",\"method\":\"queryNetwork/tip\",\"id\":1}");
      assertTrue(tip.contains("\"slot\":100"), tip);

      // submitTransaction is wired to the injected submitter (returns the txid on accept).
      byte[] tx =
          new com.zw3rk.bean.cbor.CborWriter()
              .writeArrayHeader(4)
              .writeEncoded(new byte[] {(byte) 0xA0})
              .writeEncoded(new byte[] {(byte) 0xA0})
              .writeEncoded(new byte[] {(byte) 0xF5})
              .writeEncoded(new byte[] {(byte) 0xF6})
              .toByteArray();
      String submit =
          post(
              "http://127.0.0.1:" + servers.ogmiosPort() + "/",
              "{\"jsonrpc\":\"2.0\",\"method\":\"submitTransaction\",\"params\":{\"transaction\":{\"cbor\":\""
                  + java.util.HexFormat.of().formatHex(tx)
                  + "\"}},\"id\":2}");
      assertTrue(submit.contains(java.util.HexFormat.of().formatHex(ConwayGenTx.txId(tx))), submit);
      assertArrayEquals(
          ConwayGenTx.wrap(tx), submitted.get(), "the era-wrapped GenTx reached the submitter");
    }
  }
}
