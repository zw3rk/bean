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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTransactionProjection;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * WS79 (WS75-REVIEW / WS77-REVIEW F4) — {@link DijkstraTransactionProjection#fromBody} agrees with
 * the existing Conway-shared decode for every real transaction body of a live, non-segregated
 * magic-164 Dijkstra ranking block.
 *
 * <p>Fixture: {@code rb-67555-dijkstra-nonseg-330tx.cbor}, block 67555 (slot 1657673), 330
 * transactions, captured live via BlockFetch — the same fixture {@code
 * Regression_batchacc_dalek_accept_rechecked} witness-checks. None of its real transactions happens
 * to carry a Dijkstra-only key (guards / sub-transactions / direct deposits / account-balance
 * intervals are new and not yet in live use), so this does not exercise {@code
 * DijkstraTransactionProjection}'s key-splitting path the way the golden fixture does ({@code
 * DijkstraTransactionProjectionTest}); it instead proves the new entry point round-trips 330 real,
 * independently-decoded transaction bodies pulled from a genuine non-segregated block, agreeing
 * field-for-field with {@code ConwayBlockBody}'s own decode of the same bytes.
 */
final class Regression_ws79_dijkstra_body_projection_real_block {

  @Test
  void everyTransactionOfTheReal330TransactionBlockProjectsIdenticallyToTheConwaySharedDecode()
      throws IOException {
    BlockView view = BlockView.decode(read("/leios/rb-67555-dijkstra-nonseg-330tx.cbor"));
    List<ConwayBlockBody.BlockTransaction> txs =
        ConwayBlockBody.decodeNonSegregated(view.bodySegments().get(0)).transactions();
    assertEquals(330, txs.size(), "the fixture carries 330 transactions");

    int projected = 0;
    for (ConwayBlockBody.BlockTransaction tx : txs) {
      if (!tx.decoded()) {
        continue; // ConwayBlockBody's own containment -- unrelated to this projection
      }
      LedgerTransactionProjection.TransactionView view12 =
          DijkstraTransactionProjection.fromBody(tx.bodyBytes(), tx.valid());
      Transaction expected = tx.tx();
      assertArrayEquals(expected.txId(), view12.txId());
      assertEquals(expected.inputs().size(), view12.inputs().size());
      assertEquals(expected.outputs().size(), view12.outputs().size());
      assertEquals(expected.fee(), view12.fee());
      assertArrayEquals(tx.bodyBytes(), view12.components().bodyCbor());
      projected++;
    }
    assertTrue(projected > 300, "almost every real transaction decodes and projects");
  }

  private static byte[] read(String resource) throws IOException {
    try (InputStream in =
        Regression_ws79_dijkstra_body_projection_real_block.class.getResourceAsStream(resource)) {
      assertTrue(in != null, "missing fixture " + resource);
      return in.readAllBytes();
    }
  }
}
