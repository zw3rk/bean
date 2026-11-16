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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * T2.1 — {@link Mempool#transactionRefs()}: the ordered, wire-neutral transaction-reference
 * snapshot. Each reference is {@code (Blake2b-256(rawBody), size)} in arrival (mempool) order;
 * validation-only transactions (no raw bytes to forge/serve) are skipped, exactly as {@link
 * Mempool#bodyTxs()} does.
 */
final class MempoolEbTxRefsTest {

  /**
   * A standalone Conway tx spending {@code input} into a single script-locked (0x10, no-witness)
   * output of {@code coin}. Mirrors the proven builder in {@code MempoolTest} (map-form output) so
   * it admits against a {@code pparams = null} tip mempool.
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
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10)) // script-locked address — spendable, no vkey witness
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

    List<TransactionRef> refs = mempool.transactionRefs();
    assertEquals(2, refs.size(), "one reference per accepted tx");

    // Reference order == mempool arrival order; hash == Blake2b-256 of the raw body; size == tx
    // size.
    List<Mempool.Tx> snapshot = mempool.snapshot();
    for (int i = 0; i < refs.size(); i++) {
      TransactionRef ref = refs.get(i);
      Mempool.Tx tx = snapshot.get(i);
      assertArrayEquals(
          Blake2b.hash256(tx.rawBody()), ref.txId(), "ref " + i + " hashes the raw body");
      assertEquals(tx.size(), ref.size(), "ref " + i + " size matches");
      assertEquals(ref, tx.transactionRef().orElseThrow(), "Tx and mempool share the same seam");
    }
  }

  @Test
  void forgeRejudgeReadsReferenceFromThePublishedBase() {
    byte[] spendId = filled(32, 0x2A);
    byte[] referenceId = filled(32, 0x2B);
    Transaction.Input spend = new Transaction.Input(spendId, 0);
    Transaction.Input reference = new Transaction.Input(referenceId, 0);
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(spend, UtxoEntry.ofCoin(1000));
    base.put(reference, UtxoEntry.ofCoin(2000));
    byte[] body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(spendId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(1000)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(18)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(referenceId)
            .writeUInt(0)
            .toByteArray();
    byte[] tx =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(body)
            .writeMapHeader(0)
            .writeBool(true)
            .writeNull()
            .toByteArray();
    ProtocolParams params = new ProtocolParams(0, 0);
    Mempool pool = new Mempool(base, params, -1, 1 << 20);
    assertTrue(pool.add(Mempool.Tx.decode(tx)));
    assertEquals(1, pool.forgeSnapshotUnder(42, params, 9).size());
    base.remove(reference);
    assertTrue(pool.forgeSnapshotUnder(42, params, 9).isEmpty());
    base.put(reference, UtxoEntry.ofCoin(2000));
    assertEquals(1, pool.forgeSnapshotUnder(42, params, 9).size());
  }

  @Test
  void emptyMempoolYieldsNoReferences() {
    Mempool mempool = new Mempool(new HashMap<>(), null, -1, 1 << 20);
    assertTrue(mempool.transactionRefs().isEmpty(), "empty mempool → no references");
  }

  @Test
  void aTxWithoutARawBodyIsRefusedSoNoReferenceIsMissing() {
    // HC29: the raw body is mandatory (feesOK always runs), so a Tx cannot lack one and the
    // "validation-only tx has no reference" case no longer exists. A null raw body is refused at
    // construction, and every admitted tx has a reference over its real body id.
    Transaction t =
        new Transaction(
            Blake2b.hash256(new byte[] {1}),
            List.of(),
            List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.noCredential(), Transaction.Value.ada(1))),
            0);
    Mempool.Tx real = MempoolTxs.of(t);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Mempool.Tx(
                real.transaction(), real.witnessSet(), null, null, null, null, true, 42));

    assertArrayEquals(
        Blake2b.hash256(real.rawBody()),
        real.transactionRef().orElseThrow().txId(),
        "the reference is over the real body");
  }

  @Test
  void transactionReferenceOwnsItsIdAndUsesContentEquality() {
    byte[] id = filled(32, 0x2A);
    TransactionRef ref = new TransactionRef(id, 42);
    TransactionRef equal = new TransactionRef(filled(32, 0x2A), 42);

    id[0] ^= 0x7F;
    assertArrayEquals(filled(32, 0x2A), ref.txId(), "constructor copies the tx id");

    byte[] exposed = ref.txId();
    exposed[1] ^= 0x7F;
    assertArrayEquals(filled(32, 0x2A), ref.txId(), "accessor copies the tx id");

    assertEquals(equal, ref);
    assertEquals(equal.hashCode(), ref.hashCode());
    assertNotEquals(new TransactionRef(filled(32, 0x2B), 42), ref);
    assertNotEquals(new TransactionRef(filled(32, 0x2A), 43), ref);
    assertThrows(IllegalArgumentException.class, () -> new TransactionRef(new byte[32], -1));
    assertThrows(NullPointerException.class, () -> new TransactionRef(null, 42));
    assertThrows(IllegalArgumentException.class, () -> new TransactionRef(new byte[31], 42));
    assertThrows(IllegalArgumentException.class, () -> new TransactionRef(new byte[33], 42));
  }
}
