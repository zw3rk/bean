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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * WS78: the Leios vote pulse is node-wide. It keeps pulsing through an exception in a tick (WP8: a
 * dead pulse once froze all voting), but an {@link Error} now halts the node through {@link
 * NodeFatal}. Before WS78 its {@code catch (Throwable)} logged the Error and kept pulsing.
 */
final class Regression_ws78_vote_pulse_error_halts {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n + i);
    }
    return b;
  }

  private static LeiosProducerService service() {
    byte[] p0 = pool(0);
    List<PoolStake> dist = List.of(new PoolStake(p0, 100), new PoolStake(pool(40), 300));
    return LeiosProducerService.build(
            0,
            LeiosTestStake.DEVNET_EPOCHS,
            LeiosTestStake.keyed(dist),
            LeiosTestStake.operators(List.of(p0)),
            List.of(p0),
            PARAMS,
            new Mempool(new HashMap<>(), null, -1, 1 << 20),
            new LeiosProducerStore())
        .orElseThrow();
  }

  @Test
  @Timeout(30)
  void anExceptionInAPulseTickIsSurvivedButAnErrorHaltsTheNode() throws Exception {
    List<Integer> halts = new CopyOnWriteArrayList<>();
    NodeFatal.Halter previous = NodeFatal.arm(halts::add);
    AtomicBoolean running = new AtomicBoolean(true);
    AtomicInteger ticks = new AtomicInteger();
    try {
      service()
          .startVotePulse(
              () -> {
                if (ticks.incrementAndGet() == 1) {
                  throw new IllegalStateException("a tick's exception: logged, pulse goes on");
                }
                throw new StackOverflowError("injected in the vote pulse");
              },
              running::get,
              () -> 1L);
      long deadline = System.nanoTime() + 10_000_000_000L;
      while (halts.isEmpty() && System.nanoTime() < deadline) {
        Thread.sleep(10);
      }
      assertEquals(List.of(NodeFatal.EXIT_CODE), halts, "the pulse's Error halts the node");
      assertEquals(2, ticks.get(), "the first tick's exception did not stop the pulse");
    } finally {
      running.set(false);
      NodeFatal.arm(previous);
    }
  }
}
