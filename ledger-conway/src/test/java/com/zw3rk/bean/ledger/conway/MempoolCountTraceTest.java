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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link Mempool.MempoolCountTrace} reports a post-change held-set size for every removal —
 * including a capacity or expiry eviction, which an admit observation may follow — and for a
 * rollback re-admit. A rejection is not a count line.
 */
final class MempoolCountTraceTest {

  @Test
  void removeOfOneReportsPostRemovalSize() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Mempool mempool = full(a);
    Mempool.Tx t = tx(List.of(a));
    assertTrue(mempool.add(t));
    Recording rec = listen(mempool);

    mempool.remove(List.of(t.transaction().txId()));

    assertEquals(1, rec.removedCalls);
    assertEquals(0, rec.readmittedCalls);
    assertEquals(1, rec.ids.get(0).size());
    assertArrayEquals(t.transaction().txId(), rec.ids.get(0).get(0));
    assertEquals(0L, rec.numTxs.get(0));
    assertEquals(0L, rec.bytes.get(0));
    assertEquals(mempool.byteSize(), rec.bytes.get(0));
  }

  @Test
  void removeOfTwoIsOneBatchAtThePostRemovalSize() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Transaction.Input b = new Transaction.Input(filled(32, 0x0B), 0);
    Mempool mempool = full(a, b);
    Mempool.Tx t1 = tx(List.of(a));
    Mempool.Tx t2 = tx(List.of(b));
    assertTrue(mempool.add(t1));
    assertTrue(mempool.add(t2));
    Recording rec = listen(mempool);

    mempool.remove(List.of(t1.transaction().txId(), t2.transaction().txId()), 100);

    assertEquals(1, rec.removedCalls, "one removal batch, not one line per id");
    assertEquals(0, rec.readmittedCalls);
    assertEquals(2, rec.ids.get(0).size());
    assertTrue(containsId(rec.ids.get(0), t1.transaction().txId()));
    assertTrue(containsId(rec.ids.get(0), t2.transaction().txId()));
    assertEquals(0L, rec.numTxs.get(0));
    assertEquals(mempool.byteSize(), rec.bytes.get(0));
  }

  @Test
  void removeOfOneOfTwoReportsTheSurvivorCount() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Transaction.Input b = new Transaction.Input(filled(32, 0x0B), 0);
    Mempool mempool = full(a, b);
    Mempool.Tx t1 = tx(List.of(a));
    Mempool.Tx t2 = tx(List.of(b));
    assertTrue(mempool.add(t1));
    assertTrue(mempool.add(t2));
    Recording rec = listen(mempool);

    mempool.remove(List.of(t1.transaction().txId()));

    assertEquals(1, rec.removedCalls);
    assertEquals(1L, rec.numTxs.get(0));
    assertEquals((long) t2.size(), rec.bytes.get(0));
    assertEquals(mempool.byteSize(), rec.bytes.get(0));
    assertEquals(1, mempool.size());
  }

  @Test
  void unknownIdRemovesNothing() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Mempool mempool = full(a);
    assertTrue(mempool.add(tx(List.of(a))));
    Recording rec = listen(mempool);

    mempool.remove(List.of(id(9)));

    assertEquals(0, rec.removedCalls);
    assertEquals(1, mempool.size());
  }

  @Test
  void revalidateDropReportsTheEmptyPool() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Map<Transaction.Input, UtxoEntry> live = base(a);
    Mempool mempool = fullOver(live);
    assertTrue(mempool.add(tx(List.of(a))));
    Recording rec = listen(mempool);

    live.remove(a);
    mempool.revalidate();

    assertEquals(0, mempool.size());
    assertEquals(1, rec.removedCalls);
    assertEquals(0, rec.readmittedCalls);
    assertEquals(0L, rec.numTxs.get(0));
    assertEquals(0L, rec.bytes.get(0));
  }

  @Test
  void survivorWithinTtlEmitsNothing() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Mempool mempool = full(a);
    mempool.setMaxAgeSlots(10);
    mempool.setCurrentSlot(0);
    assertTrue(mempool.add(tx(List.of(a))));
    Recording rec = listen(mempool);

    mempool.setCurrentSlot(5);
    mempool.revalidate();

    assertEquals(1, mempool.size());
    assertEquals(0, rec.removedCalls);
    assertEquals(0, rec.readmittedCalls);
  }

  @Test
  void pruneConfirmedOfAHeldTxIsOneRemoval() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Mempool mempool = full(a);
    Mempool.Tx t = tx(List.of(a));
    assertTrue(mempool.add(t));
    Recording rec = listen(mempool);

    mempool.pruneConfirmed(List.of(t.transaction().txId()), 10);

    assertEquals(0, mempool.size());
    assertEquals(1, rec.removedCalls, "drain fires; revalidate of the empty remainder does not");
    assertEquals(0L, rec.numTxs.get(0));
    assertArrayEquals(t.transaction().txId(), rec.ids.get(0).get(0));
  }

  @Test
  void pruneConfirmedWithSpentInputsIsOneRemoval() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Mempool mempool = full(a);
    Mempool.Tx t = tx(List.of(a));
    assertTrue(mempool.add(t));
    Recording rec = listen(mempool);

    mempool.pruneConfirmed(List.of(t.transaction().txId()), List.of(a), 10);

    assertEquals(0, mempool.size());
    assertEquals(1, rec.removedCalls);
    assertEquals(0L, rec.numTxs.get(0));
  }

  @Test
  void boundedPruneReportsTheRemovalAndSkipsASecondPass() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Mempool mempool = full(a);
    mempool.setReconcileConfirmedSet(true);
    Mempool.Tx t = tx(List.of(a));
    assertTrue(mempool.add(t));
    Recording rec = listen(mempool);

    mempool.pruneConfirmed(List.of(t.transaction().txId()), List.of(a), 10);

    assertEquals(1L, mempool.revalBoundedVerdicts(), "the confirmed-set fast path finished");
    assertEquals(0, mempool.size());
    assertEquals(1, rec.removedCalls);
    assertEquals(0L, rec.numTxs.get(0));
    assertEquals(mempool.byteSize(), rec.bytes.get(0));
  }

  @Test
  void reAdmitEmitsAddedNotRemovedAtThePostBatchSize() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Transaction.Input b = new Transaction.Input(filled(32, 0x0B), 0);
    Mempool mempool = full(a, b);
    Mempool.Tx t1 = tx(List.of(a));
    Mempool.Tx t2 = tx(List.of(b));
    assertTrue(mempool.add(t1));
    assertTrue(mempool.add(t2));
    mempool.remove(List.of(t1.transaction().txId(), t2.transaction().txId()), 100);
    Recording rec = listen(mempool);

    int readmitted = mempool.reAdmitDrainedAbove(50);

    assertEquals(2, readmitted);
    assertEquals(2, mempool.size());
    assertEquals(0, rec.removedCalls, "re-admit is not a removal");
    assertEquals(1, rec.readmittedCalls, "one batch, not one callback per store");
    assertEquals(2, rec.ids.get(0).size());
    assertTrue(containsId(rec.ids.get(0), t1.transaction().txId()));
    assertTrue(containsId(rec.ids.get(0), t2.transaction().txId()));
    assertEquals(2L, rec.numTxs.get(0), "the batch total, not the intermediate count");
    assertEquals(mempool.byteSize(), rec.bytes.get(0));

    mempool.revalidate();
    assertEquals(0, rec.removedCalls, "a still-valid re-admit is not then reported as dropped");
    assertEquals(2, mempool.size());
  }

  @Test
  void reAdmitOfALandedTxEmitsNothing() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Map<Transaction.Input, UtxoEntry> live = base(a);
    Mempool mempool = fullOver(live);
    Mempool.Tx t = tx(List.of(a));
    assertTrue(mempool.add(t));
    mempool.remove(List.of(t.transaction().txId()), 100);
    live.remove(a);
    Recording rec = listen(mempool);

    assertEquals(0, mempool.reAdmitDrainedAbove(50));
    assertEquals(0, rec.readmittedCalls);
    assertEquals(0, rec.removedCalls);
    assertEquals(0, mempool.size());
  }

  @Test
  void shallowRollbackDoesNotReAdmit() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Mempool mempool = full(a);
    Mempool.Tx t = tx(List.of(a));
    assertTrue(mempool.add(t));
    mempool.remove(List.of(t.transaction().txId()), 100);
    Recording rec = listen(mempool);

    assertEquals(0, mempool.reAdmitDrainedAbove(150));
    assertEquals(0, rec.readmittedCalls);
    assertEquals(0, rec.removedCalls);
  }

  @Test
  void byteCapEvictionIsOneRemovalAtThePostEvictionSize() {
    Transaction.Input inA = new Transaction.Input(filled(32, 0x0A), 0);
    Transaction.Input inB = new Transaction.Input(filled(32, 0x0B), 0);
    byte[] txA = standaloneTx(inA, 1000);
    byte[] txB = standaloneTx(inB, 1000);
    Mempool mempool = Mempool.witnessesValid(txA.length);
    Recording rec = listen(mempool);

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txA));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txB));

    assertEquals(1, mempool.size());
    assertFalse(mempool.hasTx(Mempool.Tx.decode(txA).transaction().txId()));
    assertTrue(mempool.hasTx(Mempool.Tx.decode(txB).transaction().txId()));
    assertEquals(1, rec.removedCalls, "one batch for the evicted set, then the admit follows");
    assertEquals(0, rec.readmittedCalls);
    assertEquals(1, rec.ids.get(0).size());
    assertArrayEquals(Mempool.Tx.decode(txA).transaction().txId(), rec.ids.get(0).get(0));
    assertEquals(0L, rec.numTxs.get(0), "fired before the candidate is stored");
    assertEquals(0L, rec.bytes.get(0));
  }

  @Test
  void countCapEvictionIsOneRemoval() {
    Transaction.Input inA = new Transaction.Input(filled(32, 0x0A), 0);
    Transaction.Input inB = new Transaction.Input(filled(32, 0x0B), 0);
    Transaction.Input inC = new Transaction.Input(filled(32, 0x0C), 0);
    byte[] txA = standaloneTx(inA, 1000);
    byte[] txB = standaloneTx(inB, 1000);
    byte[] txC = standaloneTx(inC, 1000);
    Mempool relaxed = Mempool.witnessesValid(10L * txA.length);
    relaxed.setMaxTxCount(2);
    Recording relaxedRec = listen(relaxed);
    assertInstanceOf(Mempool.Accepted.class, relaxed.admit(txA));
    assertInstanceOf(Mempool.Accepted.class, relaxed.admit(txB));
    assertInstanceOf(Mempool.Accepted.class, relaxed.admit(txC));
    assertEquals(2, relaxed.size());
    assertFalse(relaxed.hasTx(Mempool.Tx.decode(txA).transaction().txId()));
    assertEquals(1, relaxedRec.removedCalls, "one batch for the shed victim");
    assertEquals(0, relaxedRec.readmittedCalls);
    assertEquals(1, relaxedRec.ids.get(0).size());
    assertArrayEquals(Mempool.Tx.decode(txA).transaction().txId(), relaxedRec.ids.get(0).get(0));
    assertEquals(1L, relaxedRec.numTxs.get(0), "post-shed size, before the candidate is stored");

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (Transaction.Input in : List.of(inA, inB, inC)) {
      utxo.put(in, UtxoEntry.ofCoin(1000));
    }
    Mempool full = new Mempool(utxo, null, -1, 10L * txA.length);
    full.setMaxTxCount(2);
    Recording fullRec = listen(full);
    assertInstanceOf(Mempool.Accepted.class, full.admit(txA));
    assertInstanceOf(Mempool.Accepted.class, full.admit(txB));
    assertInstanceOf(Mempool.Accepted.class, full.admit(txC));
    assertEquals(2, full.size());
    assertFalse(full.hasTx(Mempool.Tx.decode(txA).transaction().txId()));
    assertEquals(1, fullRec.removedCalls, "one batch for the shed victim");
    assertEquals(0, fullRec.readmittedCalls);
    assertEquals(1, fullRec.ids.get(0).size());
    assertArrayEquals(Mempool.Tx.decode(txA).transaction().txId(), fullRec.ids.get(0).get(0));
  }

  @Test
  void fullModeByteCapEvictionIsOneRemoval() {
    Transaction.Input inA = new Transaction.Input(filled(32, 0x0A), 0);
    Transaction.Input inB = new Transaction.Input(filled(32, 0x0B), 0);
    byte[] txA = standaloneTx(inA, 1000);
    byte[] txB = standaloneTx(inB, 1000);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(inA, UtxoEntry.ofCoin(1000));
    utxo.put(inB, UtxoEntry.ofCoin(1000));
    // A byte budget that holds exactly one of the two txs: admitting the second evicts the
    // first through the legacy decide-then-commit path.
    Mempool mempool = new Mempool(utxo, null, -1, txA.length);
    Recording rec = listen(mempool);

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txA));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txB));

    assertEquals(1, mempool.size());
    assertFalse(mempool.hasTx(Mempool.Tx.decode(txA).transaction().txId()));
    assertTrue(mempool.hasTx(Mempool.Tx.decode(txB).transaction().txId()));
    assertEquals(1, rec.removedCalls, "one batch for the evicted set at the post-admit size");
    assertEquals(0, rec.readmittedCalls);
    assertEquals(1, rec.ids.get(0).size());
    assertArrayEquals(Mempool.Tx.decode(txA).transaction().txId(), rec.ids.get(0).get(0));
    assertEquals(1L, rec.numTxs.get(0));
    assertEquals(mempool.byteSize(), rec.bytes.get(0));
  }

  @Test
  void rejectionIsNotARemoval() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    Recording rec = listen(mempool);

    assertInstanceOf(Mempool.Rejected.class, mempool.admit(new byte[] {0x01, 0x02}));

    assertEquals(0, mempool.size());
    assertEquals(0, rec.removedCalls);
    assertEquals(0, rec.readmittedCalls);
  }

  @Test
  void throwingListenerDoesNotBreakRemove() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Mempool mempool = full(a);
    Mempool.Tx t = tx(List.of(a));
    assertTrue(mempool.add(t));
    mempool.setCountTrace(
        new Mempool.MempoolCountTrace() {
          @Override
          public void removed(List<byte[]> txIds, long numTxs, long bytes) {
            throw new IllegalStateException("listener blew up");
          }
        });

    mempool.remove(List.of(t.transaction().txId()));

    assertEquals(0, mempool.size());
  }

  @Test
  void nullTraceAndDefaultAreNoOps() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Transaction.Input b = new Transaction.Input(filled(32, 0x0B), 0);
    Mempool mempool = full(a, b);
    Mempool.Tx t1 = tx(List.of(a));
    Mempool.Tx t2 = tx(List.of(b));
    assertTrue(mempool.add(t1));
    assertTrue(mempool.add(t2));

    mempool.remove(List.of(t1.transaction().txId()));
    assertEquals(1, mempool.size());

    Recording rec = listen(mempool);
    mempool.setCountTrace(null);
    mempool.remove(List.of(t2.transaction().txId()));
    assertEquals(0, rec.removedCalls);
    assertEquals(0, mempool.size());
  }

  private static Recording listen(Mempool mempool) {
    Recording rec = new Recording();
    mempool.setCountTrace(rec);
    return rec;
  }

  private static final class Recording implements Mempool.MempoolCountTrace {
    int removedCalls;
    int readmittedCalls;
    final List<List<byte[]>> ids = new ArrayList<>();
    final List<Long> numTxs = new ArrayList<>();
    final List<Long> bytes = new ArrayList<>();

    @Override
    public void removed(List<byte[]> txIds, long numTxs, long bytes) {
      removedCalls++;
      note(txIds, numTxs, bytes);
    }

    @Override
    public void readmitted(List<byte[]> txIds, long numTxs, long bytes) {
      readmittedCalls++;
      note(txIds, numTxs, bytes);
    }

    private void note(List<byte[]> txIds, long numTxs, long bytes) {
      ids.add(txIds);
      this.numTxs.add(numTxs);
      this.bytes.add(bytes);
    }
  }

  private static boolean containsId(List<byte[]> ids, byte[] want) {
    for (byte[] id : ids) {
      if (Arrays.equals(id, want)) {
        return true;
      }
    }
    return false;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] id(int n) {
    return Blake2b.hash256(new byte[] {(byte) n});
  }

  private static Transaction.Output out(long coin) {
    return new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(coin));
  }

  /** A tx spending {@code inputs}; its id is its body's hash, its size its CBOR length. */
  private static Mempool.Tx tx(List<Transaction.Input> inputs) {
    Transaction t = new Transaction(id(0), inputs, List.of(out(10_000_000)), 0);
    return MempoolTxs.of(t);
  }

  private static Map<Transaction.Input, UtxoEntry> base(Transaction.Input... inputs) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (Transaction.Input in : inputs) {
      utxo.put(in, UtxoEntry.ofCoin(10_000_000));
    }
    return utxo;
  }

  private static Mempool fullOver(Map<Transaction.Input, UtxoEntry> utxo) {
    return new Mempool(utxo, new ProtocolParams(0, 0), 0, 1 << 20);
  }

  private static Mempool full(Transaction.Input... inputs) {
    return fullOver(base(inputs));
  }

  private static byte[] standaloneTx(Transaction.Input input, long coin) {
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(input.txId())
            .writeUInt(input.index())
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(coin)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    byte[] rawWits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }
}
