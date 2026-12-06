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
package com.zw3rk.bean.network.protocols.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * AD108: the legacy LeiosFetch responder used to ignore a producer-to-consumer message echoed back
 * by the consumer; it now fails the session like the pinned codec. AD106: the credit window
 * re-checks that the channel is still open every iteration.
 */
final class Regression_w2in_ad106_ad108_legacy_leios_responders {

  @Test
  @Timeout(30)
  void fetchServerRefusesAnEchoedServerOnlyMessage() throws Exception {
    // AD108 (-) and regression
    try (LoopbackMuxes muxes = new LoopbackMuxes()) {
      LeiosFetchServer server =
          new LeiosFetchServer(
              muxes.server.responderChannel(MiniProtocolId.LEIOS_FETCH),
              new LeiosFetchServer.Responder() {
                @Override
                public Optional<LeiosFetch.Block> block(byte[] ebHash) {
                  return Optional.empty();
                }

                @Override
                public List<byte[]> txs(byte[] ebHash, List<Integer> indices) {
                  return List.of();
                }
              });
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread t =
          Thread.ofVirtual()
              .unstarted(
                  () -> {
                    try {
                      server.run();
                    } catch (Throwable e) {
                      failure.set(e);
                    }
                  });
      t.start();
      muxes.client
          .channel(MiniProtocolId.LEIOS_FETCH)
          .send(new LeiosFetch.NoMoreBlocks().encode());
      assertTrue(t.join(Duration.ofSeconds(5)), "the responder must end");
      assertInstanceOf(ProtocolException.class, failure.get());
    }
  }

  @Test
  @Timeout(30)
  void fetchServerStillEndsCleanlyOnDone() throws Exception {
    // AD108 (+)
    try (LoopbackMuxes muxes = new LoopbackMuxes()) {
      LeiosFetchServer server =
          new LeiosFetchServer(
              muxes.server.responderChannel(MiniProtocolId.LEIOS_FETCH),
              new LeiosFetchServer.Responder() {
                @Override
                public Optional<LeiosFetch.Block> block(byte[] ebHash) {
                  return Optional.empty();
                }

                @Override
                public List<byte[]> txs(byte[] ebHash, List<Integer> indices) {
                  return List.of();
                }
              });
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread t =
          Thread.ofVirtual()
              .unstarted(
                  () -> {
                    try {
                      server.run();
                    } catch (Throwable e) {
                      failure.set(e);
                    }
                  });
      t.start();
      muxes.client.channel(MiniProtocolId.LEIOS_FETCH).send(new LeiosFetch.Done().encode());
      assertTrue(t.join(Duration.ofSeconds(5)));
      assertEquals(null, failure.get());
    }
  }

  @Test
  @Timeout(30)
  void hugeCreditWindowEndsOnceTheChannelIsGone() throws Exception {
    // AD106: a Integer.MAX_VALUE credit window stops being served when the channel closes.
    try (LoopbackMuxes muxes = new LoopbackMuxes()) {
      AtomicInteger asked = new AtomicInteger();
      LeiosVotesServer server =
          new LeiosVotesServer(
              muxes.server.responderChannel(MiniProtocolId.LEIOS_VOTES),
              () -> {
                asked.incrementAndGet();
                muxes.server.close(); // the link dies while the window is open
                return Optional.of(new LeiosVote.Persistent(new byte[32], 1, new byte[32], new byte[48]));
              });
      Thread t = Thread.ofVirtual().start(server::run);
      muxes.client
          .channel(MiniProtocolId.LEIOS_VOTES)
          .send(new LeiosVotes.RequestNext(Integer.MAX_VALUE).encode());
      assertTrue(t.join(Duration.ofSeconds(5)), "the responder must not serve a dead window");
      assertFalse(t.isAlive());
      assertEquals(1, asked.get(), "no further announcement is awaited after the close");
    }
  }
}
