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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * <b>An announce round used to cost O(mempool) allocation, per peer, per mempool mutation.</b>
 *
 * <p>Profiling the magic-164 producer under a transaction flood (2026-08-28, 18 jstack samples)
 * put {@code entriesFrom} at ~29% of application CPU — second only to a full UTxO scan. With a
 * ~45k backlog it hex-formatted every txid into a fresh 64-char {@link String}, built a 45k-entry
 * {@code LinkedHashSet}, and ran an O(n) {@code retainAll} — in order to return <em>at most three
 * transactions</em>. Measured: 4.42 ms and 5.6 MB of garbage per pass. Every mempool INSERT
 * signals all ~26 peer loops, so one submitted transaction paid that cost twenty-six times, and
 * the resulting ~0.8 GB/s allocation rate kept a G1 concurrent thread at 74% of a core.
 *
 * <p>None of that work was needed. The dedup set only has to be pruned when it could exceed the
 * live snapshot — i.e. after a DRAIN (~3/min), not after an insert — and a round that has already
 * filled its quota does not need to keep scanning.
 *
 * <p>This pins the cost as ALLOCATION rather than wall-clock, which is what the profile actually
 * indicted and what does not go flaky on a loaded CI box.
 */
final class Regression_perf10_announce_round_is_allocation_cheap {

  private static final int MEMPOOL_SIZE = 5_000;
  private static final int ROUNDS = 20;

  /** Pre-fix this is ~840 KB per round (5k hex Strings + a 10k-capacity LinkedHashSet). */
  private static final long BUDGET_BYTES_PER_ROUND = 32 * 1024;

  private static long allocatedBytes() {
    var bean = ManagementFactory.getThreadMXBean();
    Assumptions.assumeTrue(
        bean instanceof com.sun.management.ThreadMXBean, "no allocation counters on this JVM");
    var sun = (com.sun.management.ThreadMXBean) bean;
    Assumptions.assumeTrue(sun.isThreadAllocatedMemorySupported(), "allocation counters disabled");
    sun.setThreadAllocatedMemoryEnabled(true);
    return sun.getThreadAllocatedBytes(Thread.currentThread().getId());
  }

  @Test
  @DisplayName("(-) a re-announce round over an unchanged mempool must not cost O(mempool) garbage")
  void steadyStateAnnounceRoundAllocatesAlmostNothing() {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    MempoolTxProvider provider = MempoolTxProvider.unsafeAllowRelaxed(mempool);
    for (int i = 0; i < MEMPOOL_SIZE; i++) {
      assertTrue(mempool.add(Mempool.Tx.decode(standaloneTx(input(i)))), "seeded");
    }
    // Announce the whole pool first: after this every txid is in the dedup set, which is the
    // steady state of a long-lived duplex under load.
    assertEquals(MEMPOOL_SIZE, provider.entriesFrom(0, MEMPOOL_SIZE).size());

    long before = allocatedBytes();
    for (int round = 0; round < ROUNDS; round++) {
      assertTrue(provider.entriesFrom(0, 10).isEmpty(), "nothing new to announce");
    }
    long perRound = (allocatedBytes() - before) / ROUNDS;

    assertTrue(
        perRound < BUDGET_BYTES_PER_ROUND,
        "an announce round over an unchanged "
            + MEMPOOL_SIZE
            + "-tx mempool allocated "
            + perRound
            + " bytes; budget is "
            + BUDGET_BYTES_PER_ROUND
            + ". Every peer pays this on every mempool mutation.");
  }

  @Test
  @DisplayName("(+) a fresh tx is still announced exactly once, and only once, after the cheap path")
  void aFreshTxIsStillAnnouncedAfterTheShortCircuit() {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    MempoolTxProvider provider = MempoolTxProvider.unsafeAllowRelaxed(mempool);
    for (int i = 0; i < 100; i++) {
      mempool.add(Mempool.Tx.decode(standaloneTx(input(i))));
    }
    assertEquals(100, provider.entriesFrom(0, 1000).size());
    assertTrue(provider.entriesFrom(0, 1000).isEmpty(), "the short-circuit engages");

    // A new arrival must break the short-circuit — this is the LF-7/#186 failure mode if it does
    // not: a locally submitted tx that is accepted, retained, and never diffused.
    mempool.add(Mempool.Tx.decode(standaloneTx(input(1000))));
    List<TxProvider.Entry> fresh = provider.entriesFrom(0, 1000);
    assertEquals(1, fresh.size(), "the new tx must still be announced");
    assertTrue(provider.entriesFrom(0, 1000).isEmpty(), "and not re-announced");
  }

  @Test
  @DisplayName("(+) a capped round leaves the remainder announceable on the next round")
  void aRoundThatHitsItsQuotaDoesNotShortCircuitTheRest() {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    MempoolTxProvider provider = MempoolTxProvider.unsafeAllowRelaxed(mempool);
    for (int i = 0; i < 50; i++) {
      mempool.add(Mempool.Tx.decode(standaloneTx(input(i))));
    }
    int served = 0;
    for (int round = 0; round < 20 && served < 50; round++) {
      served += provider.entriesFrom(0, 3).size();
    }
    assertEquals(50, served, "every tx must eventually be announced despite the per-round cap");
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
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(1_000_000)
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

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
