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
package com.zw3rk.bean.consensus.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosSeenTxSet;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Level 4: bean reads + applies the transactions an EB references. {@link LeiosEbTx#inspect}
 * decodes the EB's standalone Conway transactions (no longer opaque bytes), and {@link
 * LeiosEbTx#applyEb} runs the phase-1 UTXO state transition (consume inputs, produce outputs) over
 * them, with the work-reuse set. The full validator + a real starting ledger state are gated (see
 * {@link LeiosEbTx}); these exercise the freeze-independent decode + state-transition core on real
 * txs.
 */
final class LeiosEbTxTest {

  private static byte[] filled(int n, int v) {
    byte[] b = new byte[n];
    java.util.Arrays.fill(b, (byte) v);
    return b;
  }

  /** A Conway transaction_body { 0: inputs, 1: outputs, 2: fee }. */
  private static byte[] txBody(byte[] inputTxId, long index, byte[] address, long coin, long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0) // inputs
        .writeTag(258) // set
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(index)
        .writeUInt(1) // outputs
        .writeArrayHeader(1)
        .writeMapHeader(2) // post-alonzo output { 0: addr, 1: value }
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2) // fee
        .writeUInt(fee)
        .toByteArray();
  }

  /**
   * A standalone transaction = [body, witness_set, valid, auxiliary_data] — what an EB references.
   */
  private static byte[] standaloneTx(byte[] body) {
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  @Test
  void inspectDecodesAnEbTransaction() {
    byte[] body = txBody(filled(32, 0xAB), 0, com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), 1_000_000, 170_000);
    byte[] tx = standaloneTx(body);

    LeiosEbTx.Info info = LeiosEbTx.inspect(tx);
    assertArrayEquals(Blake2b.hash256(body), info.txId(), "tx id = Blake2b-256 of the body");
    assertEquals(1, info.inputs());
    assertEquals(1, info.outputs());
    assertEquals(170_000, info.fee());
    assertTrue(info.valid());
  }

  @Test
  void appliesEbTransactionsAsAUtxoStateTransition() {
    byte[] inputTxId = filled(32, 0xAB);
    byte[] body = txBody(inputTxId, 4, com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11), 900_000, 100_000);
    byte[] tx = standaloneTx(body);
    byte[] refHash = Blake2b.hash256(tx); // EB references a tx by Blake2b256(serialize' tx)

    // The EB references this tx; its bytes are the ones we fetched.
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(refHash, tx.length)));
    Map<String, byte[]> fetched = Map.of(HexFormat.of().formatHex(refHash), tx);

    // Synthetic starting UTxO: the input the tx spends is present (a real magic-164 ledger is
    // gated).
    Transaction.Input spent = new Transaction.Input(inputTxId, 4);
    Map<Transaction.Input, Long> base = new HashMap<>();
    base.put(spent, 1_000_000L);

    LeiosSeenTxSet reuse = new LeiosSeenTxSet();
    Map<Transaction.Input, Long> after = LeiosEbTx.applyEb(base, eb, fetched, reuse);

    // The spent input is consumed; the produced output (body-hash, 0) holds the output coin.
    assertFalse(after.containsKey(spent), "the spent input left the UTxO");
    Transaction.Input produced = new Transaction.Input(Blake2b.hash256(body), 0);
    assertEquals(900_000L, after.get(produced), "the produced output entered the UTxO");
    assertEquals(1, after.size());

    // Work reuse: once that apply is committed (DC27: the caller marks the reuse set at the
    // committing block's slot), re-applying the same EB with the same reuse set is a no-op —
    // and crucially does not try to spend the now-absent input again.
    reuse.markAllSeen(1, eb);
    Map<Transaction.Input, Long> again = LeiosEbTx.applyEb(after, eb, fetched, reuse);
    assertEquals(after, again, "an already-applied EB does not re-apply (reuse set)");
  }

  @Test
  void unknownInputIsAUtxoFailure() {
    byte[] body = txBody(filled(32, 0xCD), 0, com.zw3rk.bean.testkit.TestAddresses.enterprise(0x22), 500_000, 50_000);
    byte[] tx = standaloneTx(body);
    byte[] refHash = Blake2b.hash256(tx);
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(refHash, tx.length)));
    Map<String, byte[]> fetched = Map.of(HexFormat.of().formatHex(refHash), tx);

    // Empty UTxO ⇒ the tx's input is unknown ⇒ a UTXO failure.
    assertThrows(
        IllegalStateException.class,
        () -> LeiosEbTx.applyEb(new HashMap<>(), eb, fetched, new LeiosSeenTxSet()));
  }

  @Test
  void inspectRejectsMalformedBytes() {
    assertThrows(RuntimeException.class, () -> LeiosEbTx.inspect(new byte[] {(byte) 0xFF, 0x00}));
  }
}
