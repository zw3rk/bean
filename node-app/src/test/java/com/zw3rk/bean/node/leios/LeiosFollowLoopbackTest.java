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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounceServer;
import com.zw3rk.bean.network.protocols.leios.LeiosFetch;
import com.zw3rk.bean.network.protocols.leios.LeiosFetchServer;
import com.zw3rk.bean.network.protocols.leios.LeiosVote;
import com.zw3rk.bean.network.protocols.leios.LeiosVotesServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * End-to-end test of {@link LeiosFollow} over a loopback TCP socket pair: bean's own Leios
 * <em>servers</em> (announce, votes, fetch) act as the peer, and {@link LeiosFollow} (the consumer
 * half wired into {@code NodeFollower}) learns the announced EB, pulls it + its transactions via
 * the fetch worker, and receives the votes — delivering all to a {@link LeiosFollowSink}. Proves
 * the follow-loop Leios plumbing works without a live testnet node.
 */
final class LeiosFollowLoopbackTest {

  private Mux clientMux;
  private Mux serverMux;
  private ServerSocket listener;
  private Socket clientSocket;
  private Socket serverSocket;
  private final AtomicBoolean running = new AtomicBoolean(true);

  @AfterEach
  void tearDown() {
    running.set(false);
    close(clientMux);
    close(serverMux);
    close(clientSocket);
    close(serverSocket);
    close(listener);
  }

  private static void close(AutoCloseable c) {
    if (c != null) {
      try {
        c.close();
      } catch (Exception ignored) {
        // best-effort
      }
    }
  }

  private static byte[] h(int n) {
    byte[] b = new byte[32];
    b[0] = (byte) n;
    return b;
  }

  private void wire() throws IOException {
    listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
    clientSocket = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
    serverSocket = listener.accept();
    clientSocket.setTcpNoDelay(true);
    serverSocket.setTcpNoDelay(true);
    clientMux =
        new Mux(new StreamBearer(clientSocket.getInputStream(), clientSocket.getOutputStream()));
    serverMux =
        new Mux(new StreamBearer(serverSocket.getInputStream(), serverSocket.getOutputStream()));
    clientMux.start();
    serverMux.start();
  }

  private static <T> LeiosAnnounceServer.Source onceAnnounce(
      List<LeiosAnnounce.BlockAnnouncement> a) {
    return new LeiosAnnounceServer.Source() {
      private boolean drained = false;

      @Override
      public List<LeiosAnnounce.BlockAnnouncement> poll(int max) {
        if (drained) {
          return List.of();
        }
        drained = true;
        return a;
      }

      @Override
      public boolean finished() {
        return drained;
      }
    };
  }

  @Test
  @Timeout(20)
  void followsAnnouncedEbAndVotes() throws IOException, InterruptedException {
    byte[] ebHash = h(7);
    EndorserBlock eb =
        new EndorserBlock(
            List.of(new EndorserBlock.TxRef(h(1), 10), new EndorserBlock.TxRef(h(2), 20)));
    List<byte[]> ebTxs = List.of(new byte[] {1, 1}, new byte[] {2, 2});

    LeiosAnnounceServer.Source announceSource =
        onceAnnounce(List.of(new LeiosAnnounce.BlockAnnouncement(100, ebHash, 1)));
    LeiosVotesServer.Source votesSource =
        new LeiosVotesServer.Source() {
          private boolean drained = false;

          @Override
          public List<LeiosVote> poll(int max) {
            if (drained) {
              return List.of();
            }
            drained = true;
            return List.of(
                new LeiosVote.Persistent(new byte[8], 0, ebHash, new byte[48]),
                new LeiosVote.Persistent(new byte[8], 1, ebHash, new byte[48]));
          }

          @Override
          public boolean finished() {
            return drained;
          }
        };
    LeiosFetchServer.Responder fetchResponder =
        new LeiosFetchServer.Responder() {
          @Override
          public Optional<LeiosFetch.Block> block(byte[] hash) {
            return java.util.Arrays.equals(hash, ebHash)
                ? Optional.of(new LeiosFetch.Block(eb, ebTxs))
                : Optional.empty();
          }

          @Override
          public List<byte[]> txs(byte[] hash, List<Integer> indices) {
            return List.of();
          }
        };

    List<EndorserBlock> fetchedEbs = new CopyOnWriteArrayList<>();
    List<LeiosVote> votes = new CopyOnWriteArrayList<>();
    CountDownLatch ebLatch = new CountDownLatch(1);
    CountDownLatch voteLatch = new CountDownLatch(2);
    LeiosFollowSink sink =
        new LeiosFollowSink() {
          @Override
          public void ebFetched(EndorserBlock fetched, List<byte[]> referencedTxs) {
            fetchedEbs.add(fetched);
            ebLatch.countDown();
          }

          @Override
          public void voteReceived(LeiosVote vote) {
            votes.add(vote);
            voteLatch.countDown();
          }
        };

    wire();
    Thread.ofVirtual()
        .start(
            new LeiosAnnounceServer(
                    serverMux.responderChannel(MiniProtocolId.LEIOS_ANNOUNCE), announceSource)
                ::run);
    Thread.ofVirtual()
        .start(
            new LeiosVotesServer(
                    serverMux.responderChannel(MiniProtocolId.LEIOS_VOTES), votesSource)
                ::run);
    Thread.ofVirtual()
        .start(
            new LeiosFetchServer(
                    serverMux.responderChannel(MiniProtocolId.LEIOS_FETCH), fetchResponder)
                ::run);

    LeiosFollow.start(clientMux, sink, running::get);

    assertTrue(ebLatch.await(10, TimeUnit.SECONDS), "announced EB was fetched");
    assertTrue(voteLatch.await(10, TimeUnit.SECONDS), "both votes received");
    assertEquals(eb, fetchedEbs.get(0));
    assertEquals(2, votes.size());
    assertArrayEquals(ebHash, votes.get(0).ebHash());
  }
}
