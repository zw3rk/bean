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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Witnessing;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * ZD22: {@code MultiEraReplay.decodeOne} refused every CIP-176 non-segregated Dijkstra block
 * ({@code [8, [header, block_body]]}), so the from-genesis gate could not replay a valid Dijkstra
 * chain. ZD23: its UTXOW signature pass skipped phase-2-invalid transactions, which the ledger
 * witness-checks like any other.
 *
 * <p>(+) the real 330-transaction magic-164 Dijkstra block decodes to a 330-entry witness batch
 * that verifies. (-) before the fix it was refused; and a block with phase-2-invalid transactions
 * now has every transaction in its batch.
 */
final class Regression_zd22_23_multi_era_replay_nonsegregated_and_invalid_witnesses {

  private static byte[] read(String resource) throws IOException {
    try (InputStream in =
        Regression_zd22_23_multi_era_replay_nonsegregated_and_invalid_witnesses.class
            .getResourceAsStream(resource)) {
      assertTrue(in != null, "missing fixture " + resource);
      return in.readAllBytes();
    }
  }

  @Test
  void aNonSegregatedDijkstraBlockDecodesToItsWitnessBatch() throws IOException {
    // The fixture is the wire form; the immutable chunks (and so the replay) hold [arm, block].
    BlockView view = BlockView.decode(read("/leios/rb-67555-dijkstra-nonseg-330tx.cbor"));
    byte[] raw =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(8)
            .writeArrayHeader(2)
            .writeEncoded(view.headerCbor())
            .writeEncoded(view.bodySegments().get(0))
            .toByteArray();
    int expected =
        ConwayBlockBody.decodeNonSegregated(view.bodySegments().get(0)).transactions().size();
    assertTrue(expected > 0, "fixture carries transactions");
    List<Witnessing.TxWitnesses> batch = MultiEraReplay.witnessBatchOfBlock(raw);
    assertEquals(expected, batch.size());
    assertTrue(MultiEraReplay.verifyWitnessBatch(batch), "the real chain's witnesses verify");
  }

  @Test
  void phase2InvalidTransactionsAreInTheSignaturePass() throws IOException {
    byte[] raw = read("/block/preview-babbage-block-invalid.cbor");
    SegwitBlock block = SegwitBlock.decode(raw);
    List<byte[]> segments = block.segments();
    Set<Integer> invalid =
        segments.size() > 3 ? ConwayTx.decodeInvalidTransactions(segments.get(3)) : Set.of();
    assertFalse(invalid.isEmpty(), "fixture carries a phase-2-invalid transaction");
    List<Witnessing.TxWitnesses> batch = MultiEraReplay.witnessBatchOfBlock(raw);
    assertEquals(
        block.transactionBodies().size(),
        batch.size(),
        "every transaction, the invalid ones included, is signature-verified");
    assertTrue(MultiEraReplay.verifyWitnessBatch(batch));
  }
}
