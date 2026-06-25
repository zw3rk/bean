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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * T2.1 — {@link Mempool#ebTxRefs()}: the ordered Leios Endorser-Block transaction-reference snapshot
 * (CIP-0164 §2–3). Each reference is {@code (Blake2b-256(rawBody), size)} in arrival (mempool) order;
 * validation-only transactions (no raw bytes to forge/serve) are skipped, exactly as {@link
 * Mempool#bodyTxs()} does.
 */
final class MempoolEbTxRefsTest {

  /**
   * A standalone Conway tx spending {@code input} into a single script-locked (0x10, no-witness)
   * output of {@code coin}. Mirrors the proven builder in {@code MempoolTest} (map-form output) so it
   * admits against a {@code pparams = null} tip mempool.
   */
  private static byte[] standaloneTx(byte[] inputId, long coin) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(filled(29, 0x10)) // script-locked address — spendable, no vkey witness
            .writeUInt(1)
            .writeUInt(coin)
            .writeUInt(2) // fee
            .writeUInt(0)
            .toByteArray();
    byte[] witnessSet = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(witnessSet)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  private static Map<Transaction.Input, UtxoEntry> tipWith(byte[] inputId, long coin) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(new Transaction.Input(inputId, 0), UtxoEntry.ofCoin(coin));
    return utxo;
  }

  @Test
  void packsReferencesInMempoolOrderWithBodyHashAndSize() {
    byte[] in0 = filled(32, 0x0A);
    byte[] in1 = filled(32, 0x0B);
    Map<Transaction.Input, UtxoEntry> tip = tipWith(in0, 1000);
    tip.put(new Transaction.Input(in1, 0), UtxoEntry.ofCoin(2000));

    Mempool mempool = new Mempool(tip, null, -1, 1 << 20);
    Mempool.Tx tx0 = Mempool.Tx.decode(standaloneTx(in0, 1000));
    Mempool.Tx tx1 = Mempool.Tx.decode(standaloneTx(in1, 2000));
    assertTrue(mempool.add(tx0), "tx0 admitted");
    assertTrue(mempool.add(tx1), "tx1 admitted");

    List<EndorserBlock.TxRef> refs = mempool.ebTxRefs();
    assertEquals(2, refs.size(), "one reference per accepted tx");

    // Reference order == mempool arrival order; hash == Blake2b-256 of the raw body; size == tx size.
    List<Mempool.Tx> snapshot = mempool.snapshot();
    for (int i = 0; i < refs.size(); i++) {
      EndorserBlock.TxRef ref = refs.get(i);
      Mempool.Tx tx = snapshot.get(i);
      assertArrayEquals(
          Blake2b.hash256(tx.rawBody()), ref.txHash(), "ref " + i + " hashes the raw body");
      assertEquals(tx.size(), ref.txSize(), "ref " + i + " size matches");
    }

    // The EB built from these references round-trips and is byte-budget-packable.
    EndorserBlock eb = new EndorserBlock(refs);
    assertEquals(2, eb.referenceCount());
    assertArrayEquals(eb.encode(), EndorserBlock.decode(eb.encode()).encode());
  }

  @Test
  void emptyMempoolYieldsNoReferences() {
    Mempool mempool = new Mempool(new HashMap<>(), null, -1, 1 << 20);
    assertTrue(mempool.ebTxRefs().isEmpty(), "empty mempool → no EB references");
    assertEquals(0, new EndorserBlock(mempool.ebTxRefs()).referenceCount());
  }

  @Test
  void skipsValidationOnlyTransactionsWithoutRawBytes() {
    // A validation-only Tx (constructed with no raw bytes) is not forgeable/servable, so it must not
    // appear as an EB reference — the same contract bodyTxs() honours.
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    Transaction t =
        new Transaction(
            Blake2b.hash256(new byte[] {1}),
            List.of(),
            List.of(new Transaction.Output(filled(29, 0x80), Transaction.Value.ada(1))),
            0);
    mempool.add(new Mempool.Tx(t, new WitnessSet(List.of()), 42));
    assertTrue(mempool.ebTxRefs().isEmpty(), "validation-only tx is not an EB reference");
  }
}
