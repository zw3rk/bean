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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Plan item 3: the optimistic set and the no-speculate content rules (units). */
final class OptimisticSetTest {

  private static byte[] id(int n) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) 0x40);
    a[31] = (byte) n;
    return a;
  }

  private static String hex(Mempool.Tx tx) {
    return HexFormat.of().formatHex(tx.transaction().txId());
  }

  /** A tx with the given spend, reference and collateral inputs (txId, index 0) and extras. */
  private static Mempool.Tx tx(
      int salt, List<byte[]> spend, List<byte[]> refs, List<byte[]> collateral, int extraKey) {
    int keys =
        3 + (refs.isEmpty() ? 0 : 1) + (collateral.isEmpty() ? 0 : 1) + (extraKey < 0 ? 0 : 1);
    CborWriter w =
        new CborWriter().writeMapHeader(keys).writeUInt(0).writeArrayHeader(spend.size());
    for (byte[] in : spend) {
      w.writeArrayHeader(2).writeBytes(in).writeUInt(0);
    }
    w.writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0))
        .writeUInt(1)
        .writeUInt(5_000L + salt)
        .writeUInt(2)
        .writeUInt(0);
    if (!refs.isEmpty()) {
      w.writeUInt(18).writeArrayHeader(refs.size());
      for (byte[] in : refs) {
        w.writeArrayHeader(2).writeBytes(in).writeUInt(0);
      }
    }
    if (!collateral.isEmpty()) {
      w.writeUInt(13).writeArrayHeader(collateral.size());
      for (byte[] in : collateral) {
        w.writeArrayHeader(2).writeBytes(in).writeUInt(0);
      }
    }
    if (extraKey == 5) {
      w.writeUInt(5).writeMapHeader(1).writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0)).writeUInt(1);
    } else if (extraKey == 22) {
      w.writeUInt(22).writeUInt(1);
    } else if (extraKey == 4) {
      w.writeUInt(4)
          .writeArrayHeader(1)
          .writeArrayHeader(2)
          .writeUInt(0)
          .writeArrayHeader(2)
          .writeUInt(0)
          .writeBytes(new byte[28]);
    }
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    return Mempool.Tx.decode(
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(w.toByteArray())
            .writeEncoded(wits)
            .writeBool(true)
            .writeNull()
            .toByteArray());
  }

  private static Mempool.Tx plain(int salt, byte[] input) {
    return tx(salt, List.of(input), List.of(), List.of(), -1);
  }

  @Test
  void aTransactionOfHIsNotACandidateButStaysAnAncestor() {
    Mempool.Tx a = plain(1, id(1));
    Mempool.Tx b = plain(2, id(2));
    OptimisticSet.Result r = OptimisticSet.compute(List.of(a, b), List.of(a));
    assertTrue(r.excluded().contains(hex(a)));
    assertTrue(r.included().contains(hex(a)));
    assertFalse(r.excluded().contains(hex(b)));
  }

  @Test
  void spendReferenceAndCollateralConflictsAreEachRemoved() {
    byte[] consumed = id(9);
    Mempool.Tx h = plain(0, consumed);
    Mempool.Tx spends = plain(1, consumed);
    Mempool.Tx references = tx(2, List.of(id(2)), List.of(consumed), List.of(), -1);
    Mempool.Tx collateralises = tx(3, List.of(id(3)), List.of(), List.of(consumed), -1);
    Mempool.Tx unrelated = plain(4, id(4));
    OptimisticSet.Result r =
        OptimisticSet.compute(List.of(spends, references, collateralises, unrelated), List.of(h));
    assertTrue(r.excluded().contains(hex(spends)), "spend conflict");
    assertTrue(r.excluded().contains(hex(references)), "reference input H consumes");
    assertTrue(r.excluded().contains(hex(collateralises)), "collateral conflict");
    assertFalse(r.excluded().contains(hex(unrelated)));
    assertEquals(3, r.conflictRemoved());
  }

  @Test
  void hCollateralOfAPhase2InvalidTxIsConsumedToo() {
    byte[] collateralInput = id(8);
    Mempool.Tx h = tx(0, List.of(id(7)), List.of(), List.of(collateralInput), -1);
    Mempool.Tx spendsIt = plain(1, collateralInput);
    OptimisticSet.Result r = OptimisticSet.compute(List.of(spendsIt), List.of(h));
    assertTrue(r.excluded().contains(hex(spendsIt)));
  }

  @Test
  void aDescendantOfAConflictRemovedTxIsRemoved_aDescendantOfAnHIncludedTxIsKept() {
    byte[] consumed = id(9);
    Mempool.Tx h = plain(0, consumed);
    Mempool.Tx conflicted = plain(1, consumed);
    Mempool.Tx childOfConflicted = plain(2, conflicted.transaction().txId());
    Mempool.Tx grandchild = plain(3, childOfConflicted.transaction().txId());
    Mempool.Tx parentInH = plain(4, id(4));
    Mempool.Tx childOfIncluded = plain(5, parentInH.transaction().txId());
    OptimisticSet.Result r =
        OptimisticSet.compute(
            // the child precedes its parent: the fixpoint must not depend on order
            List.of(grandchild, childOfConflicted, conflicted, childOfIncluded, parentInH),
            List.of(h, parentInH));
    assertTrue(r.excluded().contains(hex(conflicted)));
    assertTrue(r.excluded().contains(hex(childOfConflicted)));
    assertTrue(r.excluded().contains(hex(grandchild)));
    assertTrue(r.excluded().contains(hex(parentInH)), "H's own tx");
    assertFalse(
        r.excluded().contains(hex(childOfIncluded)),
        "its parent's outputs exist on chain once H is adopted");
  }

  @Test
  void rebaseOntoAPlainClosureIsTheOptimisticSet() {
    // The EB of a certifying RB: the closure's own tx leaves (its child stays, its outputs exist
    // once the closure applies), an input conflict and its child leave, a stateful held tx stays
    // because a plain closure changes no state beyond the UTxO.
    byte[] consumed = id(9);
    Mempool.Tx inClosure = plain(0, id(1));
    Mempool.Tx closureOnly = plain(1, consumed);
    Mempool.Tx childOfClosure = plain(2, inClosure.transaction().txId());
    Mempool.Tx conflicted = plain(3, consumed);
    Mempool.Tx childOfConflicted = plain(4, conflicted.transaction().txId());
    Mempool.Tx withdraws = tx(5, List.of(id(5)), List.of(), List.of(), 5);
    OptimisticSet.Result r =
        OptimisticSet.rebaseOnto(
            List.of(inClosure, childOfClosure, conflicted, childOfConflicted, withdraws),
            List.of(inClosure, closureOnly));
    assertTrue(r.excluded().contains(hex(inClosure)), "already applied by the closure");
    assertTrue(r.included().contains(hex(inClosure)));
    assertFalse(r.excluded().contains(hex(childOfClosure)));
    assertTrue(r.excluded().contains(hex(conflicted)));
    assertTrue(r.excluded().contains(hex(childOfConflicted)));
    assertFalse(r.excluded().contains(hex(withdraws)), "a plain closure touches no account");
  }

  /** A distinct 32-byte input id for any {@code n} (the {@link #id} family has only 256). */
  private static byte[] wide(int n) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) 0x51);
    a[28] = (byte) (n >>> 24);
    a[29] = (byte) (n >>> 16);
    a[30] = (byte) (n >>> 8);
    a[31] = (byte) n;
    return a;
  }

  /** The fastest of {@code runs} rebases, in nanoseconds (the first ones warm the JIT). */
  private static long fastestRebase(List<Mempool.Tx> held, List<Mempool.Tx> closure, int runs) {
    long best = Long.MAX_VALUE;
    for (int i = 0; i < runs; i++) {
      long t0 = System.nanoTime();
      OptimisticSet.rebaseOnto(held, closure);
      best = Math.min(best, System.nanoTime() - t0);
    }
    return best;
  }

  /**
   * Regression (darwin-2, 2026-11-03): the certifying RB's rebase took 108-712 ms, in proportion to
   * the certified closure, because the per-held-tx shared-id test ({@code Collections.disjoint(ids,
   * hIds)}) iterated H's whole id set. Positive: over 20,000 held transactions the closure's own
   * transactions are included, their children kept, and a 4,000-tx closure costs about what a 40-tx
   * one does (it was ~100x). Negative: an input conflict with the closure, and its child, still
   * leave.
   */
  @Test
  void rebaseOntoALargeClosureIsLinearAndStillRemovesConflicts() {
    final int heldCount = 20_000;
    List<Mempool.Tx> held = new java.util.ArrayList<>(heldCount + 2);
    for (int i = 0; i < heldCount; i++) {
      // One in ten spends output 0 of the previous held transaction (the flood's chains).
      byte[] input = i % 10 == 9 ? held.get(i - 1).transaction().txId() : wide(i);
      held.add(plain(i, input));
    }
    byte[] consumedByClosure = wide(1_000_000);
    Mempool.Tx closureOnly = plain(-1, consumedByClosure);
    Mempool.Tx conflicted = plain(heldCount, consumedByClosure);
    Mempool.Tx childOfConflicted = plain(heldCount + 1, conflicted.transaction().txId());
    held.add(conflicted);
    held.add(childOfConflicted);
    List<Mempool.Tx> big = new java.util.ArrayList<>(held.subList(0, 3_999));
    big.add(closureOnly);
    List<Mempool.Tx> small = new java.util.ArrayList<>(held.subList(0, 40));
    small.add(closureOnly);

    OptimisticSet.Result r = OptimisticSet.rebaseOnto(held, big);
    assertEquals(3_999, r.included().size(), "the closure's held transactions are its own");
    assertTrue(r.excluded().contains(hex(held.get(3_998))));
    assertFalse(r.excluded().contains(hex(held.get(3_999))), "a child of the closure stays");
    assertFalse(r.excluded().contains(hex(held.get(4_001))), "an unrelated tx stays");
    assertTrue(r.excluded().contains(hex(conflicted)), "an input conflict with the closure");
    assertTrue(r.excluded().contains(hex(childOfConflicted)), "and its descendant");
    assertEquals(1, r.conflictRemoved());
    assertEquals(4_001, r.excluded().size());

    long smallNanos = fastestRebase(held, small, 5);
    long bigNanos = fastestRebase(held, big, 5);
    assertTrue(
        bigNanos < 4 * smallNanos + 20_000_000L,
        String.format(
            "a 4,000-tx closure took %.1f ms vs %.1f ms for a 40-tx one: the rebase is not linear",
            bigNanos / 1e6, smallNanos / 1e6));
  }

  @Test
  void rebaseOntoAStatefulClosureAlsoRemovesStatefulHeldTxsAndTheirDescendants() {
    Mempool.Tx closureWithdraws = tx(0, List.of(id(1)), List.of(), List.of(), 5);
    Mempool.Tx certifies = tx(1, List.of(id(2)), List.of(), List.of(), 4);
    Mempool.Tx childOfCertifies = plain(2, certifies.transaction().txId());
    Mempool.Tx plainHeld = plain(3, id(3));
    OptimisticSet.Result r =
        OptimisticSet.rebaseOnto(
            List.of(childOfCertifies, certifies, plainHeld), List.of(closureWithdraws));
    assertTrue(r.excluded().contains(hex(certifies)), "state the closure may have changed");
    assertTrue(r.excluded().contains(hex(childOfCertifies)));
    assertFalse(r.excluded().contains(hex(plainHeld)));
    assertEquals(1, r.conflictRemoved());
  }

  /** A plain tx whose top-level body also carries Dijkstra key 26 (account balance intervals). */
  private static Mempool.Tx withBalanceInterval(int salt, byte[] input) {
    Mempool.Tx p = plain(salt, input);
    byte[] raw = p.rawBody();
    com.zw3rk.bean.cbor.CborReader r =
        new com.zw3rk.bean.cbor.CborReader(java.lang.foreign.MemorySegment.ofArray(raw));
    long n = r.readMapHeader();
    CborWriter w = new CborWriter().writeMapHeader(n + 1);
    for (long i = 0; i < n; i++) {
      w.writeUInt(r.readUInt());
      w.writeEncoded(r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
    }
    w.writeUInt(26).writeMapHeader(0);
    return new Mempool.Tx(
        p.transaction(), p.witnessSet(), w.toByteArray(), null, null, null, true, 100);
  }

  @Test
  void rebaseOntoAStatefulClosureAlsoRemovesAHeldTxWithOnlyABalanceInterval() {
    // Review item 3: key 26/27 intervals are judged against the account balances a closure's
    // withdrawals and deposits move; Mempool.touchesPassState sees them, noSpeculateReason did not.
    Mempool.Tx interval = withBalanceInterval(1, id(1));
    assertTrue(Mempool.touchesPassState(interval), "fixture: the interval is pass state");
    assertNull(OptimisticSet.noSpeculateReason(List.of(interval)), "fixture: no other content");
    Mempool.Tx closureWithdraws = tx(0, List.of(id(2)), List.of(), List.of(), 5);

    assertTrue(
        OptimisticSet.rebaseOnto(List.of(interval), List.of(closureWithdraws))
            .excluded()
            .contains(hex(interval)),
        "a stateful closure removes it");
    assertFalse(
        OptimisticSet.rebaseOnto(List.of(interval), List.of(plain(3, id(3))))
            .excluded()
            .contains(hex(interval)),
        "control: a plain closure keeps it");
  }

  /** A batch: top level {@code top}, with {@code sub} as a sub-transaction level. */
  private static Mempool.Tx batch(Mempool.Tx top, Mempool.Tx sub) {
    return new Mempool.Tx(
        top.transaction(),
        top.witnessSet(),
        top.rawBody(),
        null,
        null,
        null,
        true,
        100,
        null,
        List.of(
            TxLevelProjection.TxLevel.of(top.transaction()),
            TxLevelProjection.TxLevel.of(sub.transaction())));
  }

  @Test
  void aHeldBatchSharingOnlyASubTransactionWithHIsAConflictNotHsOwn() {
    // Review item 4: two batchers wrap the same sub-tx S. H carries T1 ⊃ S; the held T2 ⊃ S is not
    // H's (another top-level id), and S is spent once H applies, so T2 and its child leave.
    Mempool.Tx s = plain(0, id(1));
    Mempool.Tx t1 = batch(plain(1, id(2)), s);
    Mempool.Tx t2 = batch(plain(2, id(3)), s);
    Mempool.Tx childOfT2 = plain(3, t2.transaction().txId());
    for (boolean rebase : new boolean[] {false, true}) {
      OptimisticSet.Result r =
          rebase
              ? OptimisticSet.rebaseOnto(List.of(t2, childOfT2), List.of(t1))
              : OptimisticSet.compute(List.of(t2, childOfT2), List.of(t1));
      assertTrue(r.excluded().contains(hex(t2)), "the shared sub-tx conflicts");
      assertFalse(r.included().contains(hex(t2)), "T2 is not H's own transaction");
      assertTrue(r.excluded().contains(hex(childOfT2)), "its child leaves with it");
      assertEquals(1, r.conflictRemoved());
    }
  }

  /** {@code tx} as H carries it with {@code is_valid = false}. */
  private static Mempool.Tx invalid(Mempool.Tx tx) {
    return new Mempool.Tx(
        tx.transaction(), tx.witnessSet(), tx.rawBody(), null, null, null, false, 100);
  }

  @Test
  void aPhase2InvalidHTxConsumesItsCollateralOnlyAndProducesNoRegularOutputs() {
    // Review item 5: an is_valid=false transaction of H (a closure entry) spends its collateral,
    // not its inputs, and creates no regular outputs.
    byte[] spendInput = id(1);
    byte[] collateralInput = id(2);
    Mempool.Tx hHeld = tx(0, List.of(spendInput), List.of(), List.of(collateralInput), -1);
    Mempool.Tx spendsTheSpendInput = plain(1, spendInput);
    Mempool.Tx spendsTheCollateral = plain(2, collateralInput);
    Mempool.Tx childOfH = plain(3, hHeld.transaction().txId());
    for (boolean rebase : new boolean[] {false, true}) {
      List<Mempool.Tx> held = List.of(hHeld, spendsTheSpendInput, spendsTheCollateral, childOfH);
      List<Mempool.Tx> h = List.of(invalid(hHeld));
      OptimisticSet.Result r =
          rebase ? OptimisticSet.rebaseOnto(held, h) : OptimisticSet.compute(held, h);
      assertTrue(r.included().contains(hex(hHeld)), "still H's own transaction");
      assertFalse(r.excluded().contains(hex(spendsTheSpendInput)), "its spend input stays");
      assertTrue(r.excluded().contains(hex(spendsTheCollateral)), "its collateral is consumed");
      assertTrue(r.excluded().contains(hex(childOfH)), "its regular output never exists");
    }
  }

  @Test
  void eachContentKindIsNamedAndPlainContentIsSpeculable() {
    assertNull(OptimisticSet.noSpeculateReason(List.of(plain(1, id(1)))));
    assertEquals(
        "h-withdrawals",
        OptimisticSet.noSpeculateReason(List.of(tx(1, List.of(id(1)), List.of(), List.of(), 5))));
    assertEquals(
        "h-donation",
        OptimisticSet.noSpeculateReason(List.of(tx(1, List.of(id(1)), List.of(), List.of(), 22))));
    assertEquals(
        "h-certificates",
        OptimisticSet.noSpeculateReason(List.of(tx(1, List.of(id(1)), List.of(), List.of(), 4))));
    // the first offender in a mixed block decides
    assertEquals(
        "h-donation",
        OptimisticSet.noSpeculateReason(
            List.of(plain(2, id(2)), tx(1, List.of(id(1)), List.of(), List.of(), 22))));
  }
}
