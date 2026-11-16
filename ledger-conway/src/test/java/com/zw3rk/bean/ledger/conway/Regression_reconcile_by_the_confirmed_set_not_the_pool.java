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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * <b>R7 — reconcile by the CONFIRMED SET, not the pool ({@code
 * -Dcardano.bean.mempool.reval.confirmedSet}): an adopted block that confirms held transactions
 * removes exactly those, in time bounded by the confirmed set rather than the mempool.</b>
 *
 * <p>Why: R1's no-op detector requires a block confirming <b>nothing held</b> — "a foreign block".
 * Measured on the 2026-09-01 leios producer, R1 was armed and sound ({@code shadowDiv=0}) and yet
 * {@code noopVerdicts} froze at 8 across 31 consecutive full passes, because when this node is the
 * network's transaction source essentially every block confirms held transactions. The O(pool)
 * rebuild then runs every block: {@code REVALIDATE(incremental) kept=10000 dropped=0} — a full
 * rescan that drops nothing. At depth 10 000 that pass is 2.8–4.5 s, wider than the 4 s Leios vote
 * window, which is the measured cause of the signing ceiling (378 forge-blind windows across 354
 * blocks at depth 10 000; 0 across 49 blocks at depth 0).
 *
 * <p>Soundness: the overlay's base is the LIVE view and the block is already folded into it, so a
 * confirmed transaction's overlay contribution is now redundant with the base — erasing it leaves
 * exactly what a fresh replay would build. The three refusals are load-bearing and each has a test
 * below; the most important is that a <b>confirmed</b> parent's dependents stay VALID (its output
 * is on chain), which is the opposite of I6 eviction, where they must be swept.
 *
 * <p><b>THIS SUITE PASSES AND THE PATH IS STILL UNSOUND.</b> Armed in production on 2026-09-01
 * with {@code reval.shadow=20}, it produced {@code shadowDiv=1} — the full pass disagreed with a
 * bounded verdict on a shape none of these tests, including the 40-round randomised matrix below,
 * generates. It was disarmed at 23:49Z and must not be re-armed until that counterexample is
 * found and covered here. It also showed no benefit at matched depth (1.06 windows/block, p50
 * 4729 ms, versus 1.07 and 4484 ms without it).
 *
 * <p>The gap is a lesson about this suite, not just about the path: every case here is built from
 * {@code standaloneTx}, so the matrix randomises COUNTS but never SHAPES — no multi-input, no
 * multi-output, no intra-block parent/child, no repeated id. A counterexample hunt should start
 * there.
 *
 * <p>Default OFF: today's behaviour byte-for-byte.
 */
final class Regression_reconcile_by_the_confirmed_set_not_the_pool {

  private static final long COIN = 2_000_000L;

  // ---- the heart of the fix: a confirming block costs the confirmed set, not the pool ----------

  @Test
  @DisplayName("(-) armed: a block confirming held txs removes exactly them, with NO full pass")
  void aConfirmingBlockRemovesExactlyTheConfirmedSet() {
    Map<Transaction.Input, UtxoEntry> base = seededBase(64);
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setReconcileConfirmedSet(true);
    mempool.setCurrentSlot(10);

    List<byte[]> held = new ArrayList<>();
    for (int i = 0; i < 12; i++) {
      byte[] tx = standaloneTx(input(i));
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(tx));
      held.add(tx);
    }
    assertEquals(12, mempool.size());

    // A block confirms three held txs — the case R1 must decline.
    List<byte[]> confirmed = List.of(txidOf(held.get(0)), txidOf(held.get(1)), txidOf(held.get(2)));
    List<Transaction.Input> spends =
        List.of(
            new Transaction.Input(input(0), 0),
            new Transaction.Input(input(1), 0),
            new Transaction.Input(input(2), 0));
    long passesBefore = mempool.revalidationPasses();
    long boundedBefore = mempool.revalBoundedVerdicts();
    applyBlockToBase(base, input(80), spends);
    mempool.pruneConfirmed(confirmed, spends, 11);

    assertEquals(
        passesBefore,
        mempool.revalidationPasses(),
        "the O(pool) rebuild must NOT run — this is the whole point (kept=10000 dropped=0)");
    assertEquals(boundedBefore + 1, mempool.revalBoundedVerdicts(), "a bounded verdict is counted");
    assertEquals(9, mempool.size(), "exactly the three confirmed txs are gone");
    // Judged at the successor of the new tip (tip+1, OWNER 2026-11-02).
    assertEquals(12, mempool.currentSlot(), "the validity-interval clock still advances");
    for (int i = 0; i < 3; i++) {
      assertFalse(mempool.hasTx(txidOf(held.get(i))), "confirmed tx " + i + " was removed");
    }
    for (int i = 3; i < 12; i++) {
      assertTrue(mempool.hasTx(txidOf(held.get(i))), "survivor " + i + " is untouched");
    }
  }

  @Test
  @DisplayName("(+) the surviving overlay still matches a full rebuild, key for key")
  void theBoundedUndoLeavesTheSameVisibleStateAsAFullPass() {
    List<Transaction.Input> probes = new ArrayList<>();
    for (int i = 0; i < 40; i++) {
      probes.add(new Transaction.Input(input(i), 0));
    }

    // Two identical mempools; one reconciles bounded, the other through the full pass.
    Map<Transaction.Input, UtxoEntry> baseA = seededBase(64);
    Map<Transaction.Input, UtxoEntry> baseB = seededBase(64);
    Mempool bounded = new Mempool(baseA, null, -1, 1 << 20);
    Mempool full = new Mempool(baseB, null, -1, 1 << 20);
    bounded.setReconcileConfirmedSet(true);
    bounded.setCurrentSlot(10);
    full.setCurrentSlot(10);
    for (int i = 0; i < 12; i++) {
      byte[] tx = standaloneTx(input(i));
      assertInstanceOf(Mempool.Accepted.class, bounded.admit(tx));
      assertInstanceOf(Mempool.Accepted.class, full.admit(tx));
    }

    List<byte[]> confirmed = new ArrayList<>();
    List<Transaction.Input> spends = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      confirmed.add(txidOf(standaloneTx(input(i))));
      spends.add(new Transaction.Input(input(i), 0));
    }
    applyBlockToBase(baseA, input(81), spends);
    applyBlockToBase(baseB, input(81), spends);
    bounded.pruneConfirmed(confirmed, spends, 11);
    full.pruneConfirmed(confirmed, spends, 11); // detector off => full pass

    assertEquals(full.size(), bounded.size(), "same held-set size");
    for (Transaction.Input probe : probes) {
      assertEquals(
          full.resolvesInWorking(probe),
          bounded.resolvesInWorking(probe),
          "working view diverged at " + probe);
    }
    for (Transaction.Input probe : spends) {
      assertFalse(bounded.resolvesInWorking(probe), "the block's spend stays spent: " + probe);
    }
    assertTrue(
        bounded.resolvesInWorking(new Transaction.Input(input(81), 0)),
        "the block's produced output is visible through the un-rebuilt overlay");
  }

  // ---- the three refusals, each load-bearing --------------------------------------------------

  @Test
  @DisplayName("(+) refusal 1: a held reader of a confirmed tx's output forces the full pass")
  void aHeldReaderOfAConfirmedOutputForcesTheFullPass() {
    Map<Transaction.Input, UtxoEntry> base = seededBase(64);
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setReconcileConfirmedSet(true);
    mempool.setCurrentSlot(10);

    byte[] parent = standaloneTx(input(0));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(parent));
    byte[] child = standaloneTx(txidOf(parent)); // spends the parent's output 0
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(child));

    long passesBefore = mempool.revalidationPasses();
    long boundedBefore = mempool.revalBoundedVerdicts();
    List<Transaction.Input> spends = List.of(new Transaction.Input(input(0), 0));
    applyBlockToBase(base, txidOf(parent), spends);
    mempool.pruneConfirmed(List.of(txidOf(parent)), spends, 11);

    assertEquals(
        boundedBefore,
        mempool.revalBoundedVerdicts(),
        "the bounded path must REFUSE: a confirmed parent's dependents stay valid (its output is on"
            + " chain), the opposite of I6 eviction — sweeping them would drop good transactions");
    assertEquals(passesBefore + 1, mempool.revalidationPasses(), "the full pass ran instead");
    assertFalse(mempool.hasTx(txidOf(parent)), "the confirmed parent is drained");
    assertTrue(mempool.hasTx(txidOf(child)), "the child SURVIVES — its input is now on chain");
  }

  @Test
  @DisplayName("(+) refusal 2: a block-spent input a held tx reads forces the full pass")
  void aBlockSpendOfAHeldReadForcesTheFullPass() {
    Map<Transaction.Input, UtxoEntry> base = seededBase(64);
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setReconcileConfirmedSet(true);
    mempool.setCurrentSlot(10);
    byte[] a = standaloneTx(input(0));
    byte[] b = standaloneTx(input(1));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(a));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(b));

    long boundedBefore = mempool.revalBoundedVerdicts();
    // The block confirms a, and independently spends the input b reads (a double-spend of b).
    List<Transaction.Input> spends =
        List.of(new Transaction.Input(input(0), 0), new Transaction.Input(input(1), 0));
    applyBlockToBase(base, input(82), spends);
    mempool.pruneConfirmed(List.of(txidOf(a)), spends, 11);

    assertEquals(
        boundedBefore,
        mempool.revalBoundedVerdicts(),
        "must refuse: b is now BadInputsUTxO and needs EVICTION undo semantics, not these");
    assertFalse(mempool.hasTx(txidOf(a)), "a was confirmed");
    assertFalse(mempool.hasTx(txidOf(b)), "b was double-spent by the block and must be dropped");
  }

  @Test
  @DisplayName("(+) refusal 3: an expiring validity bound forces the full pass")
  void anExpiringBoundForcesTheFullPass() {
    Map<Transaction.Input, UtxoEntry> base = seededBase(64);
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setReconcileConfirmedSet(true);
    mempool.setCurrentSlot(10);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(0))));
    // A survivor that expires exactly at the slot the confirming block's tip judges at (11 + 1).
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(1), -1, 12)));

    long boundedBefore = mempool.revalBoundedVerdicts();
    List<Transaction.Input> spends = List.of(new Transaction.Input(input(0), 0));
    applyBlockToBase(base, input(83), spends);
    mempool.pruneConfirmed(List.of(txidOf(standaloneTx(input(0)))), spends, 11);

    assertEquals(
        boundedBefore,
        mempool.revalBoundedVerdicts(),
        "must refuse: a held tx's invalid_hereafter trips at this slot — the full pass owns TTL");
    assertFalse(mempool.hasTx(txidOf(standaloneTx(input(1), -1, 12))), "the expired tx is dropped");
  }

  // ---- default off, and the counters still partition every call --------------------------------

  @Test
  @DisplayName("(-) default off: the full pass runs — today's behaviour byte-for-byte")
  void defaultsOff() {
    Map<Transaction.Input, UtxoEntry> base = seededBase(64);
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setCurrentSlot(10);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(0))));

    long passesBefore = mempool.revalidationPasses();
    List<Transaction.Input> spends = List.of(new Transaction.Input(input(0), 0));
    applyBlockToBase(base, input(84), spends);
    mempool.pruneConfirmed(List.of(txidOf(standaloneTx(input(0)))), spends, 11);

    assertEquals(passesBefore + 1, mempool.revalidationPasses(), "default OFF: full pass runs");
    assertEquals(0, mempool.revalBoundedVerdicts(), "no bounded verdict without the flag");
  }

  @Test
  @DisplayName("(+) shadow verify agrees across a randomised block/pool matrix — shadowDiv stays 0")
  void shadowVerifyAgreesAcrossARandomisedMatrix() {
    Random rnd = new Random(20260902L);
    for (int round = 0; round < 40; round++) {
      Map<Transaction.Input, UtxoEntry> base = seededBase(64);
      Mempool mempool = new Mempool(base, null, -1, 1 << 20);
      mempool.setReconcileConfirmedSet(true);
      mempool.setRevalShadowEvery(1); // shadow EVERY bounded verdict
      mempool.setCurrentSlot(10);

      int n = 2 + rnd.nextInt(8);
      List<byte[]> held = new ArrayList<>();
      for (int i = 0; i < n; i++) {
        byte[] tx = standaloneTx(input(i));
        if (mempool.admit(tx) instanceof Mempool.Accepted) {
          held.add(tx);
        }
      }
      if (held.isEmpty()) {
        continue;
      }
      int k = 1 + rnd.nextInt(held.size());
      List<byte[]> confirmed = new ArrayList<>();
      List<Transaction.Input> spends = new ArrayList<>();
      for (int i = 0; i < k; i++) {
        confirmed.add(txidOf(held.get(i)));
        spends.add(new Transaction.Input(input(i), 0));
      }
      applyBlockToBase(base, input(50 + round % 20), spends);
      mempool.pruneConfirmed(confirmed, spends, 11);

      assertEquals(
          0,
          mempool.revalShadowDivergences(),
          "round " + round + ": the bounded path left work the full pass then had to do");
      assertEquals(held.size() - k, mempool.size(), "round " + round + ": exact removal");
    }
  }

  @Test
  @DisplayName("(+) every pruneConfirmed advances exactly one of {passes, noop, bounded}")
  void theCountersPartitionEveryReconciliation() {
    Map<Transaction.Input, UtxoEntry> base = seededBase(64);
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setReconcileConfirmedSet(true);
    mempool.setRevalNoopDetector(true);
    mempool.setRevalShadowEvery(0);
    mempool.setCurrentSlot(10);
    for (int i = 0; i < 6; i++) {
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(i))));
    }

    long slot = 11;
    for (int round = 0; round < 6; round++) {
      long p = mempool.revalidationPasses();
      long nv = mempool.revalNoopVerdicts();
      long bv = mempool.revalBoundedVerdicts();

      if (round % 2 == 0 && round / 2 < 3) {
        // Confirms a held tx => bounded.
        int i = round / 2;
        List<Transaction.Input> spends = List.of(new Transaction.Input(input(i), 0));
        applyBlockToBase(base, input(60 + round), spends);
        mempool.pruneConfirmed(List.of(txidOf(standaloneTx(input(i)))), spends, slot++);
      } else {
        // A foreign block => no-op.
        Transaction.Input foreign = new Transaction.Input(input(20 + round), 0);
        applyBlockToBase(base, input(70 + round), List.of(foreign));
        mempool.pruneConfirmed(List.of(input(70 + round)), List.of(foreign), slot++);
      }

      long advanced =
          (mempool.revalidationPasses() - p)
              + (mempool.revalNoopVerdicts() - nv)
              + (mempool.revalBoundedVerdicts() - bv);
      assertEquals(1, advanced, "round " + round + ": exactly one counter must advance");
    }
    assertEquals(0, mempool.revalShadowDivergences(), "shadowDiv must stay 0");
  }

  // ---- helpers ---------------------------------------------------------------------------------

  private static Map<Transaction.Input, UtxoEntry> seededBase(int n) {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (int i = 0; i < n; i++) {
      base.put(new Transaction.Input(input(i), 0), UtxoEntry.ofCoin(COIN));
    }
    for (int i = 10; i < 120; i++) {
      base.put(new Transaction.Input(input(i), 0), UtxoEntry.ofCoin(COIN));
    }
    return base;
  }

  /** Simulate the UTxO fold of one adopted block: remove its spends, add its produced output. */
  private static void applyBlockToBase(
      Map<Transaction.Input, UtxoEntry> base, byte[] blockTxId, List<Transaction.Input> spends) {
    for (Transaction.Input spent : spends) {
      base.remove(spent);
    }
    base.put(new Transaction.Input(blockTxId, 0), UtxoEntry.ofCoin(COIN));
  }

  private static byte[] txidOf(byte[] cbor) {
    return Mempool.Tx.decode(cbor).transaction().txId();
  }

  private static byte[] input(int i) {
    byte[] id = new byte[32];
    id[0] = (byte) i;
    id[1] = (byte) (i >> 8);
    id[2] = (byte) (i >> 16);
    return id;
  }

  private static byte[] standaloneTx(byte[] inputId) {
    return standaloneTx(inputId, -1, -1);
  }

  private static byte[] standaloneTx(byte[] inputId, long invalidBefore, long invalidHereafter) {
    int keys = 3 + (invalidHereafter >= 0 ? 1 : 0) + (invalidBefore >= 0 ? 1 : 0);
    CborWriter w =
        new CborWriter()
            .writeMapHeader(keys)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(MempoolTxs.spenderAddress()) // spent later: the spender signs (F4)
            .writeUInt(1)
            .writeUInt(COIN)
            .writeUInt(2)
            .writeUInt(0);
    if (invalidHereafter >= 0) {
      w.writeUInt(3).writeUInt(invalidHereafter);
    }
    if (invalidBefore >= 0) {
      w.writeUInt(8).writeUInt(invalidBefore);
    }
    byte[] body = w.toByteArray();
    byte[] wits = MempoolTxs.spenderWitnessSet(body);
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }
}
