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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import com.zw3rk.bean.node.Regression_ws75_recd_records_read_as_upstream.Framing;
import com.zw3rk.bean.node.Regression_ws75_recd_records_read_as_upstream.Tx;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * WS82(b) — {@link LedgerIndexingProjection}'s strict Conway entries re-decode the already-framed
 * standalone envelope through {@code ConwayTx.decodeTransaction(byte[])}, which reads at the
 * era-neutral (Dijkstra) decoder version 12 (see its javadoc: "this entry serves era-unknown
 * callers and the Leios EB folds, whose closure transactions upstream decodes at version 12"). A
 * Conway block body is decoded once, correctly, at version 9 ({@code
 * ConwayBlockBody.CONWAY_DECODER_VERSION}) by {@code LedgerTransactionProjection.fromBlockSegments}
 * — but {@link LedgerIndexingProjection#fromBlockSegments(List)} and {@link
 * LedgerIndexingProjection#fromStandalone(byte[])} then re-decode those exact verbatim bytes at
 * version 12 to build the richer effects/artifacts view, wrongly refusing a transaction whose body
 * carries a header-first {@code RecD} record ({@code 9f ff f1 … fk}) — legal at version 9
 * (cardano-ledger {@code a8202cd7f3} {@code Decoding/Coders.hs:482}), refused from version 12
 * (WS75, D-ENV-RECD-QUIRK). This is the same transaction {@link
 * Regression_ws75_recd_records_read_as_upstream#aConwayBlockWithEveryRecordHeaderFirstIsAdoptedAndReadLikeItsDefiniteTwin}
 * already proves {@code ConwayBlockBody.decode} (version 9) adopts.
 */
final class Regression_ws82_strict_conway_projection_header_first {

  private static Tx everywhere(Framing f) {
    return Regression_ws75_recd_records_read_as_upstream.everywhere(f);
  }

  private static List<byte[]> segments(Tx tx) {
    return Regression_ws75_recd_quirk_block_path.producerSegments(
        new Regression_ws75_recd_quirk_block_path.SignedTx(tx.body(), tx.witnessSet(), tx.aux()));
  }

  @Test
  void fromBlockSegmentsProjectsTheHeaderFirstConwayTransaction() {
    Tx quirk = everywhere(Framing.HEADER_FIRST);
    List<LedgerIndexingProjection.IndexingView> views =
        assertDoesNotThrow(() -> LedgerIndexingProjection.fromBlockSegments(segments(quirk)));
    assertEquals(1, views.size());
    assertArrayEquals(Blake2b.hash256(quirk.body()), views.get(0).transaction().txId());
  }

  @Test
  void fromStandaloneProjectsTheHeaderFirstConwayTransaction() {
    Tx quirk = everywhere(Framing.HEADER_FIRST);
    byte[] standalone = quirk.conwayEnvelope();
    LedgerIndexingProjection.IndexingView view =
        assertDoesNotThrow(() -> LedgerIndexingProjection.fromStandalone(standalone));
    assertArrayEquals(Blake2b.hash256(quirk.body()), view.transaction().txId());
  }
}
