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
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * <b>I9 — the I6 shed-root walk must not re-scan a permanently protected prefix once per admit
 * ({@code -Dcardano.bean.mempool.shedRootProbeBudget}).</b>
 *
 * <p>Why: {@link Mempool#selectShedRoots} is documented as "O(1) when the head is eligible ...
 * otherwise the walk skips the protected/coupled prefix with O(1) set lookups per entry". The gap
 * is that the skipped entries are <em>permanently</em> ineligible as roots — a local-origin
 * transaction (protected outright while the I1 reserve is 0, the default) and one that touches
 * pass state. Neither is ever shed by this policy, so neither leaves the head of the arrival order
 * on its own; only a confirming block or the TTL backstop removes it. So the prefix is re-walked on
 * <em>every</em> at-cap admit, and the O(1) {@code hasSheddableVictim} pre-check does not stop it —
 * that predicate is satisfied by any relayed entry anywhere in the pool.
 *
 * <p>This is the cost profile the I5/I6 line of work exists to remove, reintroduced by the back
 * door: a producer holding a few thousand unconfirmed local submissions pays O(prefix) per admit,
 * at the cap, under the mempool monitor, at the inflow rate.
 *
 * <p>Armed, the walk gives up after the budget and returns "no shed within bounds" — an outcome the
 * caller already handles. With the I8 leaf fallback armed (as the live producer runs it) it sheds a
 * fresh leaf instead, bounded from the NEWEST end so the prefix is never touched; otherwise it
 * takes the I5-style O(1) reject. Default {@code 0} = unbounded = today's behaviour byte-for-byte.
 */
final class Regression_shed_root_walk_rescans_a_protected_prefix {

  private static final long COIN = 2_000_000L;
  private static final byte[] NO_WITS = new CborWriter().writeMapHeader(0).toByteArray();

  private static final int PREFIX = 400; // protected local-origin submissions, held at the head
  private static final int RELAYED = 24; // the sheddable tail
  private static final int CAP = PREFIX + RELAYED;
  private static final int ADMITS = 50;

  // ---- (-) the heart of the fix: at-cap admission cost must not scale with the prefix -----------

  @Test
  @DisplayName("(-) armed: the shed-root walk is bounded by the probe budget, not by the prefix")
  void armedBoundsTheRootWalk() {
    int budget = 8;
    Mempool mempool = pinnedPoolWithProtectedPrefix();
    mempool.setAtCapShedLeafFallback(true); // as the live producer runs it
    mempool.setShedRootProbeBudget(budget);

    long probesBefore = mempool.shedRootProbeCount();
    for (int i = 0; i < ADMITS; i++) {
      assertInstanceOf(
          Mempool.Accepted.class,
          mempool.admit(stx(baseInput(CAP + i)), false),
          "the leaf fallback keeps the pool churning when the root walk gives up");
    }
    long probes = mempool.shedRootProbeCount() - probesBefore;

    assertTrue(
        probes <= (long) ADMITS * budget,
        "the root walk must stop at the budget ("
            + budget
            + " per admit) but probed "
            + probes
            + " entries over "
            + ADMITS
            + " admits");
    assertEquals(CAP, mempool.size(), "the cap still pins the pool");
  }

  @Test
  @DisplayName("(-) armed without the leaf fallback: a give-up is the bounded reject, not a scan")
  void armedWithoutLeafFallbackDegradesToTheBoundedReject() {
    int budget = 8;
    Mempool mempool = pinnedPoolWithProtectedPrefix();
    mempool.setShedRootProbeBudget(budget);

    long probesBefore = mempool.shedRootProbeCount();
    Mempool.Result result = mempool.admit(stx(baseInput(CAP + 1)), false);
    long probes = mempool.shedRootProbeCount() - probesBefore;

    assertInstanceOf(Mempool.Rejected.class, result, "no shed within bounds => bounded reject");
    assertTrue(
        probes <= budget, "the reject must cost " + budget + " probes at most, not " + probes);
    assertEquals(CAP, mempool.size(), "nothing was mutated");
  }

  // ---- (+) default OFF: byte-for-byte today's behaviour -----------------------------------------

  @Test
  @DisplayName("(+) absent the flag the walk is unbounded — today's behaviour, prefix and all")
  void disarmedKeepsTheUnboundedWalk() {
    Mempool mempool = pinnedPoolWithProtectedPrefix();
    // Owner Decision 5B applies a bounded 256-probe budget by default; the pre-5B unbounded
    // walk this test pins is budget 0.
    mempool.setShedRootProbeBudget(0);

    long probesBefore = mempool.shedRootProbeCount();
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(stx(baseInput(CAP + 1)), false));
    long probes = mempool.shedRootProbeCount() - probesBefore;

    // Documents the cost this regression exists to bound: one admit walks the whole protected
    // prefix before it reaches the first sheddable relayed entry.
    assertTrue(
        probes > PREFIX,
        "disarmed, the walk must still scan the whole prefix (" + probes + " probes)");
    assertEquals(CAP, mempool.size(), "and it still sheds and admits, exactly as before");
  }

  @Test
  @DisplayName("(+) armed on an ordinary pool: identical outcome, the head is eligible at once")
  void armedIsInertWhenTheHeadIsEligible() {
    Mempool disarmed = ordinaryPool();
    Mempool armed = ordinaryPool();
    armed.setShedRootProbeBudget(8);

    for (int i = 0; i < 16; i++) {
      byte[] fresh = stx(baseInput(64 + i));
      assertInstanceOf(Mempool.Accepted.class, disarmed.admit(fresh, false));
      assertInstanceOf(Mempool.Accepted.class, armed.admit(fresh, false));
      assertEquals(disarmed.size(), armed.size(), "same held size");
    }
    assertEquals(
        disarmed.txIds().size(), armed.txIds().size(), "the same transactions survive the shed");
  }

  // ---- helpers ---------------------------------------------------------------------------------

  /**
   * A pool pinned at the cap whose arrival-order head is {@link #PREFIX} local-origin submissions —
   * unsheddable while the I1 local reserve is 0 (the default) — followed by {@link #RELAYED}
   * sheddable relayed entries.
   */
  private static Mempool pinnedPoolWithProtectedPrefix() {
    Mempool mempool = new Mempool(baseOf(CAP + ADMITS + 8), null, -1, 1 << 26);
    mempool.setMaxTxCount(CAP);
    mempool.setAtCapShedOldest(true);
    // Owner Decision 5B arms the I8 leaf fallback by default; the pre-5B tests in this file
    // pin the I6-without-I8 posture (re-armed explicitly where the fallback is under test).
    mempool.setAtCapShedLeafFallback(false);
    for (int i = 0; i < PREFIX; i++) {
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(stx(baseInput(i)), true), "local");
    }
    for (int i = PREFIX; i < CAP; i++) {
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(stx(baseInput(i)), false), "relayed");
    }
    assertEquals(CAP, mempool.size(), "pool at the cap");
    assertFalse(mempool.rejectedForCountCap(), "a sheddable relayed tail exists");
    return mempool;
  }

  /** A pool pinned at a small cap, all relayed — the eligible-head steady state. */
  private static Mempool ordinaryPool() {
    Mempool mempool = new Mempool(baseOf(96), null, -1, 1 << 26);
    mempool.setMaxTxCount(64);
    mempool.setAtCapShedOldest(true);
    for (int i = 0; i < 64; i++) {
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(stx(baseInput(i)), false));
    }
    return mempool;
  }

  private static Transaction.Input baseInput(int i) {
    byte[] id = new byte[32];
    id[0] = (byte) i;
    id[1] = (byte) (i >> 8);
    id[2] = (byte) (i >> 16);
    return new Transaction.Input(id, 0);
  }

  private static Map<Transaction.Input, UtxoEntry> baseOf(int n) {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (int i = 0; i < n; i++) {
      base.put(baseInput(i), UtxoEntry.ofCoin(COIN));
    }
    return base;
  }

  /** A standalone Conway tx spending {@code input} into one no-credential output, fee 0. */
  private static byte[] stx(Transaction.Input input) {
    byte[] body =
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
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.noCredential())
            .writeUInt(1)
            .writeUInt(COIN)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(NO_WITS)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }
}
