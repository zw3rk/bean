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

import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Apply a real Preview Conway block's transaction to a UTxO (M8.3/M8.4). Grounded on a real 1-tx
 * block: seed the UTxO with the tx's declared inputs, apply the block, and assert the inputs are
 * consumed and the tx's outputs produced at {@code (txId, index)} — the replay's state transition,
 * over a real transaction decoded by ledger-conway.
 */
final class UtxoReplayTest {

  private static SegwitBlock blockWithTxs() throws IOException {
    try (InputStream in =
        UtxoReplayTest.class.getResourceAsStream("/block/preview-conway-block-txs.cbor")) {
      if (in == null) {
        throw new IllegalStateException("fixture not found");
      }
      return SegwitBlock.decode(in.readAllBytes());
    }
  }

  @Test
  void appliesARealTransactionConsumingInputsAndProducingOutputs() throws IOException {
    SegwitBlock block = blockWithTxs();
    List<Transaction> txs = ConwayTx.decodeBodies(block.segments().get(0));
    assertEquals(1, txs.size(), "the vendored block carries one transaction");
    Transaction tx = txs.get(0);

    // Seed the UTxO with the tx's declared inputs (mapped to placeholder outputs), so we can see
    // them get consumed; a real chain would have produced them in an earlier block.
    Map<Transaction.Input, Transaction.Output> utxo = new HashMap<>();
    Transaction.Output placeholder = tx.outputs().get(0);
    for (Transaction.Input in : tx.inputs()) {
      utxo.put(in, placeholder);
    }
    int seeded = utxo.size();
    assertTrue(seeded > 0, "the tx spends at least one input");

    UtxoReplay.applyBlock(utxo, block);

    // Every spent input is gone.
    for (Transaction.Input in : tx.inputs()) {
      assertFalse(utxo.containsKey(in), "spent input must be consumed: " + in);
    }
    // Every output is produced at (txId, index).
    byte[] txId = tx.txId();
    for (int i = 0; i < tx.outputs().size(); i++) {
      assertTrue(
          utxo.containsKey(new Transaction.Input(txId, i)), "output " + i + " must be produced");
    }
    // Final size: started with `seeded` inputs, removed them all, added the tx's outputs.
    assertEquals(tx.outputs().size(), utxo.size());
  }

  @Test
  void emptyBlockIsANoOp() throws IOException {
    try (InputStream in =
        UtxoReplayTest.class.getResourceAsStream("/block/preview-conway-block.cbor")) {
      SegwitBlock empty = SegwitBlock.decode(in.readAllBytes());
      Map<Transaction.Input, Transaction.Output> utxo = new HashMap<>();
      UtxoReplay.applyBlock(utxo, empty); // the "smallest" Conway block has no transactions
      assertEquals(0, utxo.size());
    }
  }
}
