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
 * {@link HttpSignerAggregatorClient}'s I4 additions (interface freeze S0, plan §4 I4; {@code
 * artifacts(SignedEntityKind)} added REVIEW round-4) against a real local HTTP server — the same
 * pattern as {@link Regression_ar31_signer_client_body_cap_and_redirects}: {@code GET
 * /protocol-configuration/{epoch}}, {@code GET /certificates}, {@code GET /certificate/{hash}}
 * (incl. its 404-is-empty contract), and the four {@code GET /artifact/<entity>} listings.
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

  // The first row of each real GET /artifact/<entity> listing, verbatim (REVIEW round-4 gap fix):
  // data/mithril/mainnet-artifact_mithril-stake-distributions.json, fetched 2026-10-04, read-only.
  private static final String MSD_ARTIFACT_ROW =
      "{\"epoch\":659,\"hash\":\"98c915b6f7162425090dde11f911482c0a183f8889ccb23f943acc87187a670a\","
          + "\"certificate_hash\":\"5baac7b9fdbf1908bfbaef70b02526ffb79cd53eea02029e1d9d1006ab00c029\","
          + "\"created_at\":\"2026-10-01T21:51:54.118700439Z\"}";

  // data/mithril/mainnet-artifact_cardano-stake-distributions.json, fetched 2026-10-04, read-only.
  private static final String CSD_ARTIFACT_ROW =
      "{\"epoch\":658,\"hash\":\"0473fdf159f518b87c8b6a1ae689d9f1874afadabde460b1aa00f8b4de512222\","
          + "\"certificate_hash\":\"69a21a264c7e57bbe5324484de643e18ebbf18315cf3db555f1f06a5fd02989e\","
          + "\"created_at\":\"2026-10-01T21:53:54.088967715Z\"}";

  // data/mithril/mainnet-artifact_cardano-transactions.json, fetched 2026-10-04, read-only.
  private static final String CTX_ARTIFACT_ROW =
      "{\"merkle_root\":\"7ce8997a64764d88627ec37bedc94e7ee6d9dfdc34ff659bacb72cbe3e63cd77\","
          + "\"epoch\":659,\"block_number\":14022599,"
          + "\"hash\":\"e81265920a85b2ca309c42462f929e99021a4156452b29cc7bf731ec7f1842ba\","
          + "\"certificate_hash\":\"1e3042d48b756b99db244cea3510884bacf60a45746a347a240fc84c2593394e\","
          + "\"created_at\":\"2026-10-04T00:31:12.458996512Z\"}";

  // data/mithril/mainnet-artifact_cardano-database.json, fetched 2026-10-04, read-only.
  private static final String CDB_ARTIFACT_ROW =
      "{\"hash\":\"62b3a4d81aa388b2f914fbfed87bb9c3513b7d2cef16ca00ca33407f5faa7784\","
          + "\"merkle_root\":\"3a6aa012c3a5cef82477cd3c2de648e003ad057018887d50dbc32d9c88b5518b\","
          + "\"beacon\":{\"epoch\":659,\"immutable_file_number\":9233},"
          + "\"certificate_hash\":\"7cc59a24437510d3ba32ec00826004053a99ee1611072a649d42e48a429422de\","
          + "\"total_db_size_uncompressed\":235360448227,\"cardano_node_version\":\"11.1.2\","
          + "\"created_at\":\"2026-10-03T21:58:49.455130264Z\"}";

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
    server.createContext(
        "/artifact/mithril-stake-distributions",
        ex -> respond(ex, 200, "[" + MSD_ARTIFACT_ROW + "]"));
    server.createContext(
        "/artifact/cardano-stake-distributions",
        ex -> respond(ex, 200, "[" + CSD_ARTIFACT_ROW + "]"));
    server.createContext(
        "/artifact/cardano-transactions", ex -> respond(ex, 200, "[" + CTX_ARTIFACT_ROW + "]"));
    server.createContext(
        "/artifact/cardano-database", ex -> respond(ex, 200, "[" + CDB_ARTIFACT_ROW + "]"));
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

  @Test
  void certificateRejectsAHashThatWouldBreakOutOfTheUrlPathSegment() {
    // REVIEW round-4: a hash containing '/', '?', '#' or whitespace must never reach URI.create
    // unvalidated — it either throws an unchecked IllegalArgumentException from URI.create itself
    // (not this method's documented IOException/Optional.empty() contract) or silently re-routes
    // the request (an embedded '/' adds a path segment; '?'/'#' start a query/fragment instead of
    // naming a certificate). lastPath must stay unset: the request must never even be sent.
    HttpSignerAggregatorClient client = new HttpSignerAggregatorClient(base);
    assertThrowsIAE(() -> client.certificate("../admin"));
    assertThrowsIAE(() -> client.certificate("abc?x=1"));
    assertThrowsIAE(() -> client.certificate("abc#frag"));
    assertThrowsIAE(() -> client.certificate("has space"));
    assertThrowsIAE(() -> client.certificate(""));
    org.junit.jupiter.api.Assertions.assertNull(lastPath.get());
  }

  private static void assertThrowsIAE(org.junit.jupiter.api.function.Executable call) {
    org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, call);
  }

  @Test
  void artifactsFetchesMithrilStakeDistributionsWithTheirBareEpochBeacon() throws IOException {
    // REVIEW round-4 gap fix: MSD never appears in GET /certificates (SignerAggregatorClient
    // #certificates Javadoc), so this listing is the only path to one of its certificate hashes.
    HttpSignerAggregatorClient client = new HttpSignerAggregatorClient(base);
    var rows = client.artifacts(SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION);
    assertEquals(1, rows.size());
    assertEquals(new Beacon.MithrilStakeDistribution(659), rows.get(0).beacon());
    assertEquals(
        "5baac7b9fdbf1908bfbaef70b02526ffb79cd53eea02029e1d9d1006ab00c029",
        rows.get(0).certificateHash());
  }

  @Test
  void artifactsFetchesCardanoStakeDistributionsWithTheirBareEpochBeacon() throws IOException {
    HttpSignerAggregatorClient client = new HttpSignerAggregatorClient(base);
    var rows = client.artifacts(SignedEntityKind.CARDANO_STAKE_DISTRIBUTION);
    assertEquals(1, rows.size());
    assertEquals(new Beacon.CardanoStakeDistribution(658), rows.get(0).beacon());
    assertEquals(
        "69a21a264c7e57bbe5324484de643e18ebbf18315cf3db555f1f06a5fd02989e",
        rows.get(0).certificateHash());
  }

  @Test
  void artifactsFetchesCardanoTransactionsWithTheirEpochAndBlockNumberBeacon() throws IOException {
    HttpSignerAggregatorClient client = new HttpSignerAggregatorClient(base);
    var rows = client.artifacts(SignedEntityKind.CARDANO_TRANSACTIONS);
    assertEquals(1, rows.size());
    assertEquals(new Beacon.CardanoTransactions(659, 14022599), rows.get(0).beacon());
    assertEquals(
        "1e3042d48b756b99db244cea3510884bacf60a45746a347a240fc84c2593394e",
        rows.get(0).certificateHash());
  }

  @Test
  void artifactsFetchesCardanoDatabaseWithItsNestedBeaconObject() throws IOException {
    HttpSignerAggregatorClient client = new HttpSignerAggregatorClient(base);
    var rows = client.artifacts(SignedEntityKind.CARDANO_DATABASE);
    assertEquals(1, rows.size());
    assertEquals(new Beacon.CardanoDatabase(659, 9233), rows.get(0).beacon());
    assertEquals(
        "7cc59a24437510d3ba32ec00826004053a99ee1611072a649d42e48a429422de",
        rows.get(0).certificateHash());
  }

  @Test
  void artifactsSkipsARowItCannotParseRatherThanFailingTheWholeListing() throws IOException {
    // Same leniency as certificates() (HttpSignerAggregatorClient#certificates): one malformed row
    // (here, missing certificate_hash) must not sink the rows around it. Replace start()'s context
    // (HttpServer#createContext refuses a second registration on the same path).
    server.removeContext("/artifact/cardano-transactions");
    server.createContext(
        "/artifact/cardano-transactions",
        ex -> respond(ex, 200, "[{\"epoch\":1,\"block_number\":2}," + CTX_ARTIFACT_ROW + "]"));
    HttpSignerAggregatorClient client = new HttpSignerAggregatorClient(base);
    var rows = client.artifacts(SignedEntityKind.CARDANO_TRANSACTIONS);
    assertEquals(1, rows.size());
    assertEquals(new Beacon.CardanoTransactions(659, 14022599), rows.get(0).beacon());
  }

  // AD58 (-): a valid-JSON non-list /certificates body is a malformed answer on both readers.
  @Test
  void ad58NonListCertificatesBodyIsMalformedNotEmpty() {
    server.removeContext("/certificates");
    server.createContext("/certificates", ex -> respond(ex, 200, "{}"));
    HttpSignerAggregatorClient client = new HttpSignerAggregatorClient(base);
    org.junit.jupiter.api.Assertions.assertThrows(IOException.class, client::certificates);
    org.junit.jupiter.api.Assertions.assertThrows(
        IOException.class, () -> client.latestCertificateMessage(659));
  }

  // AD58 (+) an empty list is still "no certificates".
  @Test
  void ad58EmptyListIsStillEmpty() throws IOException {
    server.removeContext("/certificates");
    server.createContext("/certificates", ex -> respond(ex, 200, "[]"));
    HttpSignerAggregatorClient client = new HttpSignerAggregatorClient(base);
    assertEquals(0, client.certificates().size());
    assertEquals(Optional.empty(), client.latestCertificateMessage(659));
  }

  // AD59: a hash with a '%' (malformed escape) is refused up front like the other unsafe
  // characters, never reaching URI.create; a hex hash still works (+).
  @Test
  void ad59PercentInAHashIsRefusedBeforeUriCreate() throws IOException {
    HttpSignerAggregatorClient client = new HttpSignerAggregatorClient(base);
    assertThrowsIAE(() -> client.certificate("%zz"));
    assertThrowsIAE(() -> client.certificate("abc%2e%2e"));
    org.junit.jupiter.api.Assertions.assertNull(lastPath.get());
    assertEquals(
        true,
        client
            .certificate("69a21a264c7e57bbe5324484de643e18ebbf18315cf3db555f1f06a5fd02989e")
            .isPresent());
  }
}
