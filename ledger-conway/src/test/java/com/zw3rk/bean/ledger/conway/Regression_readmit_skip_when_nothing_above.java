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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Perf (adoption bracket, 2026-11-01): {@link Mempool#reAdmitDrainedAbove(long)} ran an {@code
 * O(mempool)} phase-2 capture, an overlay rebuild, a held-set replay and an accounts pass even when
 * no buffered entry sat above the rollback slot. Every forward adoption rolls back to the tip the
 * held set is reconciled with, so it never has a candidate; measured live on a 10,000-tx producer
 * that cost p50 475 ms of a 600 ms forge readiness budget, with {@code readmitted=0} in all 149
 * samples. The pass now returns early in that case.
 *
 * <p>The oracle is differential: the same sequence runs once with the skip and once with the full
 * pass forced, and every observable result must match — the return value, the held set and its
 * order, the byte total, the re-admit buffer, the forge snapshot, the forge-facts invalidation, the
 * following {@link Mempool#revalidate()}, and the verdicts of later admissions.
 */
final class Regression_readmit_skip_when_nothing_above {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Input input(int b) {
    return new Transaction.Input(filled(32, b), 0);
  }

  private static byte[] id(int n) {
    return Blake2b.hash256(new byte[] {(byte) n});
  }

  private static final byte[] SEED = filled(32, 0x11);

  /** An enterprise key-hash address owned by {@link #SEED}, so a child's spend can be witnessed. */
  private static byte[] ownedAddress() {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(Blake2b.hash224(Ed25519.derivePublicKey(SEED)), 0, addr, 1, 28);
    return addr;
  }

  /**
   * A one-output transaction with an explicit id, so a child can spend {@code (id, 0)}, witnessed
   * by {@link #SEED} over that id (the output it spends from a held parent is key-owned).
   */
  private static Mempool.Tx tx(int n, List<Transaction.Input> inputs, long coin) {
    Transaction.Output out = new Transaction.Output(ownedAddress(), Transaction.Value.ada(coin));
    Transaction t = new Transaction(id(n), inputs, List.of(out), 0);
    Mempool.Tx held =
        MempoolTxs.signed(
            t,
            txId ->
                new WitnessSet(
                    List.of(
                        new WitnessSet.VkeyWitness(
                            Ed25519.derivePublicKey(SEED), Ed25519.sign(SEED, txId)))));
    REAL.put(n, held.transaction().txId());
    return held;
  }

  /** HC29: tx n's id is the hash of its body; n maps to the id of the tx last built as n. */
  private static final Map<Integer, byte[]> REAL = new java.util.concurrent.ConcurrentHashMap<>();

  private static byte[] realId(int n) {
    return REAL.getOrDefault(n, id(n));
  }

  private static Transaction.Input outputOf(int n) {
    return new Transaction.Input(realId(n), 0);
  }

  private static Mempool fullMempoolOver(Map<Transaction.Input, UtxoEntry> base) {
    return new Mempool(base, new ProtocolParams(0, 0), 0, 1 << 20);
  }

  private static List<String> ids(List<Mempool.Tx> txs) {
    List<String> out = new ArrayList<>(txs.size());
    for (Mempool.Tx t : txs) {
      out.add(HEX.formatHex(t.transaction().txId()));
    }
    return out;
  }

  /** Everything a caller can observe after the forward rollback, in order. */
  private record Observed(
      int readmitted,
      List<String> held,
      long bytes,
      List<String> buffer,
      List<String> forgeView,
      boolean factsInvalidated,
      List<String> heldAfterRevalidate,
      List<Boolean> laterAdmissions,
      List<String> heldAtEnd) {}

  /**
   * A held set with a chained pair and an unrelated tx, one drained by a block at slot 100 that the
   * live base has folded, then the forward rollback to that same slot and the sink's following
   * revalidate.
   */
  private static Observed forwardAdoption(boolean skip, long[] passes) {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(input(0x0A), UtxoEntry.ofCoin(10_000_000));
    base.put(input(0x0B), UtxoEntry.ofCoin(10_000_000));
    base.put(input(0x0C), UtxoEntry.ofCoin(10_000_000));
    Mempool mempool = fullMempoolOver(base);
    mempool.setReAdmitSkipWhenNothingAbove(skip);

    assertTrue(mempool.add(tx(1, List.of(input(0x0A)), 10_000_000)));
    assertTrue(mempool.add(tx(2, List.of(input(0x0B)), 10_000_000)));
    assertTrue(mempool.add(tx(3, List.of(outputOf(1)), 10_000_000)), "chained on held tx 1");
    assertTrue(mempool.add(tx(4, List.of(input(0x0C)), 10_000_000)));

    // A block at slot 100 confirms tx 2: the live base folds it, then the prune drains it into the
    // re-admit buffer at slot 100.
    base.remove(input(0x0B));
    base.put(outputOf(2), UtxoEntry.ofCoin(10_000_000));
    mempool.pruneConfirmed(List.of(realId(2)), 100);
    assertEquals(3, mempool.size(), "precondition: tx 2 drained");
    assertEquals(1, mempool.drainedBufferForTest().size(), "precondition: tx 2 buffered");

    long capture0 = mempool.reAdmitCapturePasses();
    long rebuild0 = mempool.reAdmitPasses();
    long facts0 = mempool.forgeFactsGeneration();
    // The forward adoption's rollback: to the tip the held set is reconciled with.
    int readmitted = mempool.reAdmitDrainedAbove(100);
    passes[0] = mempool.reAdmitCapturePasses() - capture0;
    passes[1] = mempool.reAdmitPasses() - rebuild0;
    List<String> held = ids(mempool.snapshot());
    long bytes = mempool.byteSize();
    List<String> buffer = mempool.drainedBufferForTest();
    List<String> forgeView = ids(mempool.forgeSnapshot());
    boolean invalidated = mempool.forgeFactsGeneration() != facts0;

    mempool.revalidate(); // MempoolPruneBlockSink.rollbackToUntimed's next call
    List<String> afterRevalidate = ids(mempool.snapshot());

    List<Boolean> later = new ArrayList<>();
    later.add(mempool.add(tx(5, List.of(outputOf(3)), 10_000_000))); // chained on held tx 3
    later.add(mempool.add(tx(6, List.of(input(0x0A)), 10_000_000))); // double-spends held tx 1
    later.add(mempool.add(tx(7, List.of(input(0x0B)), 10_000_000))); // spent on-chain by tx 2
    later.add(mempool.add(tx(8, List.of(outputOf(2)), 10_000_000))); // tx 2's on-chain output
    later.add(mempool.add(tx(9, List.of(outputOf(4)), 10_000_000))); // chained on held tx 4

    return new Observed(
        readmitted,
        held,
        bytes,
        buffer,
        forgeView,
        invalidated,
        afterRevalidate,
        later,
        ids(mempool.snapshot()));
  }

  @Test
  @DisplayName(
      "a forward rollback with nothing above the slot leaves the same state as the full pass")
  void noCandidateRollbackMatchesTheFullPass() {
    long[] skipped = new long[2];
    long[] full = new long[2];
    Observed fast = forwardAdoption(true, skipped);
    Observed slow = forwardAdoption(false, full);

    assertEquals(slow, fast, "the skip must be unobservable");
    // Pin the shared outcome too, so a change that breaks both paths alike still fails here.
    assertEquals(0, fast.readmitted());
    assertEquals(3, fast.held().size());
    assertEquals(List.of(HEX.formatHex(realId(2)) + "@100"), fast.buffer(), "tx 2 stays buffered");
    assertEquals(fast.held(), fast.forgeView());
    assertTrue(fast.factsInvalidated(), "a rollback always invalidates the forge facts");
    assertEquals(List.of(true, false, false, true, true), fast.laterAdmissions());

    // The two O(mempool) replays the measured cost came from: neither runs on the skip.
    assertEquals(0, skipped[0], "no phase-2 capture with no candidate");
    assertEquals(0, skipped[1], "no overlay rebuild with nothing above the slot");
    assertEquals(1, full[1], "the forced full pass did rebuild — the oracle compared real work");
  }

  @Test
  @DisplayName("a tx drained above the slot is still re-admitted, chained child included")
  void candidateAboveTheSlotIsReAdmittedWithItsChainedChild() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(input(0x0A), UtxoEntry.ofCoin(10_000_000));
    base.put(input(0x0B), UtxoEntry.ofCoin(10_000_000));
    base.put(input(0x0C), UtxoEntry.ofCoin(10_000_000));
    Mempool mempool = fullMempoolOver(base);
    assertTrue(mempool.add(tx(1, List.of(input(0x0A)), 10_000_000)));
    assertTrue(mempool.add(tx(3, List.of(outputOf(1)), 10_000_000)));
    assertTrue(mempool.add(tx(2, List.of(input(0x0B)), 10_000_000)));
    assertTrue(mempool.add(tx(4, List.of(input(0x0C)), 10_000_000)));

    // tx 2 confirmed at slot 40, below the rollback point; the self-forged block at slot 100 that
    // carried tx 1 and its child tx 3 is then abandoned. The forge never folds its own block into
    // the base, so tx 1's input is still present.
    mempool.remove(List.of(realId(2)), 40);
    mempool.remove(List.of(realId(1), realId(3)), 100);
    assertEquals(1, mempool.size(), "precondition: only tx 4 held");

    long capture0 = mempool.reAdmitCapturePasses();
    long rebuild0 = mempool.reAdmitPasses();
    int readmitted = mempool.reAdmitDrainedAbove(50);

    assertEquals(2, readmitted, "tx 1 and its chained child tx 3 return");
    assertEquals(
        List.of(HEX.formatHex(realId(4)), HEX.formatHex(realId(1)), HEX.formatHex(realId(3))),
        ids(mempool.snapshot()),
        "re-admitted in drain order, the child after its parent");
    assertEquals(
        List.of(HEX.formatHex(realId(2)) + "@40"),
        mempool.drainedBufferForTest(),
        "the entry below the slot stays buffered");
    assertEquals(1, mempool.reAdmitCapturePasses() - capture0);
    assertEquals(1, mempool.reAdmitPasses() - rebuild0);
    assertFalse(
        mempool.add(tx(6, List.of(input(0x0A)), 10_000_000)),
        "the rebuilt overlay carries the re-admitted parent's spend");
    assertTrue(
        mempool.add(tx(5, List.of(outputOf(3)), 10_000_000)), "and the re-admitted child's output");
  }

  @Test
  @DisplayName("nothing above the slot runs neither the phase-2 capture nor the overlay rebuild")
  void nothingAboveTheSlotSkipsBothReplays() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(input(0x0A), UtxoEntry.ofCoin(10_000_000));
    base.put(input(0x0B), UtxoEntry.ofCoin(10_000_000));
    Mempool mempool = fullMempoolOver(base);
    assertTrue(mempool.add(tx(1, List.of(input(0x0A)), 10_000_000)));
    assertTrue(mempool.add(tx(2, List.of(input(0x0B)), 10_000_000)));
    mempool.remove(List.of(realId(2)), 100);
    long revalidations0 = mempool.revalidationPasses();

    assertEquals(0, mempool.reAdmitDrainedAbove(100), "rollback to the confirming slot itself");
    assertEquals(0, mempool.reAdmitDrainedAbove(150), "rollback above it");
    assertEquals(0, mempool.reAdmitCapturePasses());
    assertEquals(0, mempool.reAdmitPasses());
    assertEquals(revalidations0, mempool.revalidationPasses(), "no other O(mempool) pass either");
    assertEquals(List.of(HEX.formatHex(realId(2)) + "@100"), mempool.drainedBufferForTest());

    // One slot lower and the entry is a candidate again: the full pass runs and re-admits it.
    assertEquals(1, mempool.reAdmitDrainedAbove(99));
    assertEquals(1, mempool.reAdmitPasses());
    assertEquals(2, mempool.size());
  }
}
