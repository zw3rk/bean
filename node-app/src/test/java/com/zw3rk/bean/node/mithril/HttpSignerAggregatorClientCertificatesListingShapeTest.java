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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.diagnostics.mithril.MithrilCertificate;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link HttpSignerAggregatorClient#certificates()} and {@link
 * HttpSignerAggregatorClient#latestCertificateMessage} against the REAL {@code GET /certificates}
 * listing shape (round-2 architect decision item 6, {@code
 * lode/plan/2026-10-04-mithril-full-signer-implementation.md} §8: "{@code GET /certificates}
 * returns only the 20 newest and its items lack {@code multi_signature}: parse the listing shape
 * correctly"). {@link HttpSignerAggregatorClientNewMethodsTest} (pre-existing, not edited by this
 * workstream) exercises the same methods against a fixture that — unlike the real aggregator —
 * includes {@code multi_signature} on every item, so it cannot catch this gap; this file's fixture
 * is verbatim one real mainnet listing entry MINUS exactly the field the real {@code /certificates}
 * route never sends (verified against {@code data/mithril/mainnet-certificates.json}, fetched
 * 2026-10-04: every real item has NO {@code multi_signature} key at all). Before the fix in {@code
 * HttpSignerAggregatorClient#withoutMissingMultiSignature}, {@code MithrilCertificate.fromJson}'s
 * {@code multi_signature} string requirement threw for every such item and {@link
 * HttpSignerAggregatorClient#certificates()}'s catch-and-skip silently discarded ALL of them — this
 * was found live by MW1's shadow-comparator work (branch {@code mithril/mw1-shadow-ledger}).
 */
final class HttpSignerAggregatorClientCertificatesListingShapeTest {

  // Verbatim one real mainnet /certificates listing item (data/mithril/mainnet-certificates.json,
  // item 0, fetched 2026-10-04) — EVERY field value byte-for-byte as the aggregator sent it,
  // including the full-length aggregate_verification_key / next_aggregate_verification_key hex
  // (REVIEW round-2 Low: a prior round of this fixture shortened those two to placeholder "7b7d";
  // the key SET was already real — no multi_signature, no genesis_signature). None of this test's
  // assertions depend on the AVK hex's content, only on the field being present and on
  // multiSignatureHex() coming back as the documented "" sentinel.
  private static final String REAL_LISTING_ITEM_SHAPE =
      """
      {
        "hash": "1e3042d48b756b99db244cea3510884bacf60a45746a347a240fc84c2593394e",
        "previous_hash": "5baac7b9fdbf1908bfbaef70b02526ffb79cd53eea02029e1d9d1006ab00c029",
        "epoch": 659,
        "signed_entity_type": {"CardanoTransactions": [659, 14022599]},
        "metadata": {
          "network": "mainnet",
          "version": "0.1.0",
          "parameters": {"k": 1944, "m": 16948, "phi_f": 0.2},
          "initiated_at": "2026-10-04T00:30:00.311753380Z",
          "sealed_at": "2026-10-04T00:30:53.872525573Z",
          "total_signers": 133
        },
        "protocol_message": {
          "message_parts": {
            "cardano_transactions_merkle_root": "7ce8997a64764d88627ec37bedc94e7ee6d9dfdc34ff659bacb72cbe3e63cd77",
            "next_aggregate_verification_key": "7b226d745f636f6d6d69746d656e74223a7b22726f6f74223a5b32342c3230352c3232382c3232322c39302c36382c3230312c3235352c39392c3137312c31332c3130322c33332c3230362c3132382c3138322c34332c38332c3137352c3230332c352c3137322c36352c3136312c3230312c36302c33302c36362c3230322c3233332c34352c3230395d2c226e725f6c6561766573223a3231342c22686173686572223a6e756c6c7d2c22746f74616c5f7374616b65223a343034313735373332343333383435327d",
            "next_protocol_parameters": "cc6da4edf2228a4bb3650adb42bd598d1778e95325a1b96da173b889f086e578",
            "current_epoch": "659",
            "latest_block_number": "14022599"
          }
        },
        "signed_message": "9d055d17b084dd43b79674d71c1203e15280bf2a00939495f05143c5c9bd88f2",
        "aggregate_verification_key": "7b226d745f636f6d6d69746d656e74223a7b22726f6f74223a5b332c31382c39392c34332c3233382c39392c33312c3136302c3235332c3138392c3233332c36392c31362c3135372c32382c36342c3139302c3132392c37352c37312c3134372c3134392c33332c3231332c35372c3235332c3138382c3230342c3134352c37372c352c3139325d2c226e725f6c6561766573223a3231352c22686173686572223a6e756c6c7d2c22746f74616c5f7374616b65223a343030323230303835353935313033307d"
      }
      """;

  private HttpServer server;
  private String base;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/certificates", ex -> respond(ex, 200, "[" + REAL_LISTING_ITEM_SHAPE + "]"));
    server.start();
    base = "http://127.0.0.1:" + server.getAddress().getPort();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private static void respond(com.sun.net.httpserver.HttpExchange ex, int status, String body)
      throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().add("Content-Type", "application/json");
    ex.sendResponseHeaders(status, bytes.length);
    try (OutputStream os = ex.getResponseBody()) {
      os.write(bytes);
    }
  }

  @Test
  void certificatesParsesARealShapedItemThatHasNoMultiSignatureField() throws IOException {
    HttpSignerAggregatorClient client = new HttpSignerAggregatorClient(base);
    var certs = client.certificates();
    assertEquals(
        1,
        certs.size(),
        "a real-shaped listing item (no multi_signature) must not be silently discarded");
    MithrilCertificate cert = certs.get(0).certificate();
    assertEquals(659L, cert.epoch());
    assertEquals("1e3042d48b756b99db244cea3510884bacf60a45746a347a240fc84c2593394e", cert.hash());
    assertEquals(
        "", cert.multiSignatureHex(), "absent in the listing shape — the documented sentinel");
    assertEquals(Optional.of(new Beacon.CardanoTransactions(659, 14022599)), certs.get(0).beacon());
  }

  @Test
  void latestCertificateMessageAlsoParsesTheRealListingShape() throws IOException {
    HttpSignerAggregatorClient client = new HttpSignerAggregatorClient(base);
    Optional<com.zw3rk.bean.diagnostics.mithril.ProtocolMessage> message =
        client.latestCertificateMessage(659);
    assertTrue(message.isPresent(), "must find the epoch-659 message despite no multi_signature");
  }
}
