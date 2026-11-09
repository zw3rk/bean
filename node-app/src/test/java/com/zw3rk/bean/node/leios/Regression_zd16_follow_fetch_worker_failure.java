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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.FreshestFirstFetchPolicy.Offer;
import com.zw3rk.bean.network.protocols.leios.LeiosFetch;
import com.zw3rk.bean.network.protocols.leios.LeiosVote;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * ZD16: the {@code leios-fetch} worker swallowed every {@link RuntimeException} with no log or
 * counter, silently and permanently killing the EB-body fetch layer of a live connection. Only a
 * closed channel ends it quietly now; any other failure reaches the thread's WS78 handler.
 */
final class Regression_zd16_follow_fetch_worker_failure {

  private static byte[] hash(int n) {
    byte[] b = new byte[32];
    b[0] = (byte) n;
    return b;
  }

  private static final class Sink implements LeiosFollowSink {
    final List<byte[]> fetched = new ArrayList<>();
    final AtomicBoolean running;

    Sink(AtomicBoolean running) {
      this.running = running;
    }

    @Override
    public void ebFetched(EndorserBlock eb, List<byte[]> referencedTxs) {
      fetched.add(eb.id());
      running.set(false);
    }

    @Override
    public void voteReceived(LeiosVote vote) {}
  }

  /** (-) a protocol violation or sink bug is not swallowed: it propagates to the handler. */
  @Test
  @Timeout(10)
  void aNonChannelFailureIsNotSwallowed() {
    AtomicBoolean running = new AtomicBoolean(true);
    LeiosFollow.OfferQueue offers = new LeiosFollow.OfferQueue(running::get);
    offers.add(new Offer(1, hash(1), 0));
    IllegalStateException boom =
        assertThrows(
            IllegalStateException.class,
            () ->
                LeiosFollow.fetchLoop(
                    offers,
                    hashes -> {
                      throw new IllegalStateException("peer sent a bad block");
                    },
                    new Sink(running),
                    running::get));
    assertEquals("peer sent a bad block", boom.getMessage());
  }

  /** (+) a closed channel still ends the worker quietly, as the follow loop expects. */
  @Test
  @Timeout(10)
  void aClosedChannelEndsTheWorkerQuietly() {
    AtomicBoolean running = new AtomicBoolean(true);
    LeiosFollow.OfferQueue offers = new LeiosFollow.OfferQueue(running::get);
    offers.add(new Offer(1, hash(1), 0));
    LeiosFollow.fetchLoop(
        offers,
        hashes -> {
          throw new MuxException("channel closed");
        },
        new Sink(running),
        running::get);
  }

  /** (+) a good fetch is still delivered to the sink. */
  @Test
  @Timeout(10)
  void aFetchedBlockIsDelivered() {
    AtomicBoolean running = new AtomicBoolean(true);
    LeiosFollow.OfferQueue offers = new LeiosFollow.OfferQueue(running::get);
    offers.add(new Offer(1, hash(1), 0));
    EndorserBlock eb = new EndorserBlock(List.of());
    Sink sink = new Sink(running);
    LeiosFollow.fetchLoop(
        offers, hashes -> List.of(new LeiosFetch.Block(eb, List.of())), sink, running::get);
    assertEquals(1, sink.fetched.size());
  }
}
