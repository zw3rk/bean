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
package com.zw3rk.bean.network.mux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * NET5-3: {@code Mux.noteDrained} and the ingress loop must snapshot {@code bufferedIngressBytes()}
 * <b>inside</b> {@code synchronized (sharedLock)}, atomically with the {@code shared.report(...)}
 * update. A snapshot taken outside the lock can go stale between the read and the report: a frame
 * arriving in between is then erased from the node-wide {@link MuxIngressBudget} while remaining
 * buffered in the channel queue.
 *
 * <p>Both adversarial tests hold {@code sharedLock} on the test thread so the mux thread blocks
 * inside the report section; bytes buffered while it is blocked are invisible to a pre-lock
 * snapshot (which the test then asserts on) but visible to the fixed in-lock snapshot.
 */
final class Regression_NET5_3_drain_snapshot_atomic {

  private static final int BLOCK_FETCH = 3;

  private static Object sharedLockOf(Mux mux) throws Exception {
    Field lock = Mux.class.getDeclaredField("sharedLock");
    lock.setAccessible(true);
    return lock.get(mux);
  }

  /** An unread transport: the mux under test is never started. */
  private static final class ParkedBearer implements MuxBearer {
    @Override
    public void readFully(byte[] dst, int off, int len) {
      throw new MuxException("parked transport must never be read");
    }

    @Override
    public void writeFully(byte[] src, int off, int len) {}

    @Override
    public void close() {}
  }

  /** Serves exactly one SDU, then parks (blocks) until closed. */
  private static final class OneShotBearer implements MuxBearer {
    private final CountDownLatch closed = new CountDownLatch(1);
    private final CountDownLatch parked = new CountDownLatch(1);
    private final byte[] data;
    private int pos;

    OneShotBearer(byte[] payload) {
      byte[] header = new SduHeader(0, BLOCK_FETCH, false, payload.length).encode();
      data = new byte[header.length + payload.length];
      System.arraycopy(header, 0, data, 0, header.length);
      System.arraycopy(payload, 0, data, header.length, payload.length);
    }

    @Override
    public void readFully(byte[] dst, int off, int len) {
      if (pos + len > data.length) {
        // The second SDU read: in program order the ingress loop reports the first SDU before
        // reaching this read, so parked implies the report has landed.
        parked.countDown();
        try {
          closed.await();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new MuxException("one-shot transport interrupted");
        }
        throw new MuxException("one-shot transport out of frames");
      }
      System.arraycopy(data, pos, dst, off, len);
      pos += len;
    }

    /** Wait until the ingress loop is parked on its second SDU read (its report has landed). */
    void awaitParked() throws InterruptedException {
      assertTrue(parked.await(10, TimeUnit.SECONDS), "ingress loop must park on a second read");
    }

    @Override
    public void writeFully(byte[] src, int off, int len) {}

    @Override
    public void close() {
      closed.countDown();
    }
  }

  private static void awaitBlocked(Thread worker) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (worker.getState() != Thread.State.BLOCKED) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("worker never blocked on sharedLock");
      }
      Thread.sleep(5);
    }
  }

  @Test
  @Timeout(60)
  void noteDrainedSeesBytesBufferedWhileItWaitedForTheLock() throws Exception {
    MuxIngressBudget budget = new MuxIngressBudget(1L << 20);
    Mux mux = new Mux(new ParkedBearer(), 0, Mux.N2N_PROTOCOLS).sharedIngressBudget(budget);
    try {
      MuxChannel channel = mux.channel(BLOCK_FETCH);
      assertEquals(0, channel.bufferedBytes(), "fresh channel buffers nothing");
      Object sharedLock = sharedLockOf(mux);

      byte[] burst = new byte[65536];
      Thread worker;
      synchronized (sharedLock) {
        // The recording thread runs first so its snapshot (if taken outside the lock, pre-fix)
        // observes the empty channel; it then blocks on the lock we hold.
        worker = Thread.ofVirtual().start(mux::noteDrained);
        awaitBlocked(worker);
        // A frame arrives while the recorder is parked: only an in-lock snapshot sees it.
        channel.deliver(burst, 0, burst.length);
        assertEquals(burst.length, channel.bufferedBytes(), "burst must be parked");
      }
      worker.join(5_000);
      assertFalse(worker.isAlive(), "noteDrained must return once the lock is released");
      // The join guarantees the report has landed: the total is exact, no polling.
      assertEquals(
          burst.length,
          budget.totalBytes(),
          "noteDrained must report bytes that arrived while it waited for the lock");
    } finally {
      mux.close();
    }
  }

  @Test
  @Timeout(120)
  void ingressLoopReportsBytesDrainedWhileItWaitedForTheLock() throws Exception {
    // One complete CBOR item (uint 1): the test thread drains it while the ingress loop is
    // parked, so the loop's report must observe the drained (empty) channel. Repeated so a
    // pre-fix run cannot slip through on scheduling luck: the loop's pre-lock snapshot sits
    // back-to-back with its delivery, microseconds ahead of any drain.
    for (int round = 0; round < 5; round++) {
      byte[] payload = {0x01};
      MuxIngressBudget budget = new MuxIngressBudget(1L << 20);
      OneShotBearer link = new OneShotBearer(payload);
      Mux mux = new Mux(link, 0, Mux.N2N_PROTOCOLS).sharedIngressBudget(budget);
      try {
        Object sharedLock = sharedLockOf(mux);
        MuxChannel channel = mux.responderChannel(BLOCK_FETCH);
        synchronized (sharedLock) {
          mux.start();
          long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
          while (channel.bufferedBytes() == 0) {
            if (System.nanoTime() > deadline) {
              throw new AssertionError("ingress loop never delivered the SDU");
            }
            Thread.sleep(5);
          }
          // The loop has delivered (and, pre-fix, snapshotted the undrained total); it is now
          // parked on the lock we hold. Drain before releasing it.
          assertEquals(payload.length, channel.bufferedBytes(), "burst must be parked pre-drain");
          assertEquals(payload.length, channel.receiveItem().length, "drain must return the item");
          assertEquals(0, channel.bufferedBytes(), "channel must be fully drained");
        }
        // The loop reports after the drain (program order: report, then the parked second
        // read): only an in-lock snapshot observes the empty channel (pre-fix it reports the
        // stale undrained total).
        link.awaitParked();
        assertEquals(
            0,
            budget.totalBytes(),
            "round " + round + ": ingress must not report bytes drained while it was parked");
      } finally {
        mux.close();
      }
    }
  }

  @Test
  void drainedConnectionHoldsNoBudgetShare() {
    MuxIngressBudget budget = new MuxIngressBudget(1L << 20);
    Mux mux = new Mux(new ParkedBearer(), 0, Mux.N2N_PROTOCOLS).sharedIngressBudget(budget);
    try {
      MuxChannel channel = mux.channel(BLOCK_FETCH);
      // One complete CBOR item: receiveItem drains it fully (raw zeros would decode as a
      // one-byte item and leave the tail parked).
      byte[] item = {0x01};
      channel.deliver(item, 0, item.length);
      mux.noteDrained();
      assertEquals(item.length, budget.totalBytes(), "parked burst is reported in full");
      assertEquals(item.length, channel.receiveItem().length, "the burst drains");
      mux.noteDrained();
      assertEquals(0, budget.totalBytes(), "a fully drained connection holds ~0");
    } finally {
      mux.close();
    }
  }
}
