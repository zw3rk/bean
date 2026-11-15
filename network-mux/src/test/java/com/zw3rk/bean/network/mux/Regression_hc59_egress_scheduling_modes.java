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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * HC59: egress scheduling is selectable — upstream's round-robin muxer (the default) or bean's
 * high/low priority gate ({@code -Dcardano.bean.mux.egress=priority}). Under the priority gate a
 * best-effort writer (and its slice-lane grant) waits behind any waiting consensus writer; under
 * round-robin every writer gets one SDU per turn in arrival order (network-mux 0.11.0.0 {@code
 * Egress.hs} {@code muxer}/{@code processSingleWanton}).
 */
final class Regression_hc59_egress_scheduling_modes {

  /** Records the protocol id of every SDU write; each write parks briefly (a slow link). */
  private static final class RecordingBearer implements MuxBearer {
    final List<Integer> protocols = Collections.synchronizedList(new ArrayList<>());

    @Override
    public void readFully(byte[] dst, int off, int len) {
      throw new MuxException("egress-only test");
    }

    @Override
    public void writeFully(byte[] src, int off, int len) {
      protocols.add(SduHeader.decode(src, off).protocolId());
      LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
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
  void theDefaultIsUpstreamRoundRobinAndTheValuesParse() {
    assertEquals(EgressScheduling.ROUND_ROBIN, EgressScheduling.DEFAULT);
    assertEquals(EgressScheduling.ROUND_ROBIN, EgressScheduling.parse(null));
    assertEquals(EgressScheduling.ROUND_ROBIN, EgressScheduling.parse(" Round-Robin "));
    assertEquals(EgressScheduling.PRIORITY, EgressScheduling.parse("priority"));
    assertThrows(IllegalArgumentException.class, () -> EgressScheduling.parse("fifo"));
    if (System.getProperty(EgressScheduling.PROPERTY) == null) {
      assertEquals(EgressScheduling.ROUND_ROBIN, new Mux(new RecordingBearer()).egressScheduling());
    }
  }

  /**
   * Round-robin admits strictly in arrival order: a best-effort writer that queued first is served
   * before a consensus writer that queued after it. (The priority gate does the opposite — pinned
   * by {@code MuxEgressPriorityTest}.)
   */
  @Test
  @Timeout(10)
  void roundRobinAdmitsInArrivalOrderWhateverTheClass() throws Exception {
    EgressScheduler sched = new EgressScheduler(EgressScheduling.ROUND_ROBIN);
    sched.begin(EgressPriority.HIGH); // the bearer is busy
    List<String> order = Collections.synchronizedList(new ArrayList<>());
    Thread low =
        Thread.ofPlatform()
            .start(
                () -> {
                  sched.begin(EgressPriority.LOW);
                  order.add("low");
                  sched.end();
                });
    awaitUntil("the LOW writer to queue", () -> sched.waitingLowForTest() == 1);
    Thread high =
        Thread.ofPlatform()
            .start(
                () -> {
                  sched.begin(EgressPriority.HIGH);
                  order.add("high");
                  sched.end();
                });
    awaitUntil("the HIGH writer to queue", () -> sched.waitingLowForTest() == 2);
    sched.end();
    low.join(5_000);
    high.join(5_000);
    assertEquals(List.of("low", "high"), order);
  }

  /**
   * (−) Through the real write path: a 6-SDU consensus message and a 6-SDU best-effort message in
   * flight together alternate one SDU each under round-robin. Under the priority gate the consensus
   * message is written contiguously (+, the override still behaves as before).
   */
  @Test
  @Timeout(20)
  void roundRobinInterleavesOneSduPerWriterPriorityKeepsHighContiguous() throws Exception {
    for (EgressScheduling mode : EgressScheduling.values()) {
      RecordingBearer bearer = new RecordingBearer();
      Mux mux = new Mux(bearer).egressScheduling(mode);
      byte[] six = new byte[6 * Mux.MAX_SDU_PAYLOAD];
      Thread low =
          Thread.ofPlatform()
              .start(
                  () ->
                      mux.writeSdu(
                          MiniProtocolId.TX_SUBMISSION2.number(), false, six, 0, six.length));
      awaitUntil("the LOW message to start", () -> !bearer.protocols.isEmpty());
      Thread high =
          Thread.ofPlatform()
              .start(
                  () ->
                      mux.writeSdu(MiniProtocolId.BLOCK_FETCH.number(), true, six, 0, six.length));
      low.join(10_000);
      high.join(10_000);
      List<Integer> seq;
      synchronized (bearer.protocols) {
        seq = List.copyOf(bearer.protocols);
      }
      int firstHigh = seq.indexOf(MiniProtocolId.BLOCK_FETCH.number());
      int lastHigh = seq.lastIndexOf(MiniProtocolId.BLOCK_FETCH.number());
      if (mode == EgressScheduling.PRIORITY) {
        assertEquals(5, lastHigh - firstHigh, "priority: the HIGH message is contiguous: " + seq);
      } else {
        int switches = 0;
        for (int i = firstHigh + 1; i <= lastHigh; i++) {
          if (!seq.get(i).equals(seq.get(i - 1))) {
            switches++;
          }
        }
        assertTrue(switches >= 8, "round-robin: one SDU per writer per turn: " + seq);
      }
      mux.close();
    }
  }
}
