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
import static org.junit.jupiter.api.Assertions.assertTrue;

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
 * Wave P4 egress-isolation contention test (the {@link MuxEgressPriorityTest} pattern): a parked
 * flood of PerasVote(17) writers (ELEVATED) must not starve a later ChainSync(2) writer (HIGH)
 * under {@link EgressScheduling#PRIORITY}, and PERAS_CERT(16) must rank strictly between HIGH
 * and ELEVATED (a vote flood cannot starve the round cert either).
 */
final class PerasEgressContentionTest {

  private static final class RecordingBearer implements MuxBearer {
    final List<Integer> order = Collections.synchronizedList(new ArrayList<>());
    final CountDownLatch firstWriteEntered = new CountDownLatch(1);
    final CountDownLatch releaseFirst = new CountDownLatch(1);
    private final AtomicBoolean first = new AtomicBoolean(true);

    @Override
    public void readFully(byte[] dst, int off, int len) {
      throw new MuxException("unexpected read in egress-only test");
    }

    @Override
    public void writeFully(byte[] src, int off, int len) {
      order.add(SduHeader.decode(src, off).protocolId());
      if (first.compareAndSet(true, false)) {
        firstWriteEntered.countDown();
        try {
          releaseFirst.await();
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
  void perasTiersSitBelowHighAndAboveBulk() {
    assertEquals(EgressPriority.HIGH, EgressPriority.of(MiniProtocolId.CHAIN_SYNC.number()));
    assertEquals(EgressPriority.HIGH, EgressPriority.of(MiniProtocolId.KEEP_ALIVE.number()));
    assertEquals(EgressPriority.PERAS_CERT, EgressPriority.of(MiniProtocolId.PERAS_CERT.number()));
    assertEquals(EgressPriority.ELEVATED, EgressPriority.of(MiniProtocolId.PERAS_VOTE.number()));
    assertEquals(EgressPriority.NORMAL, EgressPriority.of(MiniProtocolId.BLOCK_FETCH.number()));
    assertEquals(EgressPriority.LOW, EgressPriority.of(MiniProtocolId.TX_SUBMISSION2.number()));
    assertTrue(
        EgressPriority.HIGH.ordinal() < EgressPriority.PERAS_CERT.ordinal()
            && EgressPriority.PERAS_CERT.ordinal() < EgressPriority.ELEVATED.ordinal()
                && EgressPriority.ELEVATED.ordinal() < EgressPriority.NORMAL.ordinal()
            && EgressPriority.NORMAL.ordinal() < EgressPriority.LOW.ordinal(),
        "tier order: HIGH < PERAS_CERT < ELEVATED(vote) < NORMAL(blockfetch) < LOW(txsub)");
  }

  @Test
  @Timeout(20)
  void perasVoteFloodCannotStarveChainSync() throws InterruptedException {
    RecordingBearer rec = new RecordingBearer();
    Mux mux = new Mux(rec).egressScheduling(EgressScheduling.PRIORITY); // ingress NOT started
    EgressScheduler sched = mux.egressSchedulerForTest();
    byte[] small = new byte[8];

    // In-flight PerasVote occupies the egress slot and blocks its first write.
    Thread holder =
        new Thread(
            () ->
                mux.writeSdu(MiniProtocolId.PERAS_VOTE.number(), false, small, 0, small.length),
            "peras-vote-holder");
    holder.start();
    awaitUntil(
        "in-flight vote write to occupy the bearer",
        () -> {
          try {
            return rec.firstWriteEntered.await(0, TimeUnit.MILLISECONDS) && sched.busyForTest();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
          }
        });

    int flood = 20;
    List<Thread> voteFlood = new ArrayList<>();
    for (int i = 0; i < flood; i++) {
      Thread t =
          new Thread(
              () ->
                  mux.writeSdu(MiniProtocolId.PERAS_VOTE.number(), false, small, 0, small.length),
              "peras-vote-flood-" + i);
      voteFlood.add(t);
      t.start();
    }
    awaitUntil(flood + " vote writers to park", () -> sched.waitingElevatedForTest() == flood);

    // The round cert (PERAS_CERT tier) and then ChainSync (HIGH) arrive behind the whole flood.
    Thread cert =
        new Thread(
            () -> mux.writeSdu(MiniProtocolId.PERAS_CERT.number(), false, small, 0, small.length),
            "peras-cert");
    cert.start();
    Thread chainSync =
        new Thread(
            () -> mux.writeSdu(MiniProtocolId.CHAIN_SYNC.number(), false, small, 0, small.length),
            "chain-sync");
    chainSync.start();
    awaitUntil(
        "cert and chain-sync writers to park",
        () -> sched.waitingHighForTest() == 1 && sched.waitingPerasCertForTest() == 1);

    rec.releaseFirst.countDown();
    holder.join(TimeUnit.SECONDS.toMillis(15));
    cert.join(TimeUnit.SECONDS.toMillis(15));
    chainSync.join(TimeUnit.SECONDS.toMillis(15));
    for (Thread t : voteFlood) {
      t.join(TimeUnit.SECONDS.toMillis(15));
    }

    List<Integer> seq = new ArrayList<>(rec.order);
    assertEquals(flood + 3, seq.size(), "every message written exactly once: " + seq);
    assertEquals(MiniProtocolId.PERAS_VOTE.number(), seq.get(0), "in-flight vote completes first");
    assertEquals(
        MiniProtocolId.CHAIN_SYNC.number(),
        seq.get(1),
        "ChainSync (HIGH) must jump the entire Peras vote flood");
    assertEquals(
        MiniProtocolId.PERAS_CERT.number(),
        seq.get(2),
        "the round cert (PERAS_CERT tier) must follow ChainSync, ahead of the votes");
    for (int i = 3; i < seq.size(); i++) {
      assertEquals(MiniProtocolId.PERAS_VOTE.number(), seq.get(i), "votes drain last");
    }
    mux.close();
  }
}
