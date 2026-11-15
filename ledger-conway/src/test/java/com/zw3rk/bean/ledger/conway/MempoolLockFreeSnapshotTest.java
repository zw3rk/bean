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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * T22 — the block forge's <b>lock-free</b> mempool build-read ({@link Mempool#forgeSnapshot()}). It
 * must never block on the mempool monitor, so under a tx flood (N2C ingest + TxSubmission2
 * diffusion writers hammering the {@code synchronized} admit/remove path, each holding the monitor
 * for per-tx Ed25519 / phase-2 validation) the forge can still snapshot the tx set and build blocks
 * instead of starving. This test pins the three properties the fix must hold:
 *
 * <ol>
 *   <li><b>Non-blocking read</b> — {@code forgeSnapshot()} returns while another thread holds the
 *       mempool monitor (the exact condition on which every {@code synchronized} reader blocks).
 *   <li><b>Internal consistency</b> — every snapshot is an immutable, point-in-time view with no
 *       torn state (no nulls, no duplicate ids, no {@code ConcurrentModificationException}) even
 *       while N writers mutate the mempool concurrently.
 *   <li><b>Writers unimpeded</b> — writers keep making progress (the forge's read never blocks
 *       them), and the forge keeps reading fresh views.
 * </ol>
 */
final class MempoolLockFreeSnapshotTest {

  private static byte[] id(int n) {
    return Blake2b.hash256(ByteBuffer.allocate(4).putInt(n).array());
  }

  private static Transaction.Output out(long coin) {
    byte[] noCredential = new byte[29];
    Arrays.fill(noCredential, (byte) 0x80); // bootstrap header — spendable without a vkey witness
    return new Transaction.Output(noCredential, Transaction.Value.ada(coin));
  }

  /**
   * Tx {@code n}: no inputs, so a relaxed mempool admits it on witness validity alone. Its output
   * carries {@code n} so distinct {@code n} are distinct transactions (the id is the body hash).
   */
  private static Mempool.Tx tx(int n) {
    Transaction t = new Transaction(id(n), List.of(), List.of(out(1000L + n)), 0);
    return MempoolTxs.of(t);
  }

  @Test
  @DisplayName("forgeSnapshot() returns lock-free while a writer holds the mempool monitor")
  void forgeSnapshotDoesNotBlockWhileTheMonitorIsHeld() throws Exception {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    assertTrue(mempool.add(tx(1)), "seed tx accepted");
    assertEquals(1, mempool.forgeSnapshot().size(), "the committed tx is published to the forge");

    CountDownLatch monitorHeld = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    // Hold the mempool's monitor on a helper thread — the SAME monitor every synchronized
    // admit/remove/snapshot uses — standing in for a writer parked mid-validation under the lock.
    Thread holder =
        new Thread(
            () -> {
              synchronized (mempool) {
                monitorHeld.countDown();
                try {
                  release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                  Thread.currentThread().interrupt();
                }
              }
            },
            "monitor-holder");
    holder.start();
    assertTrue(monitorHeld.await(2, TimeUnit.SECONDS), "helper acquired the monitor");

    // Baseline: a synchronized read from another thread MUST block while the monitor is held.
    AtomicBoolean syncReadDone = new AtomicBoolean(false);
    Thread syncReader =
        new Thread(
            () -> { // synchronized size() — cannot proceed under the hold
              mempool.size();
              syncReadDone.set(true);
            },
            "sync-reader");
    syncReader.start();

    // The lock-free forge read MUST return immediately even though the monitor is held.
    AtomicReference<List<Mempool.Tx>> got = new AtomicReference<>();
    AtomicLong elapsedMs = new AtomicLong(-1);
    Thread forge =
        new Thread(
            () -> {
              long t0 = System.nanoTime();
              got.set(mempool.forgeSnapshot());
              elapsedMs.set((System.nanoTime() - t0) / 1_000_000L);
            },
            "forge-reader");
    forge.start();
    forge.join(2000);

    assertTrue(elapsedMs.get() >= 0, "forgeSnapshot returned (did not deadlock)");
    assertTrue(
        elapsedMs.get() < 1000,
        "forgeSnapshot returned lock-free (" + elapsedMs.get() + "ms) while the monitor was held");
    assertNotNull(got.get(), "forge got a snapshot");
    assertEquals(1, got.get().size(), "the lock-free snapshot still sees the committed tx");

    // The synchronized reader is genuinely blocked (proving the monitor is really held), and only
    // completes once we release it — the contrast that makes the lock-free result meaningful.
    Thread.sleep(150);
    assertFalse(syncReadDone.get(), "a synchronized read is blocked by the held monitor");

    release.countDown();
    holder.join(2000);
    syncReader.join(2000);
    assertTrue(syncReadDone.get(), "the synchronized read completes once the monitor is released");
  }

  @Test
  @DisplayName("the forge snapshot is immutable (a consistent point-in-time view)")
  void forgeSnapshotIsImmutable() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    assertTrue(mempool.add(tx(7)));
    List<Mempool.Tx> snap = mempool.forgeSnapshot();
    assertThrows(
        UnsupportedOperationException.class,
        () -> snap.add(tx(8)),
        "the published snapshot must be unmodifiable");
  }

  @Test
  @DisplayName("the forge snapshot reflects committed adds and removes")
  void forgeSnapshotReflectsCommittedMutations() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    assertEquals(0, mempool.forgeSnapshot().size(), "empty before any admit");
    Mempool.Tx t1 = tx(1);
    Mempool.Tx t2 = tx(2);
    assertTrue(mempool.add(t1));
    assertTrue(mempool.add(t2));
    assertEquals(2, mempool.forgeSnapshot().size(), "both committed adds are visible");
    mempool.remove(List.of(t1.transaction().txId()));
    assertEquals(1, mempool.forgeSnapshot().size(), "the removed tx is gone");
    assertTrue(
        HexFormat.of()
            .formatHex(mempool.forgeSnapshot().get(0).transaction().txId())
            .equals(HexFormat.of().formatHex(t2.transaction().txId())),
        "the surviving tx is the one that was not removed");
  }

  @Test
  @DisplayName("concurrent writers never tear the forge snapshot; writers and forge both progress")
  void concurrentWritersNeverTearForgeSnapshot() throws Exception {
    Mempool mempool = Mempool.witnessesValid(256 << 20); // ample budget — churn, not eviction
    int writers = 6;
    int window = 200; // per-writer sliding window: keeps the held set bounded (add + drain)
    long runMillis = 1200;

    AtomicReference<Throwable> firstError = new AtomicReference<>();
    AtomicLong addCount = new AtomicLong();
    AtomicLong removeCount = new AtomicLong();
    AtomicLong snapCount = new AtomicLong();
    AtomicInteger maxSeenSize = new AtomicInteger();
    CountDownLatch go = new CountDownLatch(1);
    long deadline = System.nanoTime() + runMillis * 1_000_000L;

    Thread[] threads = new Thread[writers + 1];

    // N writer threads: each hammers add() on its own disjoint id space and drains its oldest,
    // so the mempool is under continuous concurrent structural mutation.
    for (int w = 0; w < writers; w++) {
      final int base = (w + 1) * 10_000_000;
      threads[w] =
          new Thread(
              () -> {
                try {
                  go.await();
                  Deque<byte[]> mine = new ArrayDeque<>();
                  int n = 0;
                  while (System.nanoTime() < deadline) {
                    Mempool.Tx held = tx(base + (n++));
                    if (mempool.add(held)) {
                      addCount.incrementAndGet();
                      mine.addLast(held.transaction().txId());
                    }
                    if (mine.size() > window) {
                      mempool.remove(List.of(mine.removeFirst()));
                      removeCount.incrementAndGet();
                    }
                  }
                } catch (Throwable t) {
                  firstError.compareAndSet(null, t);
                }
              },
              "writer-" + w);
    }

    // The forge thread: read the lock-free snapshot in a tight loop and assert every view is a
    // consistent immutable set — no nulls, no duplicate ids, no ConcurrentModificationException.
    threads[writers] =
        new Thread(
            () -> {
              try {
                go.await();
                while (System.nanoTime() < deadline) {
                  List<Mempool.Tx> snap = mempool.forgeSnapshot();
                  assertNotNull(snap, "snapshot never null");
                  Set<String> seen = new HashSet<>(snap.size() * 2);
                  for (Mempool.Tx tx : snap) { // iterating a torn/live map would throw or NPE here
                    assertNotNull(tx, "no null tx in a snapshot");
                    assertNotNull(tx.transaction(), "no null transaction");
                    String hex = HexFormat.of().formatHex(tx.transaction().txId());
                    assertTrue(seen.add(hex), "a consistent snapshot holds no duplicate id");
                  }
                  maxSeenSize.accumulateAndGet(snap.size(), Math::max);
                  snapCount.incrementAndGet();
                }
              } catch (Throwable t) {
                firstError.compareAndSet(null, t);
              }
            },
            "forge");

    for (Thread t : threads) {
      t.start();
    }
    go.countDown(); // release all threads together
    for (Thread t : threads) {
      t.join(10_000);
      assertFalse(t.isAlive(), "thread " + t.getName() + " finished (no deadlock on the mempool)");
    }

    assertNull(firstError.get(), () -> "concurrent access surfaced an error: " + firstError.get());
    assertTrue(addCount.get() > 0, "writers made progress (adds committed)");
    assertTrue(removeCount.get() > 0, "writers drained too (removes committed)");
    assertTrue(snapCount.get() > 0, "the forge kept reading snapshots");
    assertTrue(maxSeenSize.get() > 0, "the forge observed a non-empty, freshly-published mempool");
  }
}
