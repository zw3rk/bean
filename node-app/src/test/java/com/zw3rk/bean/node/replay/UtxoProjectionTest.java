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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The era-agnostic UTxO replay ({@link UtxoProjection}, genesis-sync M8.10) on real Preview blocks
 * the strict Conway codec cannot handle: an Alonzo block carrying the {@code update} field (body
 * key 6, removed in Conway), and a Babbage block with a phase-2-invalid transaction (collateral,
 * not inputs, consumed). Both are real on-chain blocks vendored off the local Preview DB.
 */
final class UtxoProjectionTest {

  private static SegwitBlock fixture(String name) throws IOException {
    try (InputStream in = UtxoProjectionTest.class.getResourceAsStream("/block/" + name)) {
      if (in == null) {
        throw new IllegalStateException("fixture not found: " + name);
      }
      return SegwitBlock.decode(in.readAllBytes());
    }
  }

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s);
  }

  @Test
  void replaysAnAlonzoUpdateBlockTheStrictDecoderRejects() throws IOException {
    SegwitBlock block = fixture("preview-alonzo-block-update.cbor");
    assertEquals(5, block.blockArm(), "Alonzo block (blockArm 5)");

    // The strict Conway body decoder cannot decode this block (key 6 = update) — the projection
    // can.
    assertThrows(
        IllegalStateException.class,
        () -> ConwayTx.decodeBodies(block.segments().get(0)),
        "strict decode rejects the Alonzo update field (key 6)");

    Transaction.Input spent =
        new Transaction.Input(
            hex("e3ca57e8f323265742a8f4e79ff9af884c9ff8719bd4f7788adaea4c33ba07b6"), 3);
    byte[] txId = hex("214bdcf674d45db7ecece7e6c7aa020a3741c0fdcf13791af2a1cafbfaf97365");

    Map<Transaction.Input, byte[]> utxo = new HashMap<>();
    utxo.put(spent, new byte[] {1}); // predecessor output the update tx spends

    UtxoProjection.applyBlock(utxo, block);

    assertFalse(utxo.containsKey(spent), "the update tx's input is consumed");
    assertTrue(
        utxo.containsKey(new Transaction.Input(txId, 0)),
        "the update tx's single output is produced at (txId, 0)");
    assertEquals(1, utxo.size(), "consumed one input, produced one output");
  }

  @Test
  void honoursPhase2InvalidTxConsumingCollateralNotInputs() throws IOException {
    SegwitBlock block = fixture("preview-babbage-block-invalid.cbor");
    assertEquals(6, block.blockArm(), "Babbage block (blockArm 6)");
    // The block declares transaction index 0 as phase-2 invalid.
    assertEquals(java.util.Set.of(0), ConwayTx.decodeInvalidTransactions(block.segments().get(3)));

    byte[] invalidTxId = hex("842a18e8b3280cf769f7a50551525b60820ea74ac8d3223e78939bd36e8185cc");
    byte[] validTxId = hex("361ef4431f4b818177c086a10ec75dcf81c61fc46996ab6e2a72cfe53fa2a472");
    Transaction.Input collateral =
        new Transaction.Input(
            hex("3af629a5cd75f76d0cc21172e1193b85f199ca78e837c3965d77d7d6bc90206b"), 0);

    Map<Transaction.Input, byte[]> utxo = new HashMap<>();
    utxo.put(collateral, new byte[] {1});

    UtxoProjection.applyBlock(utxo, block);

    // The invalid tx consumed its COLLATERAL, not its regular inputs...
    assertFalse(utxo.containsKey(collateral), "phase-2-invalid tx consumes its collateral");
    // ...did NOT produce its regular output (index 0)...
    assertFalse(
        utxo.containsKey(new Transaction.Input(invalidTxId, 0)),
        "a phase-2-invalid tx produces no regular output");
    // ...but DID produce its collateral-return output, at TxIx = number of regular outputs (1).
    assertTrue(
        utxo.containsKey(new Transaction.Input(invalidTxId, 1)),
        "the collateral-return output is produced at TxIx = #outputs (Babbage rule)");

    // The block's other (valid) transaction produced all 10 of its outputs normally.
    for (int i = 0; i < 10; i++) {
      assertTrue(
          utxo.containsKey(new Transaction.Input(validTxId, i)),
          "the valid tx produces output " + i);
    }
    assertFalse(
        utxo.containsKey(new Transaction.Input(validTxId, 10)),
        "the valid tx has exactly 10 outputs");
  }
}
