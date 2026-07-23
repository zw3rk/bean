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
import com.zw3rk.bean.index.cnt.AdaHandle;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Kalxas provider characterization for the Bean Index routes consumed by the Bitgongjakso wallet.
 * Fixtures are frozen at the first-release compatibility baseline {@code
 * dc1bfe7fce4d3b0f243eb7406f7234302fd83a2f}.
 */
final class WalletHttpContractTest {

  private static final String FIXTURE_ROOT = "/contracts/wallet/";
  private static final String FIXTURE_MANIFEST_SHA256 =
      "7a65e3bab08c0f15343b163673df8079e3a2ddd1ef927149196d90942dfa11b5";
  private static final List<String> CONTRACT_FILES =
      List.of(
          "contract-source.properties",
          "handle-not-found.json",
          "handle-positive.json",
          "matches-empty.json",
          "matches-positive.json");

  private final byte[] matchAddress = Fixtures.baseAddress(0x01, 0x02);
  private final byte[] spentDestination = Fixtures.baseAddress(0x03, 0x04);
  private final byte[] handleAddress = Fixtures.baseAddress(0x05, 0x06);
  private final byte[] absentAddress = Fixtures.baseAddress(0x07, 0x08);

  private KupoHttpServer kupo;
  private RichHttpServer rich;
  private String kupoBase;
  private String richBase;
  private HttpClient client;

  @BeforeEach
  void setUp() throws Exception {
    InMemoryIndex index = contractIndex();
    kupo = new KupoHttpServer(index);
    rich = new RichHttpServer(index);
    kupoBase = "http://127.0.0.1:" + kupo.start(0);
    richBase = "http://127.0.0.1:" + rich.start(0);
    client = HttpClient.newHttpClient();
  }

  @AfterEach
  void tearDown() {
    if (kupo != null) {
      kupo.close();
    }
    if (rich != null) {
      rich.close();
    }
  }

  @Test
  @DisplayName("provider compatibility: GET /matches/{address} freezes status, type and JSON")
  void matchesPositiveContractIsFrozen() throws Exception {
    String address = CardanoAddress.toBech32(matchAddress);
    HttpResponse<String> response = get(kupoBase, "/matches/" + address);

    assertEquals(200, response.statusCode());
    assertEquals("application/json", response.headers().firstValue("content-type").orElseThrow());
    assertEquals(fixture("matches-positive.json").stripTrailing(), response.body());
    assertTrue(response.body().startsWith("["), "top level is a JSON array");
    assertTrue(response.body().contains("\"transaction_index\":0"));
    assertTrue(response.body().contains("\"transaction_id\":\"" + "10".repeat(32) + "\""));
    assertTrue(response.body().contains("\"output_index\":0"));
    assertTrue(response.body().contains("\"address\":\"" + address + "\""));
    assertTrue(response.body().contains("\"value\":{\"coins\":1000000,\"assets\":{}}"));
    assertTrue(
        response
            .body()
            .contains(
                "\"created_at\":{\"slot_no\":100,\"header_hash\":\"" + "a1".repeat(32) + "\"}"));
    assertTrue(response.body().contains("\"spent_at\":null"), "unspent is explicit JSON null");
    assertTrue(response.body().contains("\"slot_no\":120"), "second match has a spend object");
  }

  @Test
  @DisplayName("provider compatibility: empty address result is 200 application/json []")
  void matchesEmptyContractIsFrozen() throws Exception {
    HttpResponse<String> response =
        get(kupoBase, "/matches/" + CardanoAddress.toBech32(absentAddress));
    assertEquals(200, response.statusCode());
    assertEquals("application/json", response.headers().firstValue("content-type").orElseThrow());
    assertEquals(fixture("matches-empty.json").stripTrailing(), response.body());
  }

  @Test
  @DisplayName("provider compatibility: malformed address is a deterministic JSON 400")
  void matchesMalformedAddressContractIsFrozen() throws Exception {
    HttpResponse<String> response = get(kupoBase, "/matches/not-an-address");
    assertEquals(400, response.statusCode());
    assertEquals("application/json", response.headers().firstValue("content-type").orElseThrow());
    assertEquals("{\"error\":\"unrecognized Kupo pattern: not-an-address\"}", response.body());
  }

  @Test
  @DisplayName("provider compatibility: encoded handle freezes status, type and required strings")
  void handlePositiveAndEncodedContractIsFrozen() throws Exception {
    HttpResponse<String> response = get(richBase, "/handle/%24Cardano+Name");
    assertEquals(200, response.statusCode());
    assertEquals("application/json", response.headers().firstValue("content-type").orElseThrow());
    assertEquals(fixture("handle-positive.json").stripTrailing(), response.body());
    assertEquals(
        "{\"handle\":\"$cardano name\",\"address\":\""
            + CardanoAddress.toBech32(handleAddress)
            + "\"}",
        response.body());
  }

  @Test
  @DisplayName("provider compatibility: absent and malformed handles are JSON 404")
  void handleAbsentAndMalformedContractIsFrozen() throws Exception {
    for (String path : List.of("/handle/%24nobody", "/handle/")) {
      HttpResponse<String> response = get(richBase, path);
      assertEquals(404, response.statusCode(), path);
      assertEquals(
          "application/json", response.headers().firstValue("content-type").orElseThrow(), path);
      assertEquals(fixture("handle-not-found.json").stripTrailing(), response.body(), path);
    }

    HttpResponse<String> malformed = get(richBase, "/handle/%25");
    assertEquals(400, malformed.statusCode());
    assertEquals("application/json", malformed.headers().firstValue("content-type").orElseThrow());
    assertTrue(malformed.body().contains("\"error\":"), malformed.body());
  }

  @Test
  @DisplayName("provider compatibility: local fixture set matches the reviewed contract hash")
  void fixtureSetHasNoUnreviewedDrift() {
    String manifest = fixture("fixtures.sha256");
    assertEquals(FIXTURE_MANIFEST_SHA256, sha256(manifest.getBytes(StandardCharsets.UTF_8)));
    List<String> seen = new ArrayList<>();
    for (String line : manifest.lines().filter(s -> !s.isBlank()).toList()) {
      String[] columns = line.split("  ", 2);
      assertEquals(2, columns.length, "sha256 manifest syntax");
      assertEquals(sha256(fixtureBytes(columns[1])), columns[0], columns[1]);
      seen.add(columns[1]);
    }
    assertEquals(CONTRACT_FILES, seen, "fixture manifest has the complete sorted contract set");
  }

  private InMemoryIndex contractIndex() {
    AssetId handle =
        new AssetId(AdaHandle.mainnetPolicy(), AdaHandle.classicAssetName("cardano name"));
    InMemoryIndex index = new InMemoryIndex();
    index.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(
                        0x10,
                        List.of(),
                        List.of(
                            Fixtures.adaOut(matchAddress, 1_000_000L),
                            Fixtures.adaOut(matchAddress, 2_000_000L)))),
                Fixtures.btx(
                    Fixtures.txMint(
                        0x20,
                        List.of(),
                        List.of(
                            Fixtures.assetOut(
                                handleAddress, 3_000_000L, Fixtures.oneAsset(handle, 1))),
                        Fixtures.oneAsset(handle, 1))))));
    index.apply(
        new IngestBlock(
            Fixtures.point(120, 0xB2),
            2,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(
                        0x30,
                        List.of(Fixtures.input(0x10, 1)),
                        List.of(Fixtures.adaOut(spentDestination, 1_500_000L)))))));
    return index;
  }

  private HttpResponse<String> get(String base, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private static String fixture(String name) {
    return new String(fixtureBytes(name), StandardCharsets.UTF_8);
  }

  private static byte[] fixtureBytes(String name) {
    try (InputStream in = WalletHttpContractTest.class.getResourceAsStream(FIXTURE_ROOT + name)) {
      if (in == null) {
        throw new AssertionError("missing fixture " + FIXTURE_ROOT + name);
      }
      return in.readAllBytes();
    } catch (IOException e) {
      throw new AssertionError("cannot read fixture " + name, e);
    }
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
  }
}
