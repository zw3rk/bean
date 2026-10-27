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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import java.io.IOException;
import java.io.UncheckedIOException;
import org.junit.jupiter.api.Test;

/**
 * WS79 (WS75-REVIEW / WS77-REVIEW F4) — {@code ledger-conway}'s owner-neutral transaction-value
 * projection ({@link LedgerTransactionProjection}) already reads a transaction body at decoder
 * version 9 under {@code BodyFormat.CONWAY} or {@code PRE_CONWAY}; WS77 left a Dijkstra body
 * (decoder version 12 — key 14 {@code guards}, 23 {@code sub_transactions}, 25 {@code
 * direct_deposits}, 26 {@code account_balance_intervals}; WS75/WS77 RecD framing) unsupported, as
 * an explicit owner decision ({@code reports/WS77.md} F4).
 *
 * <p>{@code ledger-conway} cannot gain a third {@code BodyFormat} value that calls into {@link
 * DijkstraTx} directly: it sits at module layer 3, {@code ledger-dijkstra} at layer 4 (ADR-0009,
 * {@code config/architecture/module-layers.tsv}), so the dependency would have to run backwards;
 * nor can it gain a reuse point that accepts an already-decoded {@code Transaction} in a public
 * signature ({@code LedgerTransactionProjectionTest
 * .publicApiDoesNotExposeMutableLedgerImplementationFamilies} fail-closed forbids exactly that).
 * {@link DijkstraTransactionProjection} is the Dijkstra-side counterpart instead: it maps the
 * decoded fields into {@code LedgerTransactionProjection}'s own public value types directly.
 *
 * <p>Fixture: the upstream golden Dijkstra transaction ({@code golden/dijkstra-tx.cbor}, ported
 * from {@code input-output-hk/cardano-ledger@9edd1c664}; see {@link
 * DijkstraTxTest#decodesUpstreamGoldenTransaction}). Its body exercises every Dijkstra-only key
 * (14, 23, 25, 26) — exactly what a decoder fixed at version 9 cannot read.
 */
final class DijkstraTransactionProjectionTest {

  private static byte[] resource(String path) {
    try (var in = DijkstraTransactionProjectionTest.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("missing test resource " + path);
      }
      return in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Test
  void theConwayFormatCannotReadTheGoldenDijkstraBody() {
    byte[] tx = resource("/golden/dijkstra-tx.cbor");
    byte[] body = DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42).rawBody();

    // The strict Conway decoder (decoder version 9) does not know key 14-as-guards, 23, 25 or 26 --
    // this is exactly the gap WS77 F4 left open as an owner decision.
    assertThrows(
        RuntimeException.class,
        () ->
            LedgerTransactionProjection.fromBody(
                body, true, LedgerStateEventProjection.BodyFormat.CONWAY));
  }

  @Test
  void projectsTheGoldenDijkstraBodyAtDecoderVersion12() {
    byte[] tx = resource("/golden/dijkstra-tx.cbor");
    DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42);
    byte[] body = decoded.rawBody();

    LedgerTransactionProjection.TransactionView view =
        DijkstraTransactionProjection.fromBody(body, true);

    Transaction expected = decoded.body().conway();
    assertArrayEquals(
        decoded.body().txId(), view.txId(), "txid is Blake2b-256 of the raw Dijkstra body");
    assertEquals(
        expected.inputs().size(), view.inputs().size(), "same input count as the typed decoder");
    assertEquals(
        expected.outputs().size(), view.outputs().size(), "same output count as the typed decoder");
    assertEquals(expected.fee(), view.fee());
    assertArrayEquals(
        body, view.components().bodyCbor(), "the exact original body bytes are retained");
  }

  @Test
  void aPhase2InvalidBodyIsStillProjectedWithThePhase2ValidFlagCleared() {
    byte[] tx = resource("/golden/dijkstra-tx.cbor");
    byte[] body = DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42).rawBody();

    LedgerTransactionProjection.TransactionView view =
        DijkstraTransactionProjection.fromBody(body, false);

    assertEquals(false, view.phase2Valid());
    assertArrayEquals(body, view.components().bodyCbor(), "the body is decoded either way");
  }
}
