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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * <b>At the tx-count cap, every rejected admission copied the whole mempool first.</b>
 *
 * <p>The shed path builds {@code new ArrayList<>(accepted.values())} and scans it for a NON-LOCAL
 * transaction to evict. Under the all-local flood this cap exists for there are never any: every
 * held transaction arrived over N2C. So each admission pays an O(cap) copy and an O(cap) scan only
 * to conclude what the held set already knows — that nothing can be shed — and reject.
 *
 * <p>At a 10 000 cap and 200 submissions a second that is two million pointer copies a second,
 * burnt on the path that is supposed to be the CHEAP one. Backpressure should cost less than
 * acceptance, not more.
 *
 * <p>The set of local-origin ids is already maintained; when it covers the whole held set there is
 * provably no victim, and the answer needs no copy at all.
 */
final class Regression_perf15_cap_rejects_without_copying_the_pool {

  private static final int CAP = 4_000;
  private static final int REJECTS = 300;

  /** Pre-fix each rejection copied 4 000 entries (~32 KB of array) plus the scan's hex strings. */
  private static final long BUDGET_BYTES_PER_REJECT = 24 * 1024;

  private static Mempool.Tx tx(int n) {
    byte[] id = Blake2b.hash256(ByteBuffer.allocate(4).putInt(n).array());
    byte[] noCredential = new byte[29];
    Arrays.fill(noCredential, (byte) 0x80);
    Transaction t =
        new Transaction(
            id,
            List.of(),
            // The coin carries n: the id is the body hash, so distinct n are distinct txs.
            List.of(new Transaction.Output(noCredential, Transaction.Value.ada(1L + n))),
            0);
    return MempoolTxs.of(t);
  }

  private static long allocated() {
    var bean = ManagementFactory.getThreadMXBean();
    Assumptions.assumeTrue(bean instanceof com.sun.management.ThreadMXBean, "no counters");
    var sun = (com.sun.management.ThreadMXBean) bean;
    sun.setThreadAllocatedMemoryEnabled(true);
    return sun.getThreadAllocatedBytes(Thread.currentThread().getId());
  }

  @Test
  @DisplayName("(-) a rejection at the cap must not cost a copy of the whole pool")
  void rejectingAtTheCapIsCheap() {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    mempool.setMaxTxCount(CAP);
    // Fill through admit(..., localOrigin=true): add() marks a transaction RELAYED, which would
    // make every entry shed-eligible and defeat the very case this measures.
    for (int i = 0; i < CAP; i++) {
      assertTrue(
          mempool.admit(standaloneTx(input(i)), true) instanceof Mempool.Accepted,
          "filled to the cap with LOCAL-origin transactions");
    }
    assertEquals(CAP, mempool.size(), "at the cap");

    // Measure the REAL admit path, not a helper: build the transaction outside the measured
    // region (its CBOR encode allocates far more than the decision does) and time only admit().
    // Every held tx here arrived local-origin, exactly as under an all-local flood, so no victim
    // can ever be found and every one of these admissions is rejected at the cap.
    long total = 0;
    for (int i = 0; i < REJECTS; i++) {
      byte[] raw = standaloneTx(input(CAP + i));
      long before = allocated();
      Mempool.Result r = mempool.admit(raw, true);
      total += allocated() - before;
      assertTrue(r instanceof Mempool.Rejected, "at the cap with no shed candidate: rejected");
    }
    long perReject = total / REJECTS;

    assertTrue(
        perReject < BUDGET_BYTES_PER_REJECT,
        "deciding one cap rejection over a "
            + CAP
            + "-entry pool allocated "
            + perReject
            + " bytes; budget "
            + BUDGET_BYTES_PER_REJECT
            + ". At 200 submissions a second this is the hot path under overload.");
  }

  private static byte[] input(int i) {
    byte[] id = new byte[32];
    id[0] = (byte) i;
    id[1] = (byte) (i >> 8);
    id[2] = (byte) (i >> 16);
    return id;
  }

  private static byte[] standaloneTx(byte[] inputId) {
    byte[] body =
        new CborWriter().writeMapHeader(3).writeUInt(0).writeArrayHeader(1).writeArrayHeader(2)
            .writeBytes(inputId).writeUInt(0).writeUInt(1).writeArrayHeader(1).writeMapHeader(2)
            .writeUInt(0).writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10)).writeUInt(1).writeUInt(1_000_000)
            .writeUInt(2).writeUInt(0).toByteArray();
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter().writeArrayHeader(4).writeEncoded(body).writeEncoded(wits)
        .writeBool(true).writeNull().toByteArray();
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  @DisplayName("(+) a pool holding relayed txs can still shed them — the fast path must not lie")
  void aRelayedTxIsStillAValidVictim() {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    mempool.setMaxTxCount(10);
    for (int i = 0; i < 10; i++) {
      assertTrue(mempool.add(tx(i)), "relayed (add() is not local-origin)");
    }
    assertTrue(
        mempool.hasSheddableNonLocal(),
        "these arrived relayed, so they ARE shed candidates — the fast path must only fire when"
            + " every held transaction is local-origin");
  }
}
