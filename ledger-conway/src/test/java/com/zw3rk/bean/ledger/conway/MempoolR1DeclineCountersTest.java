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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * <b>Plan item (b): every reason the R1 no-op fast path declines is counted, individually.</b>
 *
 * <p>Why: the R7 javadoc asserted "essentially every block confirms held transactions, so the
 * predicate is false by construction" — and the live trace contradicted it, showing {@code
 * kept=10000 dropped=0}, i.e. the removal loop removed nothing, i.e. {@code ids ∩ held = ∅} on
 * those very passes. So the reason {@code noopVerdicts} froze at 8 across 31 consecutive full
 * passes was never actually established, and a fix was designed against a story the logs did not
 * support. These counters replace the story with an attribution, and {@code confirmedHeld} settles
 * the specific contradiction with one number.
 *
 * <p>The counters must never change a verdict: every decline still declines, and the full pass runs
 * exactly where it ran before.
 */
final class MempoolR1DeclineCountersTest {

  private static final long COIN = 2_000_000L;

  @Test
  @DisplayName("(+) detector off is attributed, not silently lumped with the other pre-gates")
  void detectorOffIsAttributed() {
    Mempool m = fresh();
    m.pruneConfirmed(List.of(input(90)), List.of(), 11);
    assertEquals(1, m.r1DeclineCount(Mempool.R1Decline.DETECTOR_OFF));
    assertEquals(0, m.r1DeclineCount(Mempool.R1Decline.SPENT_NULL));
  }

  @Test
  @DisplayName("(+) a null spent-set is attributed to SPENT_NULL — the leading freeze suspect")
  void nullSpentSetIsAttributed() {
    Mempool m = fresh();
    m.setRevalNoopDetector(true);
    m.pruneConfirmed(List.of(input(90)), null, 11);
    assertEquals(1, m.r1DeclineCount(Mempool.R1Decline.SPENT_NULL));
    assertEquals(0, m.r1DeclineCount(Mempool.R1Decline.DETECTOR_OFF));
  }

  @Test
  @DisplayName("(+) a block confirming a held tx is attributed to CONFIRMED_HELD")
  void confirmedHeldIsAttributed() {
    Map<Transaction.Input, UtxoEntry> base = seededBase();
    Mempool m = new Mempool(base, null, -1, 1 << 20);
    m.setRevalNoopDetector(true);
    m.setCurrentSlot(10);
    byte[] tx = standaloneTx(input(0));
    assertInstanceOf(Mempool.Accepted.class, m.admit(tx));

    base.remove(new Transaction.Input(input(0), 0));
    base.put(new Transaction.Input(txidOf(tx), 0), UtxoEntry.ofCoin(COIN));
    m.pruneConfirmed(List.of(txidOf(tx)), List.of(new Transaction.Input(input(0), 0)), 11);

    assertEquals(1, m.r1DeclineCount(Mempool.R1Decline.CONFIRMED_HELD));
  }

  @Test
  @DisplayName("(+) a block spending an input a held tx reads is attributed to WATCHED_SPENT")
  void watchedSpentIsAttributed() {
    Map<Transaction.Input, UtxoEntry> base = seededBase();
    Mempool m = new Mempool(base, null, -1, 1 << 20);
    m.setRevalNoopDetector(true);
    m.setCurrentSlot(10);
    assertInstanceOf(Mempool.Accepted.class, m.admit(standaloneTx(input(0))));

    base.remove(new Transaction.Input(input(0), 0));
    base.put(new Transaction.Input(input(91), 0), UtxoEntry.ofCoin(COIN));
    m.pruneConfirmed(List.of(input(91)), List.of(new Transaction.Input(input(0), 0)), 11);

    assertEquals(1, m.r1DeclineCount(Mempool.R1Decline.WATCHED_SPENT));
    assertEquals(0, m.r1DeclineCount(Mempool.R1Decline.CONFIRMED_HELD));
  }

  @Test
  @DisplayName("(+) an expiring held bound is attributed to EXPIRY_MIN_TRIPPED")
  void expiryIsAttributed() {
    Map<Transaction.Input, UtxoEntry> base = seededBase();
    Mempool m = new Mempool(base, null, -1, 1 << 20);
    m.setRevalNoopDetector(true);
    m.setCurrentSlot(10);
    // Judged at tip+1 (OWNER 2026-11-02): admitted at 11 < 12; after the block at 11, judged at 12.
    assertInstanceOf(Mempool.Accepted.class, m.admit(standaloneTx(input(0), -1, 12)));

    base.remove(new Transaction.Input(input(40), 0));
    base.put(new Transaction.Input(input(92), 0), UtxoEntry.ofCoin(COIN));
    m.pruneConfirmed(List.of(input(92)), List.of(new Transaction.Input(input(40), 0)), 11);

    assertEquals(1, m.r1DeclineCount(Mempool.R1Decline.EXPIRY_MIN_TRIPPED));
  }

  // ---- confirmedHeld: the one number that settles the ids-intersect-held contradiction ---------

  @Test
  @DisplayName("(-) confirmedHeld distinguishes a foreign block from one that drains held txs")
  void confirmedHeldSettlesTheContradiction() {
    Map<Transaction.Input, UtxoEntry> base = seededBase();
    Mempool m = new Mempool(base, null, -1, 1 << 20);
    m.setCurrentSlot(10);
    byte[] mine = standaloneTx(input(0));
    assertInstanceOf(Mempool.Accepted.class, m.admit(mine));
    assertInstanceOf(Mempool.Accepted.class, m.admit(standaloneTx(input(1))));

    // A foreign block: confirms an id we never held.
    m.pruneConfirmed(List.of(input(93)), 11);
    assertEquals(
        0,
        m.lastConfirmedHeldForTest(),
        "a foreign block drains nothing held — this is the shape the live trace showed");
    assertEquals(2, m.size());

    // A block that confirms one of ours.
    base.remove(new Transaction.Input(input(0), 0));
    m.pruneConfirmed(List.of(txidOf(mine)), 12);
    assertEquals(1, m.lastConfirmedHeldForTest(), "exactly the one held tx it confirmed");
  }

  @Test
  @DisplayName("(+) the summary renders reasons most-frequent-first and never throws when empty")
  void summaryRenders() {
    Mempool m = fresh();
    assertEquals("none", m.r1DeclineSummary());
    m.pruneConfirmed(List.of(input(90)), List.of(), 11);
    m.pruneConfirmed(List.of(input(91)), List.of(), 12);
    assertTrue(m.r1DeclineSummary().startsWith("DETECTOR_OFF:2"), m.r1DeclineSummary());
  }

  // ---- helpers ---------------------------------------------------------------------------------

  private static Mempool fresh() {
    Mempool m = new Mempool(seededBase(), null, -1, 1 << 20);
    m.setCurrentSlot(10);
    return m;
  }

  private static Map<Transaction.Input, UtxoEntry> seededBase() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (int i = 0; i < 100; i++) {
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
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.noCredential())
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
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(w.toByteArray())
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
