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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Apply a real Preview block's transaction to a UTxO (M8.3/M8.4), for both a Conway block and an
 * Alonzo block — proving the state transition is correct across the TPraos→Praos era boundary, not
 * just the current era. Grounded on real 1-tx blocks: seed the UTxO with the tx's declared inputs,
 * apply the block, and assert the inputs are consumed and the tx's outputs produced at {@code
 * (txId, index)} — the replay's state transition, over a real transaction decoded by ledger-conway.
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

  /**
   * The same replay over a real Preview <em>Alonzo</em> block (blockArm 5, TPraos era) — proving
   * the UTxO transition is correct across the era boundary, not just for Conway. Alonzo outputs use
   * the legacy {@code [address, value]} array form (Babbage+ uses the map form); {@code ConwayTx}
   * decodes both, so {@code applyBlock} consumes the input and produces the legacy-array output
   * keyed by the Alonzo body hash. Values are the real on-chain tx (chunk 0, the genesis faucet
   * split).
   */
  @Test
  void appliesARealAlonzoTransactionAcrossTheEraBoundary() throws IOException {
    SegwitBlock block;
    try (InputStream in =
        UtxoReplayTest.class.getResourceAsStream("/block/preview-alonzo-block-txs.cbor")) {
      if (in == null) {
        throw new IllegalStateException("Alonzo fixture not found");
      }
      block = SegwitBlock.decode(in.readAllBytes());
    }
    assertEquals(5, block.blockArm(), "fixture is an Alonzo block (blockArm 5)");

    List<Transaction> txs = ConwayTx.decodeBodies(block.segments().get(0));
    assertEquals(1, txs.size(), "the vendored Alonzo block carries one transaction");
    Transaction tx = txs.get(0);

    // Real on-chain values (captured off the local Preview DB): one input spent, one legacy-array
    // enterprise output (29-byte addr, header 0x60). Assert them so the decode is pinned, not
    // guessed.
    Transaction.Input spent =
        new Transaction.Input(
            hex("4843cf2e582b2f9ce37600e5ab4cc678991f988f8780fed05407f9537f7712bd"), 0);
    assertEquals(List.of(spent), tx.inputs(), "the Alonzo tx spends exactly its declared input");
    assertEquals(1, tx.outputs().size(), "the Alonzo tx produces one output");
    assertEquals(
        29, tx.outputs().get(0).address().length, "legacy enterprise output is a 29-byte address");
    assertEquals(29_999_999_999_800_000L, tx.outputs().get(0).value().coin());
    assertArrayEquals(
        hex("a8fa4293645facb2a0332f4dfc442dff3fc9ca021c95ee908df5d9605e3825be"),
        tx.txId(),
        "the Alonzo body hash (txId) is computed over the verbatim body CBOR");

    // Seed the UTxO with the spent input plus an unrelated entry that must survive the replay.
    Map<Transaction.Input, Transaction.Output> utxo = new HashMap<>();
    utxo.put(spent, tx.outputs().get(0)); // placeholder predecessor output
    Transaction.Input untouched = new Transaction.Input(new byte[32], 7);
    utxo.put(untouched, tx.outputs().get(0));

    UtxoReplay.applyBlock(utxo, block);

    assertFalse(utxo.containsKey(spent), "the Alonzo input must be consumed");
    assertTrue(
        utxo.containsKey(new Transaction.Input(tx.txId(), 0)),
        "the legacy-array output must be produced at (txId, 0)");
    assertTrue(utxo.containsKey(untouched), "an unrelated UTxO entry is untouched by the replay");
    assertEquals(2, utxo.size(), "consumed 1 input, produced 1 output, kept the unrelated entry");
  }

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s);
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
