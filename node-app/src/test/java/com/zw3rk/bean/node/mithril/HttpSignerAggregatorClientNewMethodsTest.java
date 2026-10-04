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
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link HttpSignerAggregatorClient}'s three I4 additions (interface freeze S0, plan §4 I4) against
 * a real local HTTP server — the same pattern as {@link
 * Regression_ar31_signer_client_body_cap_and_redirects}: {@code GET
 * /protocol-configuration/{epoch}}, {@code GET /certificates}, and {@code GET /certificate/{hash}}
 * (incl. its 404-is-empty contract).
 */
final class HttpSignerAggregatorClientNewMethodsTest {

  // A minimal but complete real-shaped certificate (fields MithrilCertificate.fromJson requires;
  // aggregate_verification_key/multi_signature are opaque hex-of-JSON strings to this parser, so
  // shortened placeholders are faithful — only their presence as strings is checked).
  private static final String CERTIFICATE_JSON =
      """
      {
        "hash": "69a21a264c7e57bbe5324484de643e18ebbf18315cf3db555f1f06a5fd02989e",
        "previous_hash": "5baac7b9fdbf1908bfbaef70b02526ffb79cd53eea02029e1d9d1006ab00c029",
        "epoch": 659,
        "signed_entity_type": {"CardanoStakeDistribution": 658},
        "metadata": {
          "network": "mainnet",
          "version": "0.1.0",
          "parameters": {"k": 1944, "m": 16948, "phi_f": 0.2},
          "initiated_at": "2026-10-01T21:52:53.456703167Z",
          "sealed_at": "2026-10-01T21:53:53.919502963Z"
        },
        "protocol_message": {
          "message_parts": {
            "cardano_stake_distribution_epoch": "658",
            "cardano_stake_distribution_merkle_root": "64cf7a69368fd8f2a0b1327d7bfe1f7db29ebffdebc2e2387671ba0e6062835b"
          }
        },
        "signed_message": "deadbeef",
        "aggregate_verification_key": "7b22746f74616c5f7374616b65223a307d",
        "multi_signature": "7b227369676e617475726573223a5b5d7d",
        "genesis_signature": ""
      }
      """;

  private static final String PROTOCOL_CONFIGURATION_659 =
      "{\"protocol_parameters\":{\"k\":1944,\"m\":16948,\"phi_f\":0.2},"
          + "\"cardano_transactions_signing_config\":{\"security_parameter\":100,\"step\":30},"
          + "\"available_signed_entity_types\":[\"MithrilStakeDistribution\",\"CardanoStakeDistribution\","
          + "\"CardanoDatabase\",\"CardanoTransactions\"]}";

  private HttpServer server;
  private String base;
  private final AtomicReference<String> lastPath = new AtomicReference<>();

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/protocol-configuration/659", ex -> respond(ex, 200, PROTOCOL_CONFIGURATION_659));
    server.createContext(
        "/protocol-configuration/661",
        ex -> respond(ex, 404, "{\"error\":\"protocol configuration not found\"}"));
    server.createContext("/certificates", ex -> respond(ex, 200, "[" + CERTIFICATE_JSON + "]"));
    server.createContext(
        "/certificate/",
        ex -> {
          lastPath.set(ex.getRequestURI().getPath());
          if (ex.getRequestURI()
              .getPath()
              .endsWith("69a21a264c7e57bbe5324484de643e18ebbf18315cf3db555f1f06a5fd02989e")) {
            respond(ex, 200, CERTIFICATE_JSON);
          } else {
            respond(ex, 404, "{\"error\":\"not found\"}");
          }
        });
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
  void protocolConfigurationFetchesAndParsesTheRealShape() throws IOException {
    HttpSignerAggregatorClient client = new HttpSignerAggregatorClient(base);
    Optional<SignerAggregatorClient.ProtocolConfiguration> pc = client.protocolConfiguration(659);
    assertTrue(pc.isPresent());
    assertEquals(1944L, pc.get().protocolParameters().k());
    assertEquals(100L, pc.get().cardanoTransactionsSigningConfig().get().securityParameter());
  }

  @Test
  void protocolConfigurationIsEmptyOn404RatherThanThrowing() throws IOException {
    // upstream openapi.yaml @3f6cb73f declares 404 "protocol configuration not found"; the live
    // release-mainnet aggregator answers 404 for an epoch outside its history (verified 2026-10-04,
    // GET /protocol-configuration/661 and /999999, read-only). This must read as Optional.empty(),
    // not an IOException (SignerAggregatorClient#protocolConfiguration Javadoc).
    HttpSignerAggregatorClient client = new HttpSignerAggregatorClient(base);
    assertEquals(Optional.empty(), client.protocolConfiguration(661));
  }

  @Test
  void certificatesFetchesTheListWithItsBeacon() throws IOException {
    HttpSignerAggregatorClient client = new HttpSignerAggregatorClient(base);
    var certs = client.certificates();
    assertEquals(1, certs.size());
    SignerAggregatorClient.CertificateEntry entry = certs.get(0);
    MithrilCertificate cert = entry.certificate();
    assertEquals(659L, cert.epoch());
    assertEquals("69a21a264c7e57bbe5324484de643e18ebbf18315cf3db555f1f06a5fd02989e", cert.hash());
    // the certificate's signed_entity_type is {"CardanoStakeDistribution":658} (CERTIFICATE_JSON
    // above) — MithrilCertificate.fromJson drops this beacon (it only retains CardanoDatabase's),
    // so CertificateEntry must carry it alongside, recovered independently via Beacon.parse.
    assertEquals(Optional.of(new Beacon.CardanoStakeDistribution(658)), entry.beacon());
  }

  @Test
  void certificateByHashReturnsItWithItsBeaconWhenFound() throws IOException {
    HttpSignerAggregatorClient client = new HttpSignerAggregatorClient(base);
    Optional<SignerAggregatorClient.CertificateEntry> entry =
        client.certificate("69a21a264c7e57bbe5324484de643e18ebbf18315cf3db555f1f06a5fd02989e");
    assertTrue(entry.isPresent());
    assertEquals(659L, entry.get().certificate().epoch());
    assertEquals(Optional.of(new Beacon.CardanoStakeDistribution(658)), entry.get().beacon());
  }

  @Test
  void certificateByHashIsEmptyOn404RatherThanThrowing() throws IOException {
    HttpSignerAggregatorClient client = new HttpSignerAggregatorClient(base);
    assertEquals(Optional.empty(), client.certificate("unknown-hash"));
  }
}
