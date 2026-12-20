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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * End-to-end through the real {@link Mux#writeSdu} egress path: a BlockFetch (consensus, HIGH)
 * message is written to the bearer ahead of a backlog of TxSubmission2 (best-effort, LOW) messages
 * — reproducing the reported failure (a tx flood saturating the shared mux and starving the
 * follow's block fetch) and asserting the fix. Deterministic: the bearer blocks its first write so
 * a known backlog can be parked on the egress gate before the bearer is released and the on-wire
 * order is asserted.
 */
final class MuxEgressPriorityTest {

  /**
   * Records the mini-protocol id of every SDU written; blocks the very first write until released.
   */
  private static final class RecordingBearer implements MuxBearer {
    final List<Integer> order = Collections.synchronizedList(new ArrayList<>());
    final CountDownLatch firstWriteEntered = new CountDownLatch(1);
    final CountDownLatch releaseFirst = new CountDownLatch(1);
    private final AtomicBoolean first = new AtomicBoolean(true);

    @Override
    public void readFully(byte[] dst, int off, int len) {
      // The mux ingress loop is never started in this test; readFully must not be called.
      throw new MuxException("unexpected read in egress-only test");
    }

    @Override
    public void writeFully(byte[] src, int off, int len) {
      order.add(SduHeader.decode(src, off).protocolId());
      if (first.compareAndSet(true, false)) {
        firstWriteEntered.countDown();
        try {
          releaseFirst.await(); // hold the bearer so a backlog forms behind this in-flight message
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
    }

    @Override
    public void close() {}
  }

  private static void awaitUntil(String what, BooleanSupplier cond) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out waiting for: " + what);
      }
      LockSupport.parkNanos(100_000);
    }
  }

  @Test
  @Timeout(20)
  void blockFetchPreemptsATxSubmissionFlood() throws InterruptedException {
    RecordingBearer bearer = new RecordingBearer();
    // HC59: this pins the priority gate, now the -Dcardano.bean.mux.egress=priority override.
    Mux mux = new Mux(bearer).egressScheduling(EgressScheduling.PRIORITY); // ingress NOT started
    EgressScheduler sched = mux.egressSchedulerForTest();

    byte[] small = new byte[8];

    // A best-effort message already in flight: it grabs the egress slot and blocks in the bearer's
    // first write, so everything else must queue behind it on the priority gate.
    Thread holder =
        new Thread(
            () ->
                mux.writeSdu(MiniProtocolId.TX_SUBMISSION2.number(), false, small, 0, small.length),
            "tx-holder");
    holder.start();
    awaitUntil(
        "the in-flight tx write to occupy the bearer",
        () -> {
          try {
            return bearer.firstWriteEntered.await(0, TimeUnit.MILLISECONDS) && sched.busyForTest();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
          }
        });

    // The flood: a backlog of TxSubmission2 messages, all parked on the gate.
    int flood = 20;
    List<Thread> txFlood = new ArrayList<>();
    for (int i = 0; i < flood; i++) {
      Thread t =
          new Thread(
              () ->
                  mux.writeSdu(
                      MiniProtocolId.TX_SUBMISSION2.number(), false, small, 0, small.length),
              "tx-flood-" + i);
      txFlood.add(t);
      t.start();
    }
    awaitUntil(flood + " flood tx writers to park", () -> sched.waitingLowForTest() == flood);

    // One consensus message arrives last, behind the entire flood.
    Thread blockFetch =
        new Thread(
            () -> mux.writeSdu(MiniProtocolId.BLOCK_FETCH.number(), false, small, 0, small.length),
            "block-fetch");
    blockFetch.start();
    awaitUntil("the block-fetch writer to park", () -> sched.waitingNormalForTest() == 1);

    // Release the bearer. From here writes proceed immediately and record their protocol id in
    // order.
    bearer.releaseFirst.countDown();

    holder.join(TimeUnit.SECONDS.toMillis(15));
    blockFetch.join(TimeUnit.SECONDS.toMillis(15));
    for (Thread t : txFlood) {
      t.join(TimeUnit.SECONDS.toMillis(15));
    }

    List<Integer> seq = new ArrayList<>(bearer.order);
    assertEquals(flood + 2, seq.size(), "every message should have been written exactly once");
    // [0] = the in-flight tx that was already writing when block-fetch arrived (an in-flight
    // message
    // completes — message-granular priority), [1] = block-fetch jumping the whole flood, then the
    // flood.
    assertEquals(MiniProtocolId.TX_SUBMISSION2.number(), seq.get(0));
    assertEquals(
        MiniProtocolId.BLOCK_FETCH.number(),
        seq.get(1),
        "block-fetch must be written before the parked tx flood");
    for (int i = 2; i < seq.size(); i++) {
      assertEquals(
          MiniProtocolId.TX_SUBMISSION2.number(),
          seq.get(i),
          "the tx flood should follow block-fetch");
    }

    mux.close();
  }
}
