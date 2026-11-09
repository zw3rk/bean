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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * ZD150: the Announce / Votes / BlockNotify responders acted only on {@code RequestNext}, so the
 * consumer's {@code MsgDone} (the pinned StIdle to StDone transition) fell through and the
 * responder parked in {@code receive} for the connection's life.
 */
final class Regression_zd150_consumer_done_ends_the_responder {

  private static void assertEndsOnDone(Thread server) throws InterruptedException {
    assertTrue(server.join(Duration.ofSeconds(5)), "the responder must end on the consumer's Done");
    assertFalse(server.isAlive());
  }

  @Test
  @Timeout(30)
  void announceServerEndsOnDone() throws Exception {
    try (LoopbackMuxes muxes = new LoopbackMuxes()) {
      LeiosAnnounceServer server =
          new LeiosAnnounceServer(
              muxes.server.responderChannel(MiniProtocolId.LEIOS_ANNOUNCE), Optional::empty);
      Thread t = Thread.ofVirtual().start(server::run);
      muxes.client.channel(MiniProtocolId.LEIOS_ANNOUNCE).send(new LeiosAnnounce.Done().encode());
      assertEndsOnDone(t);
    }
  }

  @Test
  @Timeout(30)
  void votesServerEndsOnDone() throws Exception {
    try (LoopbackMuxes muxes = new LoopbackMuxes()) {
      LeiosVotesServer server =
          new LeiosVotesServer(
              muxes.server.responderChannel(MiniProtocolId.LEIOS_VOTES), Optional::empty);
      Thread t = Thread.ofVirtual().start(server::run);
      muxes.client.channel(MiniProtocolId.LEIOS_VOTES).send(new LeiosVotes.Done().encode());
      assertEndsOnDone(t);
    }
  }

  @Test
  @Timeout(30)
  void blockNotifyServerEndsOnDone() throws Exception {
    try (LoopbackMuxes muxes = new LoopbackMuxes()) {
      LeiosBlockNotifyServer server =
          new LeiosBlockNotifyServer(
              muxes.server.responderChannel(MiniProtocolId.LEIOS_BLOCK_NOTIFY), Optional::empty);
      Thread t = Thread.ofVirtual().start(server::run);
      muxes.client
          .channel(MiniProtocolId.LEIOS_BLOCK_NOTIFY)
          .send(new LeiosBlockNotify.Done().encode());
      assertEndsOnDone(t);
    }
  }
}
