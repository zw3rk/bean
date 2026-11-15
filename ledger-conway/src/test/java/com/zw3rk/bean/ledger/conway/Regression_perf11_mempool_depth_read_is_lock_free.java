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
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * <b>Chain selection blocked behind mempool ingest.</b>
 *
 * <p>Observed live on the magic-164 producer under a transaction flood (2026-08-28, 12 jstack
 * samples): every BLOCKED thread state in the sample was {@code MultiPeerFollower
 * .selectAndMaybeSwitch → … → Mempool.size}, waiting on the mempool monitor. The follower's
 * mempool-depth probe was wired to {@code mempool::size}, which is {@code synchronized}, so the
 * selection tick queued behind whatever held the monitor — an admit, or an {@code O(mempool)}
 * revalidate over a 42k pool.
 *
 * <p>Delaying chain selection is not a throughput problem, it is a correctness one: the documented
 * root cause of this producer's 100% orphan episode (RCA 2026-07-04) was forging on a stale tip
 * after the selection pass fell behind. Ingest load must not be able to hold the tip back.
 *
 * <p>Depth is a heuristic — the follower uses it to decide how hard to work, never to decide what
 * is valid — so the T22 "at most one committed mutation behind" view is exactly the right
 * precision, and it is already published for the forge and the serve path.
 */
final class Regression_perf11_mempool_depth_read_is_lock_free {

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

  @Test
  @Timeout(30)
  @DisplayName("(-) the depth probe must not block while a writer holds the mempool monitor")
  void depthReadDoesNotBlockBehindTheMonitor() throws Exception {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    for (int i = 0; i < 25; i++) {
      assertTrue(mempool.add(tx(i)));
    }
    assertEquals(25, mempool.sizeLockFree(), "the published depth tracks the held set");

    CountDownLatch held = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Thread holder =
        new Thread(
            () -> {
              synchronized (mempool) {
                held.countDown();
                try {
                  release.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                  Thread.currentThread().interrupt();
                }
              }
            },
            "monitor-holder");
    holder.start();
    assertTrue(held.await(5, TimeUnit.SECONDS), "helper took the monitor");

    // Baseline: the synchronized read genuinely cannot proceed — this is what the follower was on.
    AtomicBoolean syncDone = new AtomicBoolean(false);
    Thread syncReader = new Thread(() -> { mempool.size(); syncDone.set(true); }, "sync-size");
    syncReader.start();
    syncReader.join(1_000);
    assertFalse(
        syncDone.get(), "synchronized size() must block — otherwise this test proves nothing");

    // The lock-free probe must answer regardless.
    AtomicBoolean lockFreeDone = new AtomicBoolean(false);
    Thread probe =
        new Thread(
            () -> {
              assertEquals(25, mempool.sizeLockFree());
              lockFreeDone.set(true);
            },
            "lock-free-depth");
    probe.start();
    probe.join(3_000);
    assertTrue(
        lockFreeDone.get(),
        "the depth probe blocked on the mempool monitor — chain selection can be held back by"
            + " transaction ingest, which is how this producer forged on a stale tip");

    release.countDown();
    holder.join(5_000);
    syncReader.join(5_000);
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) the depth tracks admits and removals, within one committed mutation")
  void depthTracksTheHeldSet() {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    assertEquals(0, mempool.sizeLockFree(), "empty to start");
    for (int i = 0; i < 40; i++) {
      assertTrue(mempool.add(tx(i)));
    }
    assertEquals(mempool.size(), mempool.sizeLockFree(), "agrees with the synchronized read");
    assertEquals(40, mempool.sizeLockFree());

    mempool.remove(List.of(tx(0).transaction().txId(), tx(1).transaction().txId()));
    assertEquals(38, mempool.sizeLockFree(), "a drain is reflected too");
    assertEquals(mempool.size(), mempool.sizeLockFree());
  }
}
