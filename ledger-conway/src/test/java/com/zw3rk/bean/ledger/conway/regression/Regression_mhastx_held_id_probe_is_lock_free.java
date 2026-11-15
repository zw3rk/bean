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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.Transaction;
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
 * <b>M-HASTX</b> — the "do I already hold this txid?" probe took the mempool monitor.
 *
 * <p>{@code TxSubmission2Server.unknownIds} calls {@code consumer.hasTx} once <em>per announced
 * txid</em>, and the production consumer ({@code MempoolTxConsumer:118}) answered from {@code
 * Mempool.hasTx}, which is {@code synchronized}. That is the same convoy D2/PERF-11 removed from
 * the depth probe (RCA 2026-08-28: every BLOCKED thread in a 12-sample jstack was waiting on this
 * monitor, which an {@code O(mempool)} revalidate over a 42k pool holds for seconds). Every inbound
 * peer's announce loop queued behind it, once per announced id — and the sibling depth gate in the
 * very same consumer had already been moved off the monitor ({@code sizeLockFree}), so the fix was
 * half-applied.
 *
 * <p>The mirror is maintained in the three {@code accepted} funnels ({@code putAccepted} /
 * {@code removeAccepted} / {@code clearAccepted}) rather than copied at publish time: the published
 * snapshot is republished on every committed mutation, and a {@code Set.copyOf} there would
 * reintroduce the {@code O(mempool)} copy PERF-10 removed.
 *
 * <p>The probe is a <em>hint</em>: a stale "no" costs one redundant fetch that the mempool dedupes,
 * so the mirror is updated in the conservative direction (added after the store, removed before
 * it). {@link #theMirrorTracksTheHeldSetExactly} nevertheless pins that it agrees with the
 * authoritative {@code hasTx} across admit, drain and clear.
 */
final class Regression_mhastx_held_id_probe_is_lock_free {

  @Test
  @Timeout(30)
  @DisplayName("(-) the held-id probe must not block while a writer holds the mempool monitor")
  void heldIdProbeDoesNotBlockBehindTheMonitor() throws Exception {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    for (int i = 0; i < 25; i++) {
      assertTrue(mempool.add(tx(i)));
    }
    assertTrue(mempool.hasTxLockFree(txId(0)), "the published id set tracks the held set");
    assertFalse(mempool.hasTxLockFree(txId(99)), "and only the held set");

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

    // Baseline: the synchronized probe genuinely cannot proceed — this is what every inbound
    // peer's announce loop was on, once per announced txid.
    AtomicBoolean syncDone = new AtomicBoolean(false);
    Thread syncReader =
        new Thread(
            () -> {
              mempool.hasTx(txId(0));
              syncDone.set(true);
            },
            "sync-hasTx");
    syncReader.start();
    syncReader.join(1_000);
    assertFalse(
        syncDone.get(), "synchronized hasTx() must block — otherwise this test proves nothing");

    AtomicBoolean lockFreeDone = new AtomicBoolean(false);
    Thread probe =
        new Thread(
            () -> {
              assertTrue(mempool.hasTxLockFree(txId(0)));
              assertFalse(mempool.hasTxLockFree(txId(99)));
              lockFreeDone.set(true);
            },
            "lock-free-hasTx");
    probe.start();
    probe.join(3_000);
    assertTrue(
        lockFreeDone.get(),
        "the held-id probe blocked on the mempool monitor — inbound announce loops queue behind"
            + " ingest, once per announced txid (the D2/PERF-11 convoy)");

    release.countDown();
    holder.join(5_000);
    syncReader.join(5_000);
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) the published id set agrees with the authoritative held set")
  void theMirrorTracksTheHeldSetExactly() {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    for (int i = 0; i < 10; i++) {
      assertTrue(mempool.add(tx(i)));
    }
    for (int i = 0; i < 12; i++) {
      assertEquals(
          mempool.hasTx(txId(i)),
          mempool.hasTxLockFree(txId(i)),
          "after admit, the mirror must agree on id " + i);
      assertEquals(i < 10, mempool.hasTxLockFree(txId(i)), "and be right about it: id " + i);
    }

    // The removal funnel: a drained id must leave the mirror, or the announce loop would refuse to
    // re-fetch a transaction the mempool no longer holds.
    mempool.remove(List.of(txId(2), txId(5), txId(7)));
    for (int i = 0; i < 12; i++) {
      assertEquals(
          mempool.hasTx(txId(i)), mempool.hasTxLockFree(txId(i)), "after a drain, id " + i);
    }
    assertFalse(mempool.hasTxLockFree(txId(5)), "the drained id is gone");
    assertTrue(mempool.hasTxLockFree(txId(6)), "its neighbour is not");

    // The clear/rebuild funnel: a full revalidate clears the held map and re-adds the survivors.
    mempool.revalidate();
    for (int i = 0; i < 12; i++) {
      assertEquals(
          mempool.hasTx(txId(i)), mempool.hasTxLockFree(txId(i)), "after a rebuild, id " + i);
    }

    // And it comes back: the clear must not leave the mirror wedged empty (or wedged full).
    assertTrue(mempool.add(tx(2)));
    assertTrue(mempool.hasTxLockFree(txId(2)), "re-admitted after the rebuild");
    assertFalse(mempool.hasTxLockFree(txId(11)), "and nothing else came back with it");
  }

  // ---- harness ----------------------------------------------------------------------------------

  /** The real id of tx {@code n}: the hash of its body (HC29). */
  private static byte[] txId(int n) {
    return MempoolTxs.txId(typed(n));
  }

  private static Mempool.Tx tx(int n) {
    return MempoolTxs.of(typed(n));
  }

  /** Tx {@code n}; its coin carries n, so distinct n are distinct transactions. */
  private static Transaction typed(int n) {
    byte[] noCredential = new byte[29];
    Arrays.fill(noCredential, (byte) 0x80);
    return new Transaction(
        Blake2b.hash256(ByteBuffer.allocate(4).putInt(n).array()),
        List.of(),
        List.of(new Transaction.Output(noCredential, Transaction.Value.ada(1L + n))),
        0);
  }
}
