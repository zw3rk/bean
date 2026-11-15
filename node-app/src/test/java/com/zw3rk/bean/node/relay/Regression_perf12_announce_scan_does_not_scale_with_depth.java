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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * <b>Ingest throughput fell as the backlog grew, because every insert made every peer rescan the
 * whole pool.</b>
 *
 * <p>A 30-minute flood against the magic-164 producer (2026-08-28) accepted ~183 tx/s in the first
 * five seconds and decayed monotonically — 181 at 2 min, 126 at 5 min, 114 at 10 min, 80 at 20 min,
 * 58 at 30 min — as the mempool filled. Throughput was inversely proportional to depth. The node
 * can clearly do 183 tx/s; it just could not hold it.
 *
 * <p>Mechanism: every INSERT bumps the change version and signals every waiting TxSubmission2 peer
 * loop, and each loop then walked the ENTIRE snapshot looking for entries it had not announced.
 * With ~26 peers that is 26 × O(depth) per submitted transaction. PERF-10 made each step much
 * cheaper but left the order untouched, so the decay survived it.
 *
 * <p>Fix: the published snapshot's indices are stable for as long as its backing prefix is (they
 * only shift when a DRAIN forces a rebuild), so a peer can remember where it stopped and resume
 * there. On a rebuild the generation changes and the scan restarts from the beginning — correctness
 * still rests on the txid dedup set, never on the cursor.
 */
final class Regression_perf12_announce_scan_does_not_scale_with_depth {

  private static final int DEEP = 20_000;
  private static final int ROUNDS = 200;

  /** Pre-fix each round walked all 20k entries; post-fix it walks the one new tx. */
  private static final long BUDGET_BYTES_PER_ROUND = 2 * 1024;

  private static long allocated() {
    var b = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
    b.setThreadAllocatedMemoryEnabled(true);
    return b.getThreadAllocatedBytes(Thread.currentThread().getId());
  }

  @Test
  @DisplayName("(-) announcing one new tx must not cost a walk of the whole backlog")
  void steadyStateAnnounceIsProportionalToNewWorkNotDepth() {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    MempoolTxProvider provider = MempoolTxProvider.unsafeAllowRelaxed(mempool);
    for (int i = 0; i < DEEP; i++) {
      assertTrue(mempool.add(Mempool.Tx.decode(standaloneTx(input(i)))), "seeded");
    }
    assertEquals(DEEP, provider.entriesFrom(0, DEEP).size(), "announce the backlog once");

    // Measure ONLY the announce round. Building and decoding the transaction allocates far more
    // than the scan does, and folding that in would make the budget meaningless.
    long total = 0;
    for (int r = 0; r < ROUNDS; r++) {
      assertTrue(mempool.add(Mempool.Tx.decode(standaloneTx(input(DEEP + r)))));
      long before = allocated();
      assertEquals(1, provider.entriesFrom(0, 10).size(), "exactly the one new tx");
      total += allocated() - before;
    }
    long perRound = total / ROUNDS;

    assertTrue(
        perRound < BUDGET_BYTES_PER_ROUND,
        "announcing one new tx into a "
            + DEEP
            + "-deep mempool cost "
            + perRound
            + " bytes; budget "
            + BUDGET_BYTES_PER_ROUND
            + ". Every peer pays this per submitted tx, which is why throughput decayed with depth.");
  }

  @Test
  @DisplayName("(+) a drain re-indexes the snapshot and the cursor must not skip anything")
  void aDrainResetsTheCursorAndNothingIsSkipped() {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    MempoolTxProvider provider = MempoolTxProvider.unsafeAllowRelaxed(mempool);
    for (int i = 0; i < 20; i++) {
      assertTrue(mempool.add(Mempool.Tx.decode(standaloneTx(input(i)))));
    }
    assertEquals(20, provider.entriesFrom(0, 100).size());

    // Drain from the HEAD: every surviving entry shifts down, so an index cursor is now stale.
    mempool.remove(List.of(txIdOf(0), txIdOf(1), txIdOf(2), txIdOf(3), txIdOf(4)));
    // Nothing new was added, so nothing may be announced — and nothing may be re-announced either.
    assertEquals(0, provider.entriesFrom(0, 100).size(), "a drain alone announces nothing");

    // A genuinely new tx after the re-index must still be found.
    assertTrue(mempool.add(Mempool.Tx.decode(standaloneTx(input(999)))));
    List<TxProvider.Entry> fresh = provider.entriesFrom(0, 100);
    assertEquals(1, fresh.size(), "the post-drain arrival must be announced");
    assertTrue(Arrays.equals(txIdOf(999), fresh.get(0).txId()), "and it must be the right one");
  }

  @Test
  @DisplayName("(+) a capped round resumes exactly where it stopped")
  void aCappedRoundResumesFromTheCursor() {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    MempoolTxProvider provider = MempoolTxProvider.unsafeAllowRelaxed(mempool);
    for (int i = 0; i < 47; i++) {
      assertTrue(mempool.add(Mempool.Tx.decode(standaloneTx(input(i)))));
    }
    int served = 0;
    for (int r = 0; r < 40 && served < 47; r++) {
      served += provider.entriesFrom(0, 3).size();
    }
    assertEquals(47, served, "every tx announced exactly once across capped rounds");
    assertEquals(0, provider.entriesFrom(0, 100).size(), "and none re-announced");
  }

  private static byte[] txIdOf(int i) {
    return Mempool.Tx.decode(standaloneTx(input(i))).transaction().txId();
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

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
