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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.InMemoryBlockStore;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** cardanoscan-compat HTTP surface e2e — block + transaction over a real Preview Conway block. */
final class CardanoscanHttpServerTest {

  private static final HexFormat HEX = HexFormat.of();

  private byte[] fixture;
  private BlockHeader header;
  private byte[] blockHash;
  private long blockNo;
  private String firstTxIdHex;
  private int txCount;
  private InMemoryIndex index;
  private InMemoryBlockStore blocks;
  private final HttpClient client = HttpClient.newHttpClient();

  /**
   * A real Preview Conway block *with* transactions (shared fixture; resolved by relative path).
   */
  private static Path txBlockFixture() {
    Path root = Path.of("node-app/src/test/resources/block/preview-conway-block-txs.cbor");
    if (Files.isRegularFile(root)) {
      return root;
    }
    Path module = Path.of("../node-app/src/test/resources/block/preview-conway-block-txs.cbor");
    if (Files.isRegularFile(module)) {
      return module;
    }
    throw new IllegalStateException("missing preview-conway-block-txs.cbor fixture");
  }

  @BeforeEach
  void setUp() throws Exception {
    fixture = Files.readAllBytes(txBlockFixture());
    BlockView view = BlockView.decode(fixture);
    header = view.header();
    blockHash = view.headerHash();
    blockNo = header.blockNo();
    ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments());
    txCount = body.transactions().size();
    firstTxIdHex = HEX.formatHex(body.transactions().get(0).tx().txId());

    index = new InMemoryIndex();
    index.apply(
        new IngestBlock(new IndexPoint(header.slot(), blockHash), blockNo, body.transactions()));
    blocks = new InMemoryBlockStore(4);
    blocks.put(blockNo, blockHash, fixture);
  }

  private HttpResponse<String> get(String base, String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void healthAndStubRegistry() throws Exception {
    try (CardanoscanHttpServer s = new CardanoscanHttpServer(index, blocks)) {
      String base = "http://127.0.0.1:" + s.start(0);
      assertTrue(get(base, "/api/v1/health").body().contains("\"status\":\"ok\""));
      String stubs = get(base, "/api/v1/_meta/stubs").body();
      // block.vrfVKey / opcert crypto are SERVED now (task #36) — no longer in the registry.
      assertTrue(stubs.contains("block.timestamp"), stubs);
      assertTrue(stubs.contains("network.reserves"), stubs);
    }
  }

  @Test
  void blockByHeightAndHashDecodeRealFixture() throws Exception {
    try (CardanoscanHttpServer s = new CardanoscanHttpServer(index, blocks)) {
      String base = "http://127.0.0.1:" + s.start(0);
      String byHeight = get(base, "/block/" + blockNo).body();
      assertTrue(byHeight.contains("\"hash\":\"" + HEX.formatHex(blockHash) + "\""), byHeight);
      assertTrue(byHeight.contains("\"blockHeight\":" + blockNo), byHeight);
      assertTrue(byHeight.contains("\"txCount\":" + txCount), byHeight);
      assertTrue(byHeight.contains("\"slotLeader\":\"pool1"), byHeight);
      // Deep Praos header crypto is now decoded from the real header (task #36) — served, not null.
      assertFalse(byHeight.contains("\"vrfVKey\":null"), byHeight);
      assertTrue(byHeight.contains("\"vrfVKey\":\""), byHeight); // real 32-byte hex
      assertFalse(byHeight.contains("\"kesPeriod\":null"), byHeight);
      assertTrue(byHeight.contains("\"leaderVrf\":{\"natural\":"), byHeight);
      assertTrue(byHeight.contains("\"nonceVrf\":{\"natural\":"), byHeight);
      assertTrue(byHeight.contains("\"timestamp\":null"), byHeight); // still stubbed (no genesis)

      // REST selector by hash returns the same block.
      String byHash = get(base, "/api/v1/block?blockHash=" + HEX.formatHex(blockHash)).body();
      assertTrue(byHash.contains("\"blockHeight\":" + blockNo), byHash);
      // latest resolves to the only stored block.
      assertEquals(200, get(base, "/api/v1/block/latest").statusCode());
    }
  }

  @Test
  void transactionResolvesFromIndexAndBlockStore() throws Exception {
    try (CardanoscanHttpServer s = new CardanoscanHttpServer(index, blocks)) {
      String base = "http://127.0.0.1:" + s.start(0);
      HttpResponse<String> r = get(base, "/transaction/" + firstTxIdHex);
      assertEquals(200, r.statusCode());
      assertTrue(r.body().contains("\"hash\":\"" + firstTxIdHex + "\""), r.body());
      assertTrue(r.body().contains("\"status\":true"), r.body());
      assertTrue(r.body().contains("\"fees\":"), r.body());
      assertTrue(r.body().contains("\"scriptDataHash\":null"), r.body());
      // REST form.
      assertEquals(200, get(base, "/api/v1/transaction?hash=" + firstTxIdHex).statusCode());
    }
  }

  @Test
  void notFoundBadInputAndMethodGuards() throws Exception {
    try (CardanoscanHttpServer s = new CardanoscanHttpServer(index, blocks)) {
      String base = "http://127.0.0.1:" + s.start(0);
      assertEquals(404, get(base, "/transaction/" + "00".repeat(32)).statusCode()); // unknown tx
      assertEquals(404, get(base, "/block/" + (blockNo + 999)).statusCode()); // absent height
      assertEquals(400, get(base, "/block/not-a-hash").statusCode()); // bad selector
      assertEquals(404, get(base, "/nope").statusCode()); // unknown route
      // Non-GET is rejected.
      HttpResponse<String> post =
          client.send(
              HttpRequest.newBuilder(URI.create(base + "/block/" + blockNo))
                  .POST(HttpRequest.BodyPublishers.noBody())
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(405, post.statusCode());
    }
  }

  @Test
  void blockRouteReturns503WhenBlockStoreAbsent() throws Exception {
    try (CardanoscanHttpServer s = new CardanoscanHttpServer(index, null)) {
      String base = "http://127.0.0.1:" + s.start(0);
      assertEquals(503, get(base, "/block/" + blockNo).statusCode());
    }
  }

  /**
   * The same route logic returns identical status + body on the Helidon and legacy JDK transports.
   */
  @Test
  void respondsIdenticallyOnBothTransports() throws Exception {
    try (CardanoscanHttpServer helidon = new CardanoscanHttpServer(index, blocks);
        CardanoscanHttpServer legacy = new CardanoscanHttpServer(index, blocks)) {
      String h = "http://127.0.0.1:" + helidon.start(0, null, false);
      String j = "http://127.0.0.1:" + legacy.start(0, null, true);
      List<String> paths =
          List.of(
              "/api/v1/health",
              "/block/" + blockNo,
              "/api/v1/block?blockHash=" + HEX.formatHex(blockHash),
              "/transaction/" + firstTxIdHex,
              "/transaction/" + "00".repeat(32), // 404
              "/block/not-a-hash", // 400
              "/nope"); // 404
      for (String path : paths) {
        HttpResponse<String> a = get(h, path);
        HttpResponse<String> b = get(j, path);
        assertEquals(b.statusCode(), a.statusCode(), "status mismatch for " + path);
        assertEquals(b.body(), a.body(), "body mismatch for " + path);
      }
    }
  }
}
