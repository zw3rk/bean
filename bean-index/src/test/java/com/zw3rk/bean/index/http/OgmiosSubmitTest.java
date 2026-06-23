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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.node.ConwayGenTx;
import com.zw3rk.bean.index.node.TxSubmitter;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.HardForkApplyTxErrCodec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HexFormat;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Ogmios {@code submitTransaction} proxies to a wired {@link TxSubmitter} — accept + reject (rules
 * 4/8).
 */
final class OgmiosSubmitTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] minimalTx() {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(new byte[] {(byte) 0xA0})
        .writeEncoded(new byte[] {(byte) 0xA0})
        .writeEncoded(new byte[] {(byte) 0xF5})
        .writeEncoded(new byte[] {(byte) 0xF6})
        .toByteArray();
  }

  private static String post(String base, String body) throws Exception {
    return HttpClient.newHttpClient()
        .send(
            HttpRequest.newBuilder(URI.create(base))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString())
        .body();
  }

  @Test
  void acceptedSubmissionReturnsTxId() throws Exception {
    byte[] tx = minimalTx();
    AtomicReference<byte[]> seen = new AtomicReference<>();
    TxSubmitter accept =
        genTx -> {
          seen.set(genTx);
          return Optional.empty();
        };
    try (OgmiosServer server = new OgmiosServer(new InMemoryIndex(), null, accept)) {
      String base = "http://127.0.0.1:" + server.start(0);
      String body =
          "{\"jsonrpc\":\"2.0\",\"method\":\"submitTransaction\",\"params\":{\"transaction\":{\"cbor\":\""
              + HEX.formatHex(tx)
              + "\"}},\"id\":7}";
      String r = post(base, body);
      assertTrue(r.contains(HEX.formatHex(ConwayGenTx.txId(tx))), "returns the txid: " + r);
      assertTrue(r.contains("\"id\":7"));
      assertArrayEquals(ConwayGenTx.wrap(tx), seen.get(), "submits the era-wrapped GenTx");
    }
  }

  @Test
  void rejectedSubmissionUnclassified_carriesRawReasonInData() throws Exception {
    // An opaque rejection bean's codec can't decode → the fallback: a server-error code (NOT 3122,
    // which specifically means fee-too-small) with the raw reason in `data.reportedRejection`.
    byte[] reason = {0x01, 0x02, 0x03};
    TxSubmitter reject = genTx -> Optional.of(reason);
    try (OgmiosServer server = new OgmiosServer(new InMemoryIndex(), null, reject)) {
      String base = "http://127.0.0.1:" + server.start(0);
      String body =
          "{\"jsonrpc\":\"2.0\",\"method\":\"submitTransaction\",\"params\":{\"transaction\":{\"cbor\":\""
              + HEX.formatHex(minimalTx())
              + "\"}},\"id\":8}";
      String r = post(base, body);
      assertTrue(r.contains("-32000"), "fallback server-error code, not a fake 3122: " + r);
      assertFalse(
          r.contains("3122"), "must NOT mislabel an unclassified rejection as fee-too-small");
      assertTrue(r.contains(HEX.formatHex(reason)), "raw reason preserved in data");
    }
  }

  @Test
  void rejectedFeeTooSmall_mapsToTypedOgmios3122() throws Exception {
    byte[] reason =
        HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.FeeTooSmall(200_000L, 150_000L));
    TxSubmitter reject = genTx -> Optional.of(reason);
    try (OgmiosServer server = new OgmiosServer(new InMemoryIndex(), null, reject)) {
      String base = "http://127.0.0.1:" + server.start(0);
      String body =
          "{\"jsonrpc\":\"2.0\",\"method\":\"submitTransaction\",\"params\":{\"transaction\":{\"cbor\":\""
              + HEX.formatHex(minimalTx())
              + "\"}},\"id\":8}";
      String r = post(base, body);
      assertTrue(r.contains("3122"), "FeeTooSmall → typed 3122: " + r);
      assertTrue(
          r.contains("minimumRequiredFee") && r.contains("200000"), "carries typed data: " + r);
    }
  }

  @Test
  void submitWithoutSubmitterIsMethodNotFound() throws Exception {
    try (OgmiosServer server = new OgmiosServer(new InMemoryIndex())) {
      String base = "http://127.0.0.1:" + server.start(0);
      String body =
          "{\"jsonrpc\":\"2.0\",\"method\":\"submitTransaction\",\"params\":{\"transaction\":{\"cbor\":\"a0\"}},\"id\":9}";
      assertTrue(post(base, body).contains("-32601"), "no submitter → method not found");
    }
  }
}
