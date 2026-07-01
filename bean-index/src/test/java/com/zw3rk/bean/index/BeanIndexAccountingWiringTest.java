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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The ledger-accounting projection is threaded through {@code Servers.start} to the cardanoscan
 * surface: a seeded projection makes the cardanoscan {@code /api/v1/network/state} route serve real
 * ada-pots (reserves / circulation), and the server without one stubs them. Locks the BeanIndexMain
 * wiring (task 9) end-to-end.
 */
final class BeanIndexAccountingWiringTest {

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;

  private static LedgerAccountingProjection seededAccounting() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 300L);
    ls.seedPots(new Pots(1_000L, 2_000L, 0L)); // treasury, reserves, fees
    return new LedgerAccountingProjection(ls, EpochSlots.epochOfNetwork("preview"), MAX_SUPPLY, 8);
  }

  private static String get(String url) throws Exception {
    return HttpClient.newHttpClient()
        .send(
            HttpRequest.newBuilder(URI.create(url)).GET().build(),
            HttpResponse.BodyHandlers.ofString())
        .body();
  }

  @Test
  void accountingProjectionReachesTheCardanoscanNetworkRoute() throws Exception {
    try (BeanIndexMain.Servers servers =
        BeanIndexMain.Servers.start(
            new InMemoryIndex(),
            null,
            null,
            new BeanIndexMain.Ports(0, 0, 0, 0, 0, 0),
            null,
            null,
            null,
            0,
            EpochSlots.forNetwork("preview"),
            seededAccounting(),
            100)) {
      assertTrue(servers.cardanoscanPort() > 0, "cardanoscan surface bound a port");
      String state = get("http://127.0.0.1:" + servers.cardanoscanPort() + "/api/v1/network/state");
      assertTrue(state.contains("\"reserves\":2000"), state);
      assertTrue(state.contains("\"treasury\":1000"), state);
      assertTrue(state.contains("\"circulatingSupply\":" + (MAX_SUPPLY - 2_000L)), state);
    }
  }

  @Test
  void withoutAnAccountingProjectionTheNetworkStateIsStubbed() throws Exception {
    try (BeanIndexMain.Servers servers =
        BeanIndexMain.Servers.start(
            new InMemoryIndex(), null, null, new BeanIndexMain.Ports(0, 0, 0, 0, 0, 0))) {
      assertEquals(
          true,
          get("http://127.0.0.1:" + servers.cardanoscanPort() + "/api/v1/network/state")
              .contains("\"reserves\":null"));
    }
  }
}
