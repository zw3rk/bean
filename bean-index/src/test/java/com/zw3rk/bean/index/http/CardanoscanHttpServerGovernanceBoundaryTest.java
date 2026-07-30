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

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.ActionId;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Proposal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** HTTP parser bounds for the neutral unsigned-16 governance action index. */
final class CardanoscanHttpServerGovernanceBoundaryTest {

  @Test
  void rejectsOutOfRangeIndexesAndRecognizesUnsignedSixteenBitMaximum() throws Exception {
    byte[] transactionId = Fixtures.txId(0x60);
    ActionId maximum = new ActionId(transactionId, 0xffff);
    Proposal proposal =
        new Proposal(
            maximum,
            1,
            Fixtures.bytes(29, 0x70),
            new LedgerGovernanceProjection.InfoAction(),
            Optional.empty());
    LedgerProjection ledger =
        Fixtures.neutralGovernanceLedger(
            new LedgerProjection.GovernanceState(Map.of(maximum, proposal), Map.of()), Set.of());
    try (CardanoscanHttpServer server =
        new CardanoscanHttpServer(new InMemoryIndex(), null, ledger, null, 1, null)) {
      String base = "http://127.0.0.1:" + server.start(0);
      String transactionHex = java.util.HexFormat.of().formatHex(transactionId);

      assertEquals(400, get(base + "/govAction/" + transactionHex + "%23-1").statusCode());
      assertEquals(400, get(base + "/govAction/" + transactionHex + "%2365536").statusCode());
      assertEquals(200, get(base + "/govAction/" + transactionHex + "%2365535").statusCode());
    }
  }

  private static HttpResponse<String> get(String uri) throws Exception {
    return HttpClient.newHttpClient()
        .send(
            HttpRequest.newBuilder(URI.create(uri)).GET().build(),
            HttpResponse.BodyHandlers.ofString());
  }
}
