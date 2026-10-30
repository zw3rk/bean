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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** {@link VotePathTimers}: the fetch hook in {@code pullClosure} and the summary aggregation. */
final class VotePathTimersTest {

  private static final byte[] TX_A = filled(100, 0x11);
  private static final byte[] TX_B = filled(300, 0x22);
  private static final DemoLeiosFetch.Block EB =
      new DemoLeiosFetch.Block(
          List.of(
              new DemoLeiosFetch.TxRef(Blake2b.hash256(TX_A), TX_A.length),
              new DemoLeiosFetch.TxRef(Blake2b.hash256(TX_B), TX_B.length)));
  private static final DemoPoint POINT = new DemoPoint(1_126_429L, EB.computeEbHash());

  @AfterEach
  void uninstall() {
    VotePathTimers.install(null);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] rb(int seed) {
    return filled(32, seed);
  }

  private static Thread peer(MuxChannel responder, List<Throwable> unexpected) {
    return Thread.ofVirtual()
        .start(
            () -> {
              try {
                responder.receiveItem(TimeUnit.SECONDS.toNanos(5));
                responder.send(
                    new DemoLeiosFetch.BlockTxs(null, List.of(), List.of(TX_A, TX_B))
                        .encode(WireGeneration.W42));
              } catch (Throwable t) {
                unexpected.add(t);
              }
            });
  }

  @Test
  @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void pullClosureRecordsRequestsAndTheHeldInstantWhenOn() throws Exception {
    List<String> lines = new CopyOnWriteArrayList<>();
    VotePathTimers timers = new VotePathTimers(lines::add, System::currentTimeMillis, 1_000_000L);
    VotePathTimers.install(timers);
    try (LeiosNotifyLoopback wire = new LeiosNotifyLoopback()) {
      List<Throwable> unexpected = new CopyOnWriteArrayList<>();
      Thread p = peer(wire.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID), unexpected);
      LeiosRelayStore store = new LeiosRelayStore();
      int pulled =
          LeiosEbFollower.pullClosure(
              wire.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
              POINT,
              EB,
              store,
              TimeUnit.SECONDS.toNanos(3),
              Long.MAX_VALUE,
              WireGeneration.W42);
      assertEquals(2, pulled);
      p.join(TimeUnit.SECONDS.toMillis(20));
      assertEquals(List.of(), unexpected);
    }
    long now = System.currentTimeMillis();
    byte[] rb = rb(7);
    timers.closureSeen(rb, POINT.ebHash(), 2, 400, now - 50, now + 3000, now);
    timers.finish(rb, "voted");
    assertEquals(1, lines.size(), lines.toString());
    String line = lines.get(0);
    assertTrue(line.contains("(reqs=1 peers=1 "), line);
    assertTrue(line.contains(" fetch=") && !line.contains(" fetch=n/a"), line);
    assertTrue(line.contains("heldSrc=fetch"), line);
  }

  @Test
  void summaryAggregatesPhasesAndCountsWindowLate() {
    List<String> lines = new CopyOnWriteArrayList<>();
    long[] clock = {1_000_000L};
    VotePathTimers timers = new VotePathTimers(lines::add, () -> clock[0], 300_000L);
    for (int i = 1; i <= 10; i++) {
      byte[] rb = rb(i);
      // window opened 1000*i - 500 ms BEFORE the pulse saw the closure: every closure is late.
      timers.closureSeen(rb, rb(100 + i), 5, 500, clock[0] - 4000, clock[0] - 1000L * i + 500, clock[0]);
      timers.signed(rb, i * 1_000_000L);
      timers.emitted(rb, 2_000_000L);
      timers.finish(rb, "voted");
    }
    assertEquals(10, lines.size());
    String summary = timers.summaryNow();
    assertTrue(summary.startsWith("⏱️ vote-path summary"), summary);
    assertTrue(summary.contains("ebs=10 voted=10"), summary);
    assertTrue(summary.contains("sign(ms)=p50:5/p90:9/p99:10/n:10"), summary);
    assertTrue(summary.contains("emit(ms)=p50:2/p90:2/p99:2/n:10"), summary);
    assertTrue(summary.contains("windowLate=10"), summary);
  }

  @Test
  void offIsInert() {
    assertNull(VotePathTimers.active());
  }
}
