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
package com.zw3rk.bean.node.forkoracle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.forkoracle.ForkBranch.Role;
import com.zw3rk.bean.node.forkoracle.SentryChainClient.Transport;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/**
 * First-release repository-boundary contract for the Kalxas {@code GET /v1/chain} provider and the
 * passive Bitgongjakso consumers. The fixtures are synthetic and deterministic at the frozen
 * baseline; no test calls a live API.
 */
final class SentryChainHttpContractTest {

  private static final String ROOT = "/contracts/kalxas-chain/";
  private static final Map<String, String> FIXTURE_SHA256 =
      Map.of(
          "contract.properties", "e99903028c81fdd991b6d28e029e170ce8ac6ab91f9ed7e539b4c06b207a611d",
          "empty.json", "b2b61d89e3bbfe97d4dd64ba9044fd57b8f8911a022119f2fcc96dac22b37fe8",
          "forked.json", "00598ca773c0b229b2f1bea561a0d4bcf08be8e0511a3f23bb9196b083266b62",
          "linear.json", "fb94ad288a708dc348cba4d15811cebbe8a080f46a9a3f382562c8b50d0edf32");

  private static final class CannedTransport implements Transport {
    private final String body;
    private URI uri;
    private Map<String, String> headers;

    CannedTransport(String body) {
      this.body = body;
    }

    @Override
    public String get(URI requestedUri, Map<String, String> requestedHeaders) {
      uri = requestedUri;
      headers = requestedHeaders;
      return body;
    }
  }

  private static byte[] fixtureBytes(String name) {
    try (InputStream in = SentryChainHttpContractTest.class.getResourceAsStream(ROOT + name)) {
      if (in == null) {
        throw new IllegalStateException("missing contract fixture " + name);
      }
      return in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String fixture(String name) {
    return new String(fixtureBytes(name), StandardCharsets.UTF_8);
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
  }

  private static ChainSnapshot fetch(String json) throws SentryChainException {
    return new SentryChainClient(
            "https://sentry-api.kalxas.com", "Basic fixture", (uri, headers) -> json)
        .fetch("preview", 30);
  }

  @Test
  void fixtureHashesPinTheFirstReleaseBaseline() {
    FIXTURE_SHA256.forEach(
        (name, expectedHash) -> assertEquals(expectedHash, sha256(fixtureBytes(name)), name));
  }

  @Test
  void manifestPinsOwnersPassiveClosureAndFirstReleasePolicy() throws IOException {
    Properties contract = new Properties();
    contract.load(
        new java.io.StringReader(
            new String(fixtureBytes("contract.properties"), StandardCharsets.UTF_8)));

    assertEquals("285d236f9baac7efa1a4053c5ac3e7c54438790f", contract.getProperty("baseline_sha"));
    assertEquals("kalxas.com", contract.getProperty("provider_owner"));
    assertEquals("bitgongjakso.co.kr", contract.getProperty("consumer_owner"));
    assertEquals("GET", contract.getProperty("method"));
    assertEquals("/v1/chain", contract.getProperty("path"));
    assertEquals("NOT_APPLICABLE — first release", contract.getProperty("previous_release_cell"));

    String passive = contract.getProperty("passive_closure");
    for (String type :
        new String[] {
          "SentryChainClient",
          "ChainSnapshot",
          "ChainBlock",
          "ForkBranch",
          "ChainDag",
          "DivergenceAnalyzer",
          "NetworkForkMain",
          "SentryAdoptionOracle"
        }) {
      assertTrue(passive.contains(type), type);
    }
    assertTrue(contract.getProperty("retained_zw3rk_boundary").contains("active running-node N2N"));
    assertTrue(
        contract
            .getProperty("known_static_gap")
            .contains("annotates slot_no and block_no as number"));
  }

  @Test
  void parsesLinearWindowWithExactNamesTypesOrderingAndOptionalLabels() throws Exception {
    ChainSnapshot snapshot = fetch(fixture("linear.json"));

    assertEquals("preview", snapshot.network());
    assertEquals(2, snapshot.settleDepth());
    assertEquals(4, snapshot.blocks().size());
    assertTrue(snapshot.forks().isEmpty());
    assertEquals(100L, snapshot.blocks().get(0).blockNo());
    assertEquals(103L, snapshot.blocks().get(3).blockNo());

    ChainBlock first = snapshot.blocks().get(0);
    assertEquals(1000L, first.slot());
    assertEquals(1_700_000_000_000_000_000L, first.firstSeenNs());
    assertEquals(3, first.sensors());
    assertEquals(512L, first.bodySize());
    assertEquals("", first.ticker(), "absent optional ticker maps to the wire default");
    assertEquals("", first.poolName(), "absent optional pool_name maps to the wire default");
    assertEquals("ONE", snapshot.blocks().get(1).ticker());
    assertEquals("Pool One", snapshot.blocks().get(1).poolName());
  }

  @Test
  void parsesForkedAndEmptyWindowsAndPreservesProviderOrder() throws Exception {
    ChainSnapshot forked = fetch(fixture("forked.json"));
    assertEquals(6, forked.blocks().size());
    assertEquals(
        java.util.List.of(100L, 101L, 101L, 102L, 102L, 103L),
        forked.blocks().stream().map(ChainBlock::blockNo).toList());
    assertEquals(Role.WINNER, forked.forks().get(0).role());
    assertEquals(Role.LOSER, forked.forks().get(1).role());
    assertEquals(
        "0000000000000000000000000000000000000000000000000000000000000000",
        ChainDag.of(forked.blocks())
            .commonAncestor(
                "3333333333333333333333333333333333333333333333333333333333333333",
                "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
            .orElseThrow());

    ChainSnapshot empty = fetch(fixture("empty.json"));
    assertTrue(empty.blocks().isEmpty());
    assertTrue(empty.forks().isEmpty());
    assertTrue(ChainDag.of(empty.blocks()).bestTip().isEmpty());
  }

  @Test
  void requestUsesExactRouteClampedMinutesAndAuthorizationHeader() throws Exception {
    CannedTransport transport = new CannedTransport(fixture("empty.json"));
    SentryChainClient client =
        new SentryChainClient("https://provider.example", "Basic a2FseGFzOmJldGE=", transport);

    client.fetch("magic_164", 0);
    assertEquals(
        "https://provider.example/v1/chain?network=magic_164&minutes=1", transport.uri.toString());
    assertEquals("Basic a2FseGFzOmJldGE=", transport.headers.get("Authorization"));

    client.fetch("preview", 361);
    assertEquals(
        "https://provider.example/v1/chain?network=preview&minutes=360", transport.uri.toString());
  }

  @Test
  void unknownAdditiveFieldsAndUnknownOrMissingForkRoleAreTolerated() throws Exception {
    String additive =
        fixture("forked.json")
            .replace(
                "\"network\":\"preview\"", "\"network\":\"preview\",\"future_top\":{\"version\":2}")
            .replace("\"sensors\":3", "\"future_block\":[true,false],\"sensors\":3")
            .replace("\"role\":\"winner\"", "\"role\":\"future-role\"")
            .replace(",\"role\":\"loser\"", "");

    ChainSnapshot snapshot = fetch(additive);
    assertEquals(Role.UNDECIDED, snapshot.forks().get(0).role());
    assertEquals(Role.UNDECIDED, snapshot.forks().get(1).role());
  }

  @Test
  void missingOrWrongTypedRequiredFieldsAndNumericInsteadOfStringIntegersFailClosed() {
    String linear = fixture("linear.json");
    for (String malformed :
        new String[] {
          linear.replace("\"network\":\"preview\",", ""),
          linear.replace("\"settle_depth\":2", "\"settle_depth\":\"2\""),
          linear.replace("\"blocks\":[", "\"blocks\":null,\"ignored\":["),
          linear.replace("\"forks\":[]", "\"forks\":{}"),
          linear.replace("\"slot_no\":\"1000\"", "\"slot_no\":1000"),
          linear.replace("\"block_no\":\"100\"", "\"block_no\":100"),
          linear.replace(
              "\"first_seen_ns\":\"1700000000000000000\"", "\"first_seen_ns\":1700000000"),
          linear.replace("\"sensors\":3", "\"sensors\":\"3\""),
          linear.replace("\"body_size\":512", "\"body_size\":\"512\"")
        }) {
      assertThrows(SentryChainException.class, () -> fetch(malformed));
    }
  }

  @Test
  void malformedDuplicateKeyOversizedAndDeepJsonFailClosed() {
    String linear = fixture("linear.json");
    String duplicateTopLevel =
        linear.replace(
            "\"network\":\"preview\"", "\"network\":\"preview\",\"network\":\"mainnet\"");
    String oversized =
        "{\"network\":\"preview\",\"settle_depth\":1,\"blocks\":[],\"forks\":[],\"x\":\""
            + "x".repeat(10_000_001)
            + "\"}";
    String deep =
        "{\"network\":\"preview\",\"settle_depth\":1,\"blocks\":[],\"forks\":[],\"x\":"
            + "[".repeat(65)
            + "0"
            + "]".repeat(65)
            + "}";

    for (String malformed : new String[] {"{", duplicateTopLevel, oversized, deep}) {
      assertThrows(SentryChainException.class, () -> fetch(malformed));
    }
  }

  @Test
  void duplicateBlocksArePreservedAndConflictingHashUsesLastOccurrenceInDag() throws Exception {
    String hash = "a".repeat(64);
    String first = blockJson(hash, "f".repeat(64), "10", "1", "1", 100);
    String conflicting = blockJson(hash, "e".repeat(64), "20", "9", "2", 200);
    ChainSnapshot snapshot =
        fetch(
            "{\"network\":\"preview\",\"settle_depth\":1,\"blocks\":["
                + first
                + ","
                + conflicting
                + "],\"forks\":[]}");

    assertEquals(2, snapshot.blocks().size(), "wire order and duplicates are preserved");
    ChainBlock selected = ChainDag.of(snapshot.blocks()).block(hash).orElseThrow();
    assertEquals(9L, selected.blockNo(), "ChainDag indexes conflicting duplicate hashes last-wins");
    assertEquals(20L, selected.slot());
  }

  @Test
  void non200TimeoutAndOtherTransportFailuresMapToSentryChainException() {
    for (String reason : new String[] {"HTTP 401", "HTTP 503", "request timed out"}) {
      SentryChainClient client =
          new SentryChainClient(
              "https://provider.example",
              "Basic fixture",
              (uri, headers) -> {
                throw new IOException(reason);
              });
      SentryChainException failure =
          assertThrows(SentryChainException.class, () -> client.fetch("preview", 30));
      assertTrue(failure.getCause() instanceof IOException);
      assertFalse(failure.getMessage().isBlank());
    }
  }

  private static String blockJson(
      String hash,
      String prevHash,
      String slot,
      String blockNo,
      String firstSeenNs,
      long bodySize) {
    return "{\"block_hash\":\""
        + hash
        + "\",\"prev_hash\":\""
        + prevHash
        + "\",\"slot_no\":\""
        + slot
        + "\",\"block_no\":\""
        + blockNo
        + "\",\"pool_id\":\"pool\",\"first_seen_ns\":\""
        + firstSeenNs
        + "\",\"sensors\":1,\"body_size\":"
        + bodySize
        + "}";
  }
}
