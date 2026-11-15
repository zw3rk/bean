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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * HC6 — {@code revalidateIncremental} replaced the shared working overlay and validator and then
 * replayed the held txs' deltas onto it; a non-{@code ValidationException} fault mid-pass left a
 * half-replayed overlay that the next admit trusted (a held tx's input resolved again, so a
 * double-spend of it was admitted). Upstream restores the original mempool state when any mutation
 * throws (ouroboros-consensus Util/STM.hs {@code withTMVar}); this pass must too.
 */
final class Regression_hc6_incremental_revalidation_is_atomic {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Input input(int b) {
    return new Transaction.Input(filled(32, b), 0);
  }

  private static final byte[] SEED = filled(32, 0x11);

  private static byte[] ownedAddress() {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(Blake2b.hash224(Ed25519.derivePublicKey(SEED)), 0, addr, 1, 28);
    return addr;
  }

  /**
   * Tx {@code n} spending {@code inputs} worth {@code coin}: a fee of {@code n} (so every {@code n}
   * has its own body and id) and the rest to {@link #ownedAddress()}, witnessed by {@link #SEED}
   * over its real id. HC29: held as decoded from its bytes ({@link MempoolTxs}).
   */
  private static Mempool.Tx tx(int n, List<Transaction.Input> inputs, long coin) {
    Transaction.Output out =
        new Transaction.Output(ownedAddress(), Transaction.Value.ada(coin - n));
    Transaction t = new Transaction(new byte[32], inputs, List.of(out), n);
    return MempoolTxs.signed(
        t,
        txId ->
            new WitnessSet(
                List.of(
                    new WitnessSet.VkeyWitness(
                        Ed25519.derivePublicKey(SEED), Ed25519.sign(SEED, txId)))));
  }

  /** The real id of held tx {@code n} (1..3, see {@link #held()}). */
  private static byte[] heldId(int n) {
    return tx(n, List.of(input(0x09 + n)), 10_000_000).transaction().txId();
  }

  private static Mempool held() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (int b = 0x0A; b <= 0x0C; b++) {
      base.put(input(b), UtxoEntry.ofCoin(10_000_000));
    }
    Mempool mempool = new Mempool(base, new ProtocolParams(0, 0), 0, 1 << 20);
    assertTrue(mempool.add(tx(1, List.of(input(0x0A)), 10_000_000)));
    assertTrue(mempool.add(tx(2, List.of(input(0x0B)), 10_000_000)));
    assertTrue(mempool.add(tx(3, List.of(input(0x0C)), 10_000_000)));
    return mempool;
  }

  @Test
  @DisplayName("(-) a fault mid-pass leaves the held set's inputs spent for the next admit")
  void aFaultMidPassKeepsTheHeldInputsSpent() {
    Mempool mempool = held();
    mempool.failNextIncrementalRevalidation(1, new IllegalStateException("injected"));
    assertThrows(IllegalStateException.class, mempool::revalidate);

    assertEquals(3, mempool.size(), "the held set is untouched by the failed pass");
    // tx 2 and tx 3 were not yet replayed when the fault hit; their inputs must still be spent.
    assertFalse(mempool.add(tx(12, List.of(input(0x0B)), 10_000_000)), "double-spend of held tx 2");
    assertFalse(mempool.add(tx(13, List.of(input(0x0C)), 10_000_000)), "double-spend of held tx 3");
    assertFalse(mempool.add(tx(11, List.of(input(0x0A)), 10_000_000)), "double-spend of held tx 1");
  }

  @Test
  @DisplayName("(+) the next successful pass proceeds as if the fault never happened")
  void theNextPassIsUnaffected() {
    Mempool mempool = held();
    mempool.failNextIncrementalRevalidation(2, new IllegalStateException("injected"));
    assertThrows(IllegalStateException.class, mempool::revalidate);
    mempool.revalidate();
    assertEquals(3, mempool.size());
    assertFalse(mempool.add(tx(12, List.of(input(0x0B)), 10_000_000)));
    assertTrue(mempool.add(tx(14, List.of(new Transaction.Input(heldId(2), 0)), 10_000_000 - 2)));
  }

  // ---- F1: the sibling held-set replays are atomic too ----------------------------------------

  @Test
  @DisplayName("(-) a fault in the remove() rebuild fails closed: no output of a removed tx lingers")
  void aFaultInRemoveRebuildFailsClosed() {
    Mempool mempool = held();
    mempool.failNextOverlayReplay(1, new IllegalStateException("injected"));
    mempool.remove(List.of(heldId(1)), 100);

    assertEquals(1, mempool.overlayFaultResetCount(), "the reset is counted");
    assertEquals(0, mempool.size(), "the held set was reset");
    // tx 1 is gone: a dependent of its output must be refused, not admitted against a ghost.
    assertFalse(
        mempool.add(tx(21, List.of(new Transaction.Input(heldId(1), 0)), 10_000_000 - 1)),
        "dependent of a removed tx's output");
    // Held inputs are free again (the txs were dropped together), and the pool still works.
    assertTrue(mempool.add(tx(22, List.of(input(0x0B)), 10_000_000)));
  }

  @Test
  @DisplayName("(+) a clean remove() keeps survivors and counts no reset")
  void aCleanRemoveKeepsSurvivors() {
    Mempool mempool = held();
    mempool.remove(List.of(heldId(1)), 100);
    assertEquals(0, mempool.overlayFaultResetCount());
    assertEquals(2, mempool.size());
    assertFalse(mempool.add(tx(12, List.of(input(0x0B)), 10_000_000)));
    assertFalse(mempool.add(tx(21, List.of(new Transaction.Input(heldId(1), 0)), 10_000_000 - 1)));
  }

  @Test
  @DisplayName("(-) a fault in the re-admit replay keeps the held inputs spent")
  void aFaultInReAdmitReplayKeepsTheHeldInputsSpent() {
    Mempool mempool = held();
    mempool.remove(List.of(heldId(1)), 100); // tx 1 drained into the re-admit buffer
    mempool.failNextOverlayReplay(1, new IllegalStateException("injected"));
    assertThrows(IllegalStateException.class, () -> mempool.reAdmitDrainedAbove(50));

    assertFalse(mempool.add(tx(12, List.of(input(0x0B)), 10_000_000)), "double-spend of held tx 2");
    assertFalse(mempool.add(tx(13, List.of(input(0x0C)), 10_000_000)), "double-spend of held tx 3");
  }

  @Test
  @DisplayName("(+) the re-admit pass works after a failed one")
  void reAdmitWorksAfterAFailedPass() {
    Mempool mempool = held();
    mempool.remove(List.of(heldId(1)), 100);
    mempool.failNextOverlayReplay(1, new IllegalStateException("injected"));
    assertThrows(IllegalStateException.class, () -> mempool.reAdmitDrainedAbove(50));
    assertEquals(1, mempool.reAdmitDrainedAbove(50));
    assertEquals(3, mempool.size());
  }
}
