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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Fix 2 (RCA {@code lode/research/consensus/2026-07-22-leios-sustained-load-tip-wedge.md} §6): a
 * hard tx-COUNT shed-cap on the mempool, additional to and independent of the byte cap. Under a
 * sustained flood the mempool reached 90,325 tx / ~20 MiB without ever tripping a 128 MiB byte cap,
 * so every {@code O(mempool)} admit/prune/revalidate pass grew unbounded with tx count. {@link
 * Mempool#setMaxTxCount} bounds it: when the held count would exceed the cap, {@link
 * Mempool#admit(byte[], boolean)} sheds the OLDEST <b>non-local</b> (relayed) transactions — never
 * a local-origin one (the operator's own N2C submission) — before storing the new candidate; if
 * only local transactions remain at the cap, the new admit is rejected instead.
 *
 * <p>Covers both mempool postures: relaxed (witness-only, {@link Mempool#witnessesValid}, the
 * {@code evictToFit}-adjacent path in {@code admitInternal}) and full-validation ({@link
 * Mempool#Mempool(Map, ProtocolParams, int, long)}, the {@link Mempool} internal {@code
 * admitWithEviction} scratch-overlay path) — the RCA's flood was full-validation ({@code full=true}
 * in the incident trace), but relaxed is the simpler harness for the shed-ordering assertions.
 *
 * <p>Tx universe mirrors {@link MempoolPool01ModelTest}: single-input/single-output, ada-only,
 * fee-0 (exact value conservation), spending a no-credential (Byron/bootstrap header {@code 0x80})
 * base output into a script-locked ({@code 0x10}) output — so a child chains onto a parent (or a
 * held tx spends a base input) with no vkey witness needed, keeping the test focused on the shed
 * policy rather than witness construction.
 */
final class MempoolTxCountCapTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A standalone Conway tx {@code [body, wits, true, null]} spending {@code input} (coin→coin) into
   * a no-credential (Byron/bootstrap header {@code 0x80}) output — spendable by a later admit()'d
   * child with no witness (mirrors {@link MempoolPool01ModelTest#stx}), so a chained candidate can
   * be constructed at the standalone-CBOR level.
   */
  private static byte[] standaloneTx(Transaction.Input input, long coin) {
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(input.txId())
            .writeUInt(input.index())
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(MempoolTxs.spenderAddress()) // spent later: the spender signs (F4)
            .writeUInt(1)
            .writeUInt(coin)
            .writeUInt(2) // fee
            .writeUInt(0)
            .toByteArray();
    byte[] wits = MempoolTxs.spenderWitnessSet(rawBody);
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(rawBody)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] txidOf(byte[] cbor) {
    return Mempool.Tx.decode(cbor).transaction().txId();
  }

  private static Map<Transaction.Input, UtxoEntry> baseWith(Transaction.Input... inputs) {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (Transaction.Input in : inputs) {
      base.put(in, UtxoEntry.ofCoin(1000));
    }
    return base;
  }

  // ---- Relaxed mode (witness-only) --------------------------------------------------------------

  @Test
  void countCapShedsOldestNonLocalToStayWithinN() {
    Transaction.Input inA = new Transaction.Input(filled(32, 0x0A), 0);
    Transaction.Input inB = new Transaction.Input(filled(32, 0x0B), 0);
    Transaction.Input inC = new Transaction.Input(filled(32, 0x0C), 0);
    byte[] txA = standaloneTx(inA, 1000);
    byte[] txB = standaloneTx(inB, 1000);
    byte[] txC = standaloneTx(inC, 1000);
    // Generous byte budget (well over 3 txs) so only the count cap can bind.
    Mempool mempool = Mempool.witnessesValid(10L * txA.length);
    mempool.setMaxTxCount(2);

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txA));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txB));
    assertEquals(2, mempool.size(), "at the cap, no shed yet");

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txC), "admitting a 3rd sheds to fit");
    assertEquals(2, mempool.size(), "held count never exceeds the tx-count cap");
    assertFalse(mempool.hasTx(txidOf(txA)), "the oldest tx was shed");
    assertTrue(mempool.hasTx(txidOf(txB)), "the 2nd-oldest survives");
    assertTrue(mempool.hasTx(txidOf(txC)), "the newly-admitted tx is held");
  }

  @Test
  void countCapNeverShedsLocalSkipsToOldestNonLocal() {
    Transaction.Input inLocal = new Transaction.Input(filled(32, 0x01), 0);
    Transaction.Input in1 = new Transaction.Input(filled(32, 0x02), 0);
    Transaction.Input in2 = new Transaction.Input(filled(32, 0x03), 0);
    Transaction.Input in3 = new Transaction.Input(filled(32, 0x04), 0);
    byte[] txLocal = standaloneTx(inLocal, 1000);
    byte[] tx1 = standaloneTx(in1, 1000);
    byte[] tx2 = standaloneTx(in2, 1000);
    byte[] tx3 = standaloneTx(in3, 1000);
    Mempool mempool = Mempool.witnessesValid(10L * txLocal.length);
    mempool.setMaxTxCount(3);

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txLocal, /* localOrigin= */ true));
    assertInstanceOf(
        Mempool.Accepted.class, mempool.admit(tx1, false)); // relayed, oldest non-local
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(tx2, false));
    assertEquals(3, mempool.size(), "at the cap: local, tx1, tx2");

    // A 4th (non-local) admit must shed tx1 (oldest NON-local) — never txLocal, even though
    // txLocal is chronologically the oldest entry of all.
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(tx3, false));
    assertEquals(3, mempool.size());
    assertTrue(mempool.hasTx(txidOf(txLocal)), "the local-origin tx is NEVER shed");
    assertFalse(mempool.hasTx(txidOf(tx1)), "the oldest NON-local tx is shed instead");
    assertTrue(mempool.hasTx(txidOf(tx2)), "the newer non-local survivor is kept");
    assertTrue(mempool.hasTx(txidOf(tx3)), "the newly-admitted tx is held");
  }

  @Test
  void countCapRejectsWhenOnlyLocalTxsRemainAtCap() {
    Transaction.Input inLocal1 = new Transaction.Input(filled(32, 0x01), 0);
    Transaction.Input inLocal2 = new Transaction.Input(filled(32, 0x02), 0);
    Transaction.Input inRelayed = new Transaction.Input(filled(32, 0x03), 0);
    byte[] txLocal1 = standaloneTx(inLocal1, 1000);
    byte[] txLocal2 = standaloneTx(inLocal2, 1000);
    byte[] txRelayed = standaloneTx(inRelayed, 1000);
    Mempool mempool = Mempool.witnessesValid(10L * txLocal1.length);
    mempool.setMaxTxCount(2);

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txLocal1, true));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txLocal2, true));
    assertEquals(2, mempool.size(), "the mempool holds N=2 local txs at the cap");

    Mempool.Result result = mempool.admit(txRelayed, false);
    assertInstanceOf(
        Mempool.Rejected.class,
        result,
        "a new non-local admit is rejected rather than evicting a local tx");
    assertTrue(
        ((Mempool.Rejected) result).reason().contains("tx-count budget exceeded"),
        ((Mempool.Rejected) result).reason());
    assertEquals(2, mempool.size(), "the mempool is unchanged — nothing was evicted");
    assertTrue(mempool.hasTx(txidOf(txLocal1)));
    assertTrue(mempool.hasTx(txidOf(txLocal2)));
    assertFalse(mempool.hasTx(txidOf(txRelayed)), "the rejected candidate was never stored");
  }

  @Test
  void unsetCountCapIsUnboundedByCount() {
    // Regression guard (Fix 2): with no setMaxTxCount call (the default), admission is bounded only
    // by the byte budget, exactly as before this change — 0 disables the count cap.
    Mempool mempool = Mempool.witnessesValid(1L << 20);
    for (int i = 0; i < 50; i++) {
      Transaction.Input in = new Transaction.Input(filled(32, i), 0);
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(in, 1000)));
    }
    assertEquals(50, mempool.size(), "no count cap ⇒ unbounded by tx count (byte cap only)");
  }

  @Test
  void byteCapBindsFirstWhenItIsTighterThanTheCountCap() {
    Transaction.Input inA = new Transaction.Input(filled(32, 0x0A), 0);
    Transaction.Input inB = new Transaction.Input(filled(32, 0x0B), 0);
    byte[] txA = standaloneTx(inA, 1000);
    byte[] txB = standaloneTx(inB, 1000);
    Mempool mempool = Mempool.witnessesValid(txA.length + Mempool.PER_TX_OVERHEAD); // byte budget holds exactly ONE tx
    mempool.setMaxTxCount(100); // count cap is generous — must not be what binds here

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txA));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txB), "byte pressure evicts txA");
    assertEquals(1, mempool.size(), "the byte cap bounds the mempool, not the count cap");
    assertTrue(mempool.hasTx(txidOf(txB)));
  }

  @Test
  void countCapBindsFirstWhenItIsTighterThanTheByteCap() {
    Transaction.Input inA = new Transaction.Input(filled(32, 0x0A), 0);
    Transaction.Input inB = new Transaction.Input(filled(32, 0x0B), 0);
    Transaction.Input inC = new Transaction.Input(filled(32, 0x0C), 0);
    byte[] txA = standaloneTx(inA, 1000);
    byte[] txB = standaloneTx(inB, 1000);
    byte[] txC = standaloneTx(inC, 1000);
    Mempool mempool = Mempool.witnessesValid(10L * txA.length); // byte budget holds many txs
    mempool.setMaxTxCount(2); // the tighter bound

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txA));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txB));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txC), "count pressure evicts txA");
    assertEquals(2, mempool.size(), "the count cap bounds the mempool, not the byte cap");
    assertFalse(mempool.hasTx(txidOf(txA)));
  }

  // ---- Full-validation mode (admitWithEviction's scratch-overlay eviction path) -----------------

  @Test
  void fullValidationCountCapShedsOldestNonLocal() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Transaction.Input b = new Transaction.Input(filled(32, 0x0B), 0);
    Transaction.Input c = new Transaction.Input(filled(32, 0x0C), 0);
    byte[] txA = standaloneTx(a, 1000);
    byte[] txB = standaloneTx(b, 1000);
    byte[] txC = standaloneTx(c, 1000);
    Mempool mempool = new Mempool(baseWith(a, b, c), null, -1, 10L * txA.length);
    mempool.setMaxTxCount(2);

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txA));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txB));
    assertEquals(2, mempool.size());

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txC));
    assertEquals(2, mempool.size(), "full-validation admission also honours the count cap");
    assertFalse(mempool.hasTx(txidOf(txA)), "the oldest tx was shed via admitWithEviction");
    assertTrue(mempool.hasTx(txidOf(txB)));
    assertTrue(mempool.hasTx(txidOf(txC)));
  }

  @Test
  void fullValidationCountCapRejectsWhenOnlyLocalTxsRemain() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Transaction.Input b = new Transaction.Input(filled(32, 0x0B), 0);
    Transaction.Input c = new Transaction.Input(filled(32, 0x0C), 0);
    byte[] txA = standaloneTx(a, 1000);
    byte[] txB = standaloneTx(b, 1000);
    byte[] txC = standaloneTx(c, 1000);
    Mempool mempool = new Mempool(baseWith(a, b, c), null, -1, 10L * txA.length);
    mempool.setMaxTxCount(2);

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txA, true));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txB, true));
    assertEquals(2, mempool.size(), "two local txs at the cap");

    Mempool.Result result = mempool.admit(txC, false);
    assertInstanceOf(
        Mempool.Rejected.class, result, "no non-local survivor to shed ⇒ reject, not evict-local");
    assertEquals(2, mempool.size());
    assertTrue(mempool.hasTx(txidOf(txA)));
    assertTrue(mempool.hasTx(txidOf(txB)));
  }

  @Test
  void fullValidationCountCapCascadeDropsDescendantOfAShedAncestor() {
    // POOL-01 (ii) applied to the count-cap shed: evicting a parent to make count room must also
    // cascade-drop its still-held child (the child's input no longer resolves), exactly as the
    // byte-cap eviction path already guarantees for the byte cap.
    Transaction.Input p = new Transaction.Input(filled(32, 0x01), 0);
    Transaction.Input s1 = new Transaction.Input(filled(32, 0x02), 0);
    Transaction.Input s2 = new Transaction.Input(filled(32, 0x03), 0);
    byte[] parentTx = standaloneTx(p, 1000);
    byte[] parentId = txidOf(parentTx);
    byte[] childTx =
        standaloneTx(new Transaction.Input(parentId, 0), 1000); // spends parent's output
    byte[] sibling1Tx = standaloneTx(s1, 1000);
    byte[] sibling2Tx = standaloneTx(s2, 1000);
    Mempool mempool = new Mempool(baseWith(p, s1, s2), null, -1, 20L * parentTx.length);
    mempool.setMaxTxCount(3);

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(parentTx));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(childTx)); // chains onto parentTx
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(sibling1Tx));
    assertEquals(3, mempool.size(), "at the cap: parent, child, sibling1");
    // The parent's output was consumed by the held child, so it no longer resolves; the CHAIN TIP
    // (the child's own produced output) does.
    assertFalse(
        mempool.resolvesInWorking(new Transaction.Input(parentId, 0)),
        "the parent's output is spent by the held child");
    assertTrue(
        mempool.resolvesInWorking(new Transaction.Input(txidOf(childTx), 0)),
        "the chain tip (child's output) is live");

    // A 4th admit sheds the oldest non-local — the parent — which cascade-drops the child too.
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(sibling2Tx));
    assertTrue(mempool.size() <= 3, "the cascade drop only shrinks further, never exceeds the cap");
    assertFalse(mempool.hasTx(parentId), "the parent was shed for the count cap");
    assertFalse(mempool.hasTx(txidOf(childTx)), "the child is cascade-dropped with its parent");
    assertTrue(mempool.hasTx(txidOf(sibling1Tx)), "the unrelated sibling survives");
    assertTrue(mempool.hasTx(txidOf(sibling2Tx)), "the newly-admitted tx is held");
    assertFalse(
        mempool.resolvesInWorking(new Transaction.Input(parentId, 0)),
        "the shed parent's output no longer lingers in the working overlay");
    assertTrue(mempool.resolvesInWorking(p), "the shed parent's spent input is freed on rebuild");
  }
}
