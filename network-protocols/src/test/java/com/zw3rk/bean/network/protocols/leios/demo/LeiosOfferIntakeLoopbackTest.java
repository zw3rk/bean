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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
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
 * Multi-peer offer intake over real muxes: TWO peers, one bean.
 *
 * <p>Before this existed bean's offer intake had in-degree ONE — offers were consumed only on the
 * single standing {@code leios-eb-fetch} link, so twelve of the thirteen configured ring peers
 * could hold an EB, offer it to their own subscribers, and bean would never hear. What that test
 * pins here is the pair of properties that make widening it affordable: every peer's offers reach
 * the book ATTRIBUTED TO THAT PEER, and the same network vote arriving on both links is deposited
 * into the store ONCE.
 */
final class LeiosOfferIntakeLoopbackTest {

  private static final LeiosClosureSource PEER_A = new LeiosClosureSource("a.example", 3001, 164);
  private static final LeiosClosureSource PEER_B = new LeiosClosureSource("b.example", 3001, 164);

  private static DemoLeiosFetch.Block ebOver(List<byte[]> bodies) {
    return new DemoLeiosFetch.Block(
        bodies.stream().map(b -> new DemoLeiosFetch.TxRef(Blake2b.hash256(b), b.length)).toList());
  }

  /** An upstream peer holding one complete EB, already subscribed-to, ready to publish votes. */
  private static final class Upstream implements AutoCloseable {
    final LeiosRelayStore store = new LeiosRelayStore();
    final Muxes muxes;
    final AtomicBoolean running = new AtomicBoolean(true);

    Upstream(DemoPoint point, DemoLeiosFetch.Block eb, List<byte[]> txs) throws IOException {
      store.putEb(point, eb);
      store.putTxs(point, txs);
      muxes = new Muxes();
      // Take the subscription BEFORE any vote is published, so the seed carries the two offers and
      // the live log carries the vote — exactly the order a real peer's subscriber sees.
      DemoLeiosNotifyServer.Source source = store.notificationSource();
      MuxChannel responder = muxes.server.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID);
      Thread.ofVirtual()
          .start(() -> new DemoLeiosNotifyServer(responder, source).serve(running::get));
    }

    MuxChannel notifyChannel() {
      return muxes.client.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
    }

    @Override
    public void close() throws IOException {
      running.set(false);
      muxes.close();
    }
  }

  @Test
  @Timeout(60)
  @DisplayName("(+) THE FIX: both peers' offers are recorded, attributed, and the vote lands ONCE")
  void twoIntakesOneStore() throws Exception {
    byte[] tx = {1, 2, 3};
    DemoLeiosFetch.Block eb = ebOver(List.of(tx));
    DemoPoint point = new DemoPoint(99, eb.computeEbHash());
    DemoLeiosNotify.Vote vote = new DemoLeiosNotify.Vote(point.ebHash(), 3, flaggedSig());

    LeiosRelayStore bean = new LeiosRelayStore();
    AtomicInteger votesDeposited = new AtomicInteger();
    bean.setVoteObserver(batch -> votesDeposited.addAndGet(batch.size()));
    LeiosOfferBook book = new LeiosOfferBook();
    LeiosVoteDedupGate gate = new LeiosVoteDedupGate(LeiosVoteDedupGate.DEFAULT_CAPACITY);

    try (Upstream a = new Upstream(point, eb, List.of(tx));
        Upstream b = new Upstream(point, eb, List.of(tx))) {
      // Both peers publish the SAME network vote — that is what makes 13 links a 13x amplifier.
      a.store.putVotes(List.of(vote));
      b.store.putVotes(List.of(vote));

      LeiosOfferIntake.Stats fromA =
          LeiosOfferIntake.drain(a.notifyChannel(), PEER_A, bean, book, gate, 3, null);
      LeiosOfferIntake.Stats fromB =
          LeiosOfferIntake.drain(b.notifyChannel(), PEER_B, bean, book, gate, 3, null);

      assertEquals(1, fromA.bodyOffers());
      assertEquals(1, fromA.closureOffers());
      assertEquals(1, fromA.votesAdmitted(), "the first link's vote is new");
      assertEquals(1, fromB.bodyOffers());
      assertEquals(1, fromB.closureOffers());
      assertEquals(0, fromB.votesAdmitted(), "the second link's copy is refused by the gate");
    }

    assertEquals(
        List.of(PEER_A, PEER_B),
        book.closureOfferers(point),
        "the ladder can now aim at either peer, and knows which one volunteered first");
    assertEquals(List.of(PEER_A, PEER_B), book.bodyOfferers(point));
    assertEquals(1, votesDeposited.get(), "one network vote, one deposit, one broadcast");
    assertEquals(1, gate.duplicates());
  }

  @Test
  @Timeout(60)
  @DisplayName("(-) THE HAZARD, unguarded: with no gate the same vote is re-broadcast per link")
  void withoutTheGateEveryLinkRepublishesTheSameVote() throws Exception {
    byte[] tx = {1, 2, 3};
    DemoLeiosFetch.Block eb = ebOver(List.of(tx));
    DemoPoint point = new DemoPoint(99, eb.computeEbHash());
    DemoLeiosNotify.Vote vote = new DemoLeiosNotify.Vote(point.ebHash(), 3, flaggedSig());

    LeiosRelayStore bean = new LeiosRelayStore();
    AtomicInteger votesDeposited = new AtomicInteger();
    bean.setVoteObserver(batch -> votesDeposited.addAndGet(batch.size()));
    LeiosOfferBook book = new LeiosOfferBook();

    try (Upstream a = new Upstream(point, eb, List.of(tx));
        Upstream b = new Upstream(point, eb, List.of(tx))) {
      a.store.putVotes(List.of(vote));
      b.store.putVotes(List.of(vote));

      LeiosOfferIntake.drain(
          a.notifyChannel(), PEER_A, bean, book, LeiosVoteDedupGate.DISABLED, 3, null);
      LeiosOfferIntake.drain(
          b.notifyChannel(), PEER_B, bean, book, LeiosVoteDedupGate.DISABLED, 3, null);
    }

    assertEquals(
        2,
        votesDeposited.get(),
        "this is why the gate is mandatory, not an optimization: N links, N deposits, N broadcasts");
  }

  @Test
  @Timeout(60)
  @DisplayName("(-) an intake link NEVER fetches — an offer is heard, not acted on, on this link")
  void intakeNeverFetches() throws Exception {
    byte[] tx = {1, 2, 3};
    DemoLeiosFetch.Block eb = ebOver(List.of(tx));
    DemoPoint point = new DemoPoint(99, eb.computeEbHash());

    LeiosRelayStore bean = new LeiosRelayStore();
    LeiosOfferBook book = new LeiosOfferBook();

    try (Upstream a = new Upstream(point, eb, List.of(tx))) {
      LeiosOfferIntake.drain(
          a.notifyChannel(), PEER_A, bean, book, LeiosVoteDedupGate.DISABLED, 2, null);
    }

    assertTrue(book.hasOfferer(point), "the offer was recorded");
    assertTrue(
        bean.block(point).isEmpty(),
        "thirteen links that each fetched on offer would be thirteen copies of every EB");
    assertTrue(bean.txs(point, DemoLeiosFetch.selectFirst(1)).isEmpty());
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

  /** A 48-byte vote signature carrying the compressed-G1 flag, which the vote decoder requires. */
  private static byte[] flaggedSig() {
    byte[] sig = new byte[48];
    sig[0] = (byte) 0x80;
    return sig;
  }
}
