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

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Koios-parity asset mint-history routes ({@code /asset/{id}/history} = asset_history, {@code
 * /policy/{id}/mints} = policy_asset_mints) — WS-3. Mints bean +7, +3 then burns -2 across slots and
 * asserts the oldest-first event list, per-tx hash, mint/burn action, and the per-asset mint/burn
 * counts. Regression: a rollback drops the events it undid (the InMemory undo log). Negative: an
 * unminted asset yields an empty history.
 */
final class RichHttpServerAssetHistoryTest {

  private static final HexFormat HEX = HexFormat.of();

  private final AssetId bean = new AssetId(Fixtures.hash28(0xBE), new byte[] {0x42, 0x45, 0x41, 0x4E});
  private final byte[] addr = Fixtures.bytes(57, 0x01);

  private InMemoryIndex index;
  private RichHttpServer server;
  private String base;
  private HttpClient client;

  private void mint(long slot, int hashFill, int txFill, long qty) {
    index.apply(
        new IngestBlock(
            Fixtures.point(slot, hashFill),
            slot, // block number; monotonic with slot for this fixture
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        txFill,
                        List.of(),
                        List.of(Fixtures.adaOut(addr, 1_000_000L)),
                        Fixtures.oneAsset(bean, qty))))));
  }

  @BeforeEach
  void setUp() throws Exception {
    index = new InMemoryIndex();
    mint(100, 0xA1, 0x10, 7); // mint +7
    mint(200, 0xB2, 0x20, 3); // mint +3
    mint(300, 0xC3, 0x30, -2); // burn -2

    server = new RichHttpServer(index);
    base = "http://127.0.0.1:" + server.start(0);
    client = HttpClient.newHttpClient();
  }

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.close();
    }
  }

  private HttpResponse<String> get(String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private String assetSeg() {
    return HEX.formatHex(bean.policyId()) + "." + HEX.formatHex(bean.assetName());
  }

  @Test
  void assetHistoryListsEventsOldestFirstWithTxAndAction() throws Exception {
    HttpResponse<String> r = get("/asset/" + assetSeg() + "/history");
    assertEquals(200, r.statusCode());
    String b = r.body();
    assertTrue(b.contains("\"quantity\":\"7\""), b);
    assertTrue(b.contains("\"quantity\":\"3\""), b);
    assertTrue(b.contains("\"quantity\":\"-2\""), b);
    assertTrue(b.contains("\"action\":\"mint\""), b);
    assertTrue(b.contains("\"action\":\"burn\""), b);
    assertTrue(b.contains(HEX.formatHex(Fixtures.txId(0x30))), b); // the burn tx
    // Oldest first: slot 100 precedes slot 300.
    assertTrue(b.indexOf("\"slot\":100") < b.indexOf("\"slot\":300"), b);
  }

  @Test
  void policyMintsCountsMintsAndBurns() throws Exception {
    HttpResponse<String> r = get("/policy/" + HEX.formatHex(bean.policyId()) + "/mints");
    assertEquals(200, r.statusCode());
    assertTrue(r.body().contains("\"mint_cnt\":2"), r.body());
    assertTrue(r.body().contains("\"burn_cnt\":1"), r.body());
  }

  @Test
  void rollbackUndoesTheEventsItRolledBack() throws Exception {
    // Roll back the burn (slot 300) — the history must shrink to the two mints.
    index.rollbackTo(Fixtures.point(200, 0xB2));
    String b = get("/asset/" + assetSeg() + "/history").body();
    assertTrue(b.contains("\"quantity\":\"7\""), b);
    assertTrue(b.contains("\"quantity\":\"3\""), b);
    assertFalse(b.contains("\"quantity\":\"-2\""), b);
  }

  @Test
  void unmintedAssetHasEmptyHistory() throws Exception {
    AssetId other = new AssetId(Fixtures.hash28(0xFF), new byte[] {0x01});
    String seg = HEX.formatHex(other.policyId()) + "." + HEX.formatHex(other.assetName());
    assertEquals("[]", get("/asset/" + seg + "/history").body());
  }
}
