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
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * <b>I5 — the at-cap admission convoy (magic-164, 2026-08-29): an accepted admission at the
 * tx-count cap costs a full O(pool) pass and starves reconciliation.</b>
 *
 * <p>Measured live on the stress producer with {@code -Dcardano.bean.mempool.txcount=10000} and the
 * pool pinned at the cap: forge-readiness windows of 51&ndash;55&nbsp;s (baseline at the same depth
 * below the cap: ~2.2&nbsp;s). Root cause: every <em>accepted</em> admission at the count cap goes
 * through {@link Mempool}'s {@code admitWithEviction} &mdash; an O(pool) scratch replay (each held
 * input re-resolved through the live off-heap base), an O(pool) accounts-pass scan, and an O(pool)
 * commit rebuild &mdash; measured at 60&nbsp;ms per admission at 10&nbsp;k depth on an idle dev box
 * (410&times; the 0.15&nbsp;ms below-cap cost, allocating 89&nbsp;MB), i.e. the same cost as the
 * whole reconciliation pass; seconds each on the loaded producer. Those admissions hold the mempool
 * monitor and <em>barge</em> ahead of the adopt-path reconcile ({@code synchronized} is unfair), so
 * the readiness window becomes {@code k &times; admission + pass} instead of {@code pass}. On a
 * chained pool one such admission also cascade-evicted 1,993 held transactions in a single commit.
 *
 * <p>The fix is a policy switch, {@code -Dcardano.bean.mempool.atCapReject} / {@link
 * Mempool#setAtCapReject}: at the tx-count cap (byte budget fitting), reject the new transaction in
 * O(candidate) &mdash; stock cardano-node semantics (a full mempool hard-rejects) &mdash; instead
 * of paying O(pool) to shed the oldest for it. Default OFF: today's shed behaviour byte-for-byte.
 */
final class Regression_at_cap_reject_policy_bounds_admission_cost {

  // ---- (-) the policy: armed, an at-cap admission is rejected BEFORE any O(pool)/base work ------

  @Test
  @DisplayName("(-) armed: at the cap a fresh tx is rejected with zero base lookups, nothing shed")
  void armedPolicyRejectsAtTheCapWithoutTouchingTheBase() {
    AtomicLong baseLookups = new AtomicLong();
    Map<Transaction.Input, UtxoEntry> base = countingBase(baseLookups, 8);
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setMaxTxCount(3);
    // Owner Decision 5B arms the bounded I6+I8 shed by default, which supersedes the reject;
    // disarm both so the armed atCapReject is the policy under test.
    mempool.setAtCapShedOldest(false);
    mempool.setAtCapShedLeafFallback(false);
    mempool.setAtCapReject(true);
    // Pool of RELAYED txs: sheddable victims exist, so WITHOUT the policy this admission would
    // take admitWithEviction's O(pool) scratch replay and succeed by shedding the oldest.
    for (int i = 0; i < 3; i++) {
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(i)), false));
    }
    assertEquals(3, mempool.size(), "relayed pool at the cap");

    baseLookups.set(0);
    Mempool.Result result = mempool.admit(standaloneTx(input(3)), false);
    Mempool.Rejected rejected = assertInstanceOf(Mempool.Rejected.class, result);
    assertTrue(
        rejected.reason().contains("tx-count budget exceeded"),
        "a capacity rejection: " + rejected.reason());
    assertTrue(
        rejected.reason().contains("atCapReject"),
        "the reason names the armed policy: " + rejected.reason());
    assertEquals(0, baseLookups.get(), "rejected before any base resolution (no O(pool) replay)");
    assertEquals(3, mempool.size(), "nothing was shed");
    for (int i = 0; i < 3; i++) {
      assertTrue(mempool.hasTx(txidOf(standaloneTx(input(i)))), "held tx " + i + " survives");
    }
  }

  @Test
  @DisplayName("(-) armed, relaxed mode: at the cap a fresh tx is rejected, nothing shed")
  void armedPolicyRejectsAtTheCapInRelaxedMode() {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    mempool.setMaxTxCount(2);
    // Pre-5B posture for the armed reject; the default I6 shed would supersede it. See above.
    mempool.setAtCapShedOldest(false);
    mempool.setAtCapShedLeafFallback(false);
    mempool.setAtCapReject(true);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(0)), false));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(1)), false));

    Mempool.Rejected rejected =
        assertInstanceOf(Mempool.Rejected.class, mempool.admit(standaloneTx(input(2)), false));
    assertTrue(rejected.reason().contains("atCapReject"), rejected.reason());
    assertEquals(2, mempool.size(), "nothing was shed");
    assertTrue(mempool.hasTx(txidOf(standaloneTx(input(0)))), "the oldest relayed tx survives");
  }

  // ---- (+) default OFF: today's shed behaviour is untouched ------------------------------------

  @Test
  @DisplayName("(+) default off: the same at-cap admission still sheds the oldest and is accepted")
  void defaultOffStillShedsTheOldestRelayedVictim() {
    Map<Transaction.Input, UtxoEntry> base = countingBase(new AtomicLong(), 8);
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    // Pre-5B legacy posture: the default I6+I8 shed must not stand in for the legacy O(pool)
    // shed this test pins.
    mempool.setAtCapShedOldest(false);
    mempool.setAtCapShedLeafFallback(false);
    mempool.setMaxTxCount(3);
    for (int i = 0; i < 3; i++) {
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(i)), false));
    }

    assertInstanceOf(
        Mempool.Accepted.class,
        mempool.admit(standaloneTx(input(3)), false),
        "without the policy the shed path admits by evicting the oldest");
    assertEquals(3, mempool.size(), "the cap still bounds the pool");
    assertFalse(mempool.hasTx(txidOf(standaloneTx(input(0)))), "the OLDEST relayed tx was shed");
    assertTrue(mempool.hasTx(txidOf(standaloneTx(input(3)))), "the new tx is held");
  }

  // ---- (+) the policy only bites at the count cap ----------------------------------------------

  @Test
  @DisplayName("(+) armed below the cap: admissions are unaffected")
  void armedPolicyDoesNotBiteBelowTheCap() {
    Map<Transaction.Input, UtxoEntry> base = countingBase(new AtomicLong(), 8);
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setMaxTxCount(3);
    mempool.setAtCapReject(true);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(0)), false));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(1)), false));
    assertEquals(2, mempool.size(), "below the cap the policy admits normally");
  }

  @Test
  @DisplayName("(+) armed at the cap: re-submitting a held tx is refused as a held duplicate (CN78)")
  void armedPolicyKeepsDuplicateResubmissionIdempotent() {
    Map<Transaction.Input, UtxoEntry> base = countingBase(new AtomicLong(), 8);
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setMaxTxCount(2);
    mempool.setAtCapReject(true);
    byte[] held = standaloneTx(input(0));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(held, false));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(1)), false));

    Mempool.Result dup = mempool.admit(held, false);
    assertInstanceOf(
        Mempool.Rejected.class, dup, "a duplicate of a held tx is refused (CN78), even at the cap");
    assertTrue(Mempool.isHeldDuplicate((Mempool.Rejected) dup));
    assertEquals(2, mempool.size());
  }

  @Test
  @DisplayName("(+) the -D property arms the policy at construction")
  void systemPropertyArmsThePolicy() {
    System.setProperty("cardano.bean.mempool.atCapReject", "true");
    try {
      Mempool mempool = Mempool.witnessesValid(1 << 26);
      mempool.setMaxTxCount(1);
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(0)), false));
      Mempool.Rejected rejected =
          assertInstanceOf(Mempool.Rejected.class, mempool.admit(standaloneTx(input(1)), false));
      assertTrue(rejected.reason().contains("atCapReject"), rejected.reason());
    } finally {
      System.clearProperty("cardano.bean.mempool.atCapReject");
    }
  }

  // ---- helpers ----------------------------------------------------------------------------------

  /** An on-heap base of {@code n} single-coin outputs whose reads bump {@code lookups}. */
  private static Map<Transaction.Input, UtxoEntry> countingBase(AtomicLong lookups, int n) {
    Map<Transaction.Input, UtxoEntry> entries = new HashMap<>();
    for (int i = 0; i < n; i++) {
      entries.put(new Transaction.Input(input(i), 0), UtxoEntry.ofCoin(2_000_000));
    }
    return new java.util.AbstractMap<>() {
      @Override
      public UtxoEntry get(Object key) {
        lookups.incrementAndGet();
        return entries.get(key);
      }

      @Override
      public boolean containsKey(Object key) {
        lookups.incrementAndGet();
        return entries.containsKey(key);
      }

      @Override
      public java.util.Set<Entry<Transaction.Input, UtxoEntry>> entrySet() {
        return entries.entrySet();
      }
    };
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

  /** A standalone Conway tx spending (inputId, 0) into a no-credential output, no witness needed. */
  private static byte[] standaloneTx(byte[] inputId) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.noCredential())
            .writeUInt(1)
            .writeUInt(2_000_000)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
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
    Arrays.fill(a, (byte) b);
    return a;
  }
}
