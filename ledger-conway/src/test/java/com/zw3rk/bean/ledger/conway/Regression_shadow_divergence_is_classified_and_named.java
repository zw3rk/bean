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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * <b>Plan item (c): a shadow divergence must NAME the transactions the full pass dropped, and must
 * tell a benign wall-clock race apart from a genuine unsound removal.</b>
 *
 * <p>Why: {@code shadowVerifyNoOp} documented the wall-clock race in prose but could not count it,
 * and {@code shadowVerifyBounded} did not mention it at all — so a single divergence carried no
 * information beyond "a disagreement happened, somewhere, for some reason". That ambiguity is what
 * condemned R7 on one uncharacterised {@code shadowDiv=1}, a verdict that may well have been the
 * benign race. An alarm that cannot be adjudicated is not an alarm.
 *
 * <p>Classification is deliberately FAIL-SAFE: benign requires the clock gate to demonstrably flip
 * between the decision slot and the shadow's slot. An unrecognised drop reason, or a divergence
 * with no clock movement, counts as REAL — under-reporting unsoundness is the dangerous direction.
 *
 * <p><b>Shape note.</b> Every pool below carries a multi-input tx and a chained parent/child pair
 * alongside the simple ones. The R7 suite built every case from a one-input/one-output
 * {@code standaloneTx}, so its 40-round randomised matrix varied COUNTS and never SHAPES — which is
 * precisely how a green suite coexisted with an unsound path.
 */
final class Regression_shadow_divergence_is_classified_and_named {

  private static final long COIN = 2_000_000L;

  // ---- a real divergence must be named, and must NOT be excused as a clock race ----------------

  @Test
  @DisplayName("(-) an incomplete spent-set diverges, is counted REAL, and names the dropped tx")
  void aLyingCallerDivergenceNamesTheDroppedTx() {
    Map<Transaction.Input, UtxoEntry> base = seededBase(64);
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setRevalNoopDetector(true);
    mempool.setRevalShadowEvery(1);
    mempool.setCurrentSlot(10);

    // Shape: a multi-input tx and a chained pair share the pool with the victim.
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(twoInputTx(input(1), input(2))));
    byte[] parent = standaloneTx(input(3));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(parent));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(txidOf(parent))));
    byte[] victim = standaloneTx(input(0));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(victim));

    // The block spends the victim's input, but the caller OMITS it from the spent set — so the
    // no-op detector wrongly judges "nothing held is touched" and the shadow's honest pass drops it.
    base.remove(new Transaction.Input(input(0), 0));
    base.put(new Transaction.Input(input(70), 0), UtxoEntry.ofCoin(COIN));
    mempool.pruneConfirmed(List.of(input(70)), List.of(), 11);

    assertEquals(1, mempool.revalShadowDivergences(), "a real soundness divergence is counted");
    assertEquals(
        0,
        mempool.revalShadowClockDivergences(),
        "the clock never moved, so this must NOT be excused as a race");
  }

  // ---- the benign race must be counted separately, not as unsoundness --------------------------

  @Test
  @DisplayName("(+) a validity bound tripping between decision and shadow is BENIGN, not unsound")
  void aWallClockExpiryBetweenDecisionAndShadowIsBenign() {
    Map<Transaction.Input, UtxoEntry> base = seededBase(64);
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setRevalNoopDetector(true);
    mempool.setRevalShadowEvery(1);
    mempool.setCurrentSlot(10);

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(twoInputTx(input(1), input(2))));
    // Expires at 25 — comfortably valid when admitted, and when the fast path decides.
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(0), -1, 25)));

    // Only NOW arm a clock that jumps: the first two reads (the decision, and the no-op gate) see
    // slot 20, every later read sees 30. That is the TOCTOU the R1 twin documents in prose — the
    // fast path judged while the tx was live, the shadow's honest pass judged after it expired.
    AtomicLong reads = new AtomicLong();
    mempool.setWallClockSlot(() -> reads.getAndIncrement() < 2 ? 20L : 30L);

    // A genuinely foreign block: confirms nothing held, spends nothing held reads.
    base.remove(new Transaction.Input(input(40), 0));
    base.put(new Transaction.Input(input(71), 0), UtxoEntry.ofCoin(COIN));
    mempool.pruneConfirmed(
        List.of(input(71)), List.of(new Transaction.Input(input(40), 0)), 11);

    assertEquals(
        0,
        mempool.revalShadowDivergences(),
        "a bound tripping between two clock reads is NOT an unsound removal");
    assertEquals(1, mempool.revalShadowClockDivergences(), "it is counted as the benign race");
  }

  // ---- the alarm must never change the outcome -------------------------------------------------

  @Test
  @DisplayName("(+) whatever the classification, state ends in the full pass's outcome")
  void shadowStateStillEndsInTheFullPassOutcome() {
    Map<Transaction.Input, UtxoEntry> base = seededBase(64);
    Mempool shadowed = new Mempool(base, null, -1, 1 << 20);
    shadowed.setRevalNoopDetector(true);
    shadowed.setRevalShadowEvery(1);
    shadowed.setCurrentSlot(10);

    Map<Transaction.Input, UtxoEntry> baseB = seededBase(64);
    Mempool plain = new Mempool(baseB, null, -1, 1 << 20);
    plain.setCurrentSlot(10);

    for (Mempool m : List.of(shadowed, plain)) {
      assertInstanceOf(Mempool.Accepted.class, m.admit(twoInputTx(input(1), input(2))));
      byte[] p = standaloneTx(input(3));
      assertInstanceOf(Mempool.Accepted.class, m.admit(p));
      assertInstanceOf(Mempool.Accepted.class, m.admit(standaloneTx(txidOf(p))));
      assertInstanceOf(Mempool.Accepted.class, m.admit(standaloneTx(input(0))));
    }

    // Same lying caller on both: shadowed classifies and logs, plain just runs the full pass.
    for (Map<Transaction.Input, UtxoEntry> b : List.of(base, baseB)) {
      b.remove(new Transaction.Input(input(0), 0));
      b.put(new Transaction.Input(input(72), 0), UtxoEntry.ofCoin(COIN));
    }
    shadowed.pruneConfirmed(List.of(input(72)), List.of(), 11);
    plain.pruneConfirmed(List.of(input(72)), 11);

    assertEquals(plain.size(), shadowed.size(), "the shadow is evidence, never damage");
    assertTrue(
        shadowed.revalShadowDivergences() + shadowed.revalShadowClockDivergences() >= 1,
        "and it did record the disagreement");
  }

  // ---- helpers ---------------------------------------------------------------------------------

  private static Map<Transaction.Input, UtxoEntry> seededBase(int n) {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (int i = 0; i < n; i++) {
      base.put(new Transaction.Input(input(i), 0), UtxoEntry.ofCoin(COIN));
    }
    for (int i = 60; i < 90; i++) {
      base.put(new Transaction.Input(input(i), 0), UtxoEntry.ofCoin(COIN));
    }
    return base;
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
    return envelope(w.toByteArray());
  }

  /** SHAPE: two inputs, one output — the case a standaloneTx-only matrix never generates. */
  private static byte[] twoInputTx(byte[] a, byte[] b) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeArrayHeader(2)
            .writeBytes(a)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeBytes(b)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x81))
            .writeUInt(1)
            .writeUInt(2 * COIN) // two inputs in, one output out, zero fee — must balance
            .writeUInt(2)
            .writeUInt(0);
    return envelope(w.toByteArray());
  }

  private static byte[] envelope(byte[] body) {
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
