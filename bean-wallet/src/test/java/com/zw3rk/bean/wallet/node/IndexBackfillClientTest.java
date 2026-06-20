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
package com.zw3rk.bean.wallet.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.zw3rk.bean.wallet.node.IndexBackfillClient.BackfilledMatch;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The wallet backfills its UTxO/history from a bean-index over the Kupo {@code /matches} API (rules
 * 4/8).
 */
final class IndexBackfillClientTest {

  // Two outputs at the address: one unspent, one already spent (Kupo /matches shape, per KupoJson).
  private static final String MATCHES =
      "[{\"transaction_index\":0,\"transaction_id\":\"aa11\",\"output_index\":0,"
          + "\"address\":\"addr_test1xyz\",\"value\":{\"coins\":1500000},"
          + "\"created_at\":{\"slot_no\":100,\"header_hash\":\"bb22\"},\"spent_at\":null},"
          + "{\"transaction_index\":1,\"transaction_id\":\"cc33\",\"output_index\":2,"
          + "\"address\":\"addr_test1xyz\",\"value\":{\"coins\":7000000},"
          + "\"created_at\":{\"slot_no\":90,\"header_hash\":\"dd44\"},"
          + "\"spent_at\":{\"slot_no\":120,\"transaction_id\":\"ee55\"}}]";

  @Test
  void parsesMatchesFromKupoJson() {
    List<BackfilledMatch> matches = IndexBackfillClient.parseMatches(MATCHES);
    assertEquals(2, matches.size());

    BackfilledMatch unspent = matches.get(0);
    assertEquals("aa11", unspent.transactionId());
    assertEquals(0, unspent.outputIndex());
    assertEquals(1_500_000L, unspent.coin());
    assertEquals(100, unspent.createdSlot());
    assertFalse(unspent.spent());

    assertTrue(matches.get(1).spent(), "second output is spent");
    assertEquals(7_000_000L, matches.get(1).coin());
  }

  @Test
  void unspentAtFiltersSpentOverHttp() throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/matches/",
        ex -> {
          byte[] body = MATCHES.getBytes(StandardCharsets.UTF_8);
          ex.getResponseHeaders().set("Content-Type", "application/json");
          ex.sendResponseHeaders(200, body.length);
          try (var os = ex.getResponseBody()) {
            os.write(body);
          }
        });
    server.start();
    try {
      String base = "http://127.0.0.1:" + server.getAddress().getPort();
      IndexBackfillClient client = new IndexBackfillClient(base);

      assertEquals(2, client.matchesAt("addr_test1xyz").size(), "full lifecycle");
      List<BackfilledMatch> unspent = client.unspentAt("addr_test1xyz");
      assertEquals(1, unspent.size(), "only the unspent output");
      assertEquals("aa11", unspent.get(0).transactionId());
    } finally {
      server.stop(0);
    }
  }
}
