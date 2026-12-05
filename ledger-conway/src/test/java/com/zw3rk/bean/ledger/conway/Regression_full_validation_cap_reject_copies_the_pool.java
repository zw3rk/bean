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
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * <b>In FULL-validation mode, every rejection at the tx-count cap copied and hex-scanned the whole
 * pool.</b> (I3, {@code lode/plan/mempool-flood-ingest-and-diffusion.md} §2.2.)
 *
 * <p>PERF-15 ({@link Regression_perf15_cap_rejects_without_copying_the_pool}) gave the RELAXED
 * admit branch an O(1) no-victim early exit. The live magic-164 producer runs <em>full</em>
 * validation, and that branch dispatches straight into {@code admitWithEviction}: each of the
 * ~420/s cap rejections during the 2026-08-29 all-local flood paid a 10,000-element {@code new
 * ArrayList<>(accepted.values())} copy plus {@code selectNonLocalVictims} hex-formatting every held
 * txid — ~4.2M hex-formats+probes a second — all inside the global mempool monitor that {@code
 * hasTx}, {@code size()} and every N2C submit queue behind, convoying against the 3.4–7.5 s
 * revalidate holds.
 *
 * <p>The decision needs none of it: when the candidate fits the byte budget, the byte step evicts
 * nothing, so the count-shed sees the whole held set — and when every held tx is local-origin there
 * is provably no victim ({@code localOriginIds.size() == accepted.size()}). The reject is decidable
 * in O(1), before any copy, with the identical reason string.
 *
 * <p>(&minus;) pins the cost: a full-validation cap rejection must not allocate a copy of the pool.
 * (+) pins the semantics: the same submissions are rejected with the same reason and the pool is
 * untouched, and a pool that DOES hold a relayed victim still sheds it through the full path — the
 * fast exit must never fire when a victim exists.
 */
final class Regression_full_validation_cap_reject_copies_the_pool {

  private static final int CAP = 4_000;
  private static final int REJECTS = 300;

  /**
   * Pre-fix each rejection copied 4,000 entries (~32 KB of array) and hex-formatted all 4,000 held
   * txids (~400 KB of strings). Post-fix the cost is one decode of the ~130-byte candidate.
   */
  private static final long BUDGET_BYTES_PER_REJECT = 24 * 1024;

  private static long allocated() {
    var bean = ManagementFactory.getThreadMXBean();
    Assumptions.assumeTrue(bean instanceof com.sun.management.ThreadMXBean, "no counters");
    var sun = (com.sun.management.ThreadMXBean) bean;
    sun.setThreadAllocatedMemoryEnabled(true);
    return sun.getThreadAllocatedBytes(Thread.currentThread().getId());
  }

  @Test
  @DisplayName("(-) a FULL-validation rejection at the cap must not cost a copy of the whole pool")
  void rejectingAtTheCapInFullValidationIsCheap() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (int i = 0; i < CAP + REJECTS; i++) {
      base.put(new Transaction.Input(input(i), 0), UtxoEntry.ofCoin(2_000_000));
    }
    // Full validation (a live base, admitWithEviction is the eviction path), generous byte budget
    // so ONLY the count cap can bind — the measured flood shape (10k small txs ≪ 128 MiB).
    Mempool mempool = new Mempool(base, null, -1, 1 << 26);
    // Owner Decision 5B arms the bounded I6+I8 shed by default, which would shed (and admit)
    // where this test pins the legacy fast-exit reject; disarm both for the pre-5B posture.
    mempool.setAtCapShedOldest(false);
    mempool.setAtCapShedLeafFallback(false);
    mempool.setMaxTxCount(CAP);
    for (int i = 0; i < CAP; i++) {
      assertInstanceOf(
          Mempool.Accepted.class,
          mempool.admit(standaloneTx(input(i)), true),
          "filled to the cap with LOCAL-origin transactions");
    }
    assertEquals(CAP, mempool.size(), "at the cap");

    // Measure the REAL admit path: build the candidate outside the measured region and time only
    // admit(). Every held tx arrived local-origin, exactly as under the all-local flood, so no
    // victim can ever be found and every one of these admissions is rejected at the cap.
    long total = 0;
    for (int i = 0; i < REJECTS; i++) {
      byte[] raw = standaloneTx(input(CAP + i));
      long before = allocated();
      Mempool.Result r = mempool.admit(raw, true);
      total += allocated() - before;
      assertInstanceOf(Mempool.Rejected.class, r, "at the cap with no shed candidate: rejected");
    }
    long perReject = total / REJECTS;

    assertTrue(
        perReject < BUDGET_BYTES_PER_REJECT,
        "deciding one FULL-validation cap rejection over a "
            + CAP
            + "-entry pool allocated "
            + perReject
            + " bytes; budget "
            + BUDGET_BYTES_PER_REJECT
            + ". At ~420 rejects/s under the monitor this was the lock convoy.");
  }

  @Test
  @DisplayName("(+) the O(1) reject is byte-identical: same reason string, pool untouched")
  void theRejectIsByteIdenticalToTheSlowPath() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (int i = 0; i < 4; i++) {
      base.put(new Transaction.Input(input(i), 0), UtxoEntry.ofCoin(2_000_000));
    }
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    // Pre-5B posture for the legacy fast-exit reject string parity; see above.
    mempool.setAtCapShedOldest(false);
    mempool.setAtCapShedLeafFallback(false);
    mempool.setMaxTxCount(2);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(0)), true));
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(1)), true));
    assertEquals(2, mempool.size(), "two local txs at the cap");

    byte[] candidate = standaloneTx(input(2));
    Mempool.Result result = mempool.admit(candidate, false);
    Mempool.Rejected rejected = assertInstanceOf(Mempool.Rejected.class, result);
    assertEquals(
        "mempool tx-count budget exceeded (2); no non-local transaction available to shed",
        rejected.reason(),
        "the O(1) exit must reject with EXACTLY the reason the slow path produced");
    assertEquals(2, mempool.size(), "nothing was evicted");
    assertTrue(mempool.hasTx(txidOf(standaloneTx(input(0)))));
    assertTrue(mempool.hasTx(txidOf(standaloneTx(input(1)))));
    assertFalse(mempool.hasTx(txidOf(candidate)), "the rejected candidate was never stored");
  }

  @Test
  @DisplayName("(+) a relayed victim still sheds through the full path — the fast exit must not lie")
  void aRelayedVictimStillShedsThroughTheFullPath() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (int i = 0; i < 4; i++) {
      base.put(new Transaction.Input(input(i), 0), UtxoEntry.ofCoin(2_000_000));
    }
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setMaxTxCount(2);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(0)), true));
    assertInstanceOf(
        Mempool.Accepted.class, mempool.admit(standaloneTx(input(1)), false), "one RELAYED tx");
    assertEquals(2, mempool.size(), "local + relayed at the cap");

    // A victim exists (the relayed tx), so the O(1) exit must NOT fire: the full path sheds the
    // relayed tx (never the local one) and admits the candidate.
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(standaloneTx(input(2)), false));
    assertEquals(2, mempool.size());
    assertTrue(mempool.hasTx(txidOf(standaloneTx(input(0)))), "the local-origin tx is never shed");
    assertFalse(mempool.hasTx(txidOf(standaloneTx(input(1)))), "the relayed tx was the victim");
    assertTrue(mempool.hasTx(txidOf(standaloneTx(input(2)))), "the candidate was admitted");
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
