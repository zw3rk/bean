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

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The vote dedup gate sits in front of the STORE, so the standing link gets it too — not only the
 * notify-only intake links.
 *
 * <p>The standing link is where the relay's echo of bean's own cast votes comes back. Re-depositing
 * that echo re-broadcasts it to every downstream subscriber, which is the same amplification the
 * intake links would cause; with the offer graph armed, the two effects compound.
 */
final class LeiosEbFollowerVoteGateTest {

  private static DemoLeiosNotify.Vote vote(int seat) {
    byte[] rbHash = new byte[32];
    java.util.Arrays.fill(rbHash, (byte) 7);
    byte[] sig = new byte[48];
    java.util.Arrays.fill(sig, (byte) seat);
    sig[0] |= (byte) 0x80; // the vote decoder requires the compressed-G1 flag
    return new DemoLeiosNotify.Vote(rbHash, seat, sig);
  }

  /** Drive one standing-link drain over loopback and report how many votes reached the store. */
  private static int depositedVotes(LeiosVoteDedupGate gate) throws Exception {
    LeiosRelayStore upstream = new LeiosRelayStore();
    LeiosRelayStore bean = new LeiosRelayStore();
    AtomicInteger deposited = new AtomicInteger();
    bean.setVoteObserver(batch -> deposited.addAndGet(batch.size()));
    AtomicBoolean running = new AtomicBoolean(true);

    try (Muxes muxes = new Muxes();
        LeiosClosurePuller puller =
            new LeiosClosurePuller(
                (point, timeout) -> false, bean, () -> true, 60_000, new long[] {60_000}, 1)) {
      DemoLeiosNotifyServer.Source source = upstream.notificationSource();
      MuxChannel responder = muxes.server.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID);
      Thread.ofVirtual()
          .start(() -> new DemoLeiosNotifyServer(responder, source).serve(running::get));

      // The same vote twice: an echo of a vote we already admitted (the relay hands ours back).
      upstream.putVotes(List.of(vote(3)));
      upstream.putVotes(List.of(vote(3)));

      LeiosEbFollower.followInto(
          muxes.client.channel(DemoLeiosNotify.MINI_PROTOCOL_ID),
          muxes.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
          bean,
          2,
          LeiosEbFollower.TARGETED_REPLY_TIMEOUT_NANOS,
          puller,
          null,
          gate);
    } finally {
      running.set(false);
    }
    return deposited.get();
  }

  @Test
  @Timeout(60)
  @DisplayName("(-) unarmed, the standing link re-deposits the echo — today's behaviour, pinned")
  void unarmedStandingLinkRedepositsTheEcho() throws Exception {
    assertEquals(2, depositedVotes(LeiosVoteDedupGate.DISABLED));
  }

  @Test
  @Timeout(60)
  @DisplayName("(+) THE FIX: the gate admits the vote once, so it is broadcast once")
  void armedStandingLinkDepositsTheVoteOnce() throws Exception {
    assertEquals(1, depositedVotes(new LeiosVoteDedupGate(64)));
  }

  /** A connected pair of muxes over a loopback TCP socket pair. */
  private static final class Muxes implements AutoCloseable {
    final Mux client;
    final Mux server;
    private final ServerSocket listener;
    private final Socket clientSocket;
    private final Socket serverSocket;

    Muxes() throws IOException {
      listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
      clientSocket = new Socket(listener.getInetAddress(), listener.getLocalPort());
      serverSocket = listener.accept();
      client =
          new Mux(new StreamBearer(clientSocket.getInputStream(), clientSocket.getOutputStream()));
      server =
          new Mux(new StreamBearer(serverSocket.getInputStream(), serverSocket.getOutputStream()));
      client.start();
      server.start();
    }

    @Override
    public void close() throws IOException {
      client.close();
      server.close();
      clientSocket.close();
      serverSocket.close();
      listener.close();
    }
  }
}
