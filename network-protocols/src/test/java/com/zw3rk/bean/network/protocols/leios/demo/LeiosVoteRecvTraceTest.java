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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@code hop=recv} — the INBOUND counterpart of the {@code hop=serve} probe, and the only
 * propagation measurement bean can take.
 *
 * <p>Everything up to the cast is already measured and already optimal: all six committee seats are
 * emitted atomically (0 ms spread in 131 of 134 measured batches) and cast at announce+3, the
 * earliest legal slot. So the whole of the gap between casting 98% of votable blocks and being
 * credited with ~44% lies downstream of the cast, in propagation — inside a certifier we neither
 * run nor can instrument. What we CAN do is watch our own votes come back: joining {@code serve} to
 * {@code recv} on {@code (rb, seat)} times a full round trip through each route, and {@code link}
 * carries the {@code Mux.peerLabel()} on both hops so the join resolves the ROUTE too.
 *
 * <p>The tests below pin the three properties that make the join usable — one record per
 * allow-listed vote with the dialled link's label, nothing for a seat outside the allow-list, and
 * nothing whatsoever when the allow-list is unset — plus the two that make it safe: the probe fires
 * BEFORE the dedup gate (else twelve of thirteen routes are invisible), and a fault in the probe
 * never reaches the ingest path.
 */
final class LeiosVoteRecvTraceTest {

  private static final long MAGIC = 164;
  private static final String SEATS_PROPERTY = "cardano.bean.leios.vote.trace.seats";

  private static byte[] rb(int seed) {
    byte[] b = new byte[32];
    java.util.Arrays.fill(b, (byte) seed);
    return b;
  }

  private static DemoLeiosNotify.Vote vote(int seat) {
    byte[] sig = new byte[48];
    java.util.Arrays.fill(sig, (byte) seat);
    sig[0] |= (byte) 0x80; // the vote decoder requires the compressed-G1 flag
    return new DemoLeiosNotify.Vote(rb(7), seat, sig);
  }

  private static LeiosVoteTrace.Hop hop(String seats, String link, List<String> sink) {
    return new LeiosVoteTrace.Hop(LeiosVoteTrace.forSeats(seats), "recv", "?", sink::add).on(link);
  }

  // ---------------------------------------------------------------------------------------
  // The bound hop itself.
  // ---------------------------------------------------------------------------------------

  @Test
  @Timeout(30)
  @DisplayName("(+) one recv record per allow-listed vote, carrying this link's label")
  void oneRecordPerAllowListedVoteWithTheLinkLabel() {
    List<String> lines = new CopyOnWriteArrayList<>();
    hop("4,35", "out 149.248.207.219:4003", lines)
        .observe(List.of(vote(4), vote(9), vote(35), vote(41)));

    assertEquals(2, lines.size(), "only the two allow-listed seats: " + lines);
    assertTrue(lines.get(0).startsWith("VTRACE hop=recv "), lines.get(0));
    assertTrue(lines.get(0).contains("seat=4"), lines.get(0));
    assertTrue(lines.get(1).contains("seat=35"), lines.get(1));
    for (String line : lines) {
      assertTrue(
          line.contains("link=out 149.248.207.219:4003"),
          "the recv link is the same Mux.peerLabel() the serve hop stamps: " + line);
      assertTrue(line.contains("n=4"), "n is the REAL batch size, not the traced subset: " + line);
      assertTrue(line.matches(".*\\brb=[0-9a-f]{12}\\b.*"), line);
    }
    assertTrue(lines.get(1).contains("pos=3"), "pos indexes the REAL batch: " + lines.get(1));
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) a seat outside the allow-list emits nothing — this IS the cardinality bound")
  void aForeignSeatEmitsNothing() {
    List<String> lines = new CopyOnWriteArrayList<>();
    hop("35", "out 1.2.3.4:4003", lines).observe(List.of(vote(4), vote(9)));
    assertEquals(List.of(), lines, "a relay ring carries 40+ seats per RB; only ours are traced");
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) OFF by default: unset property ⇒ Hop.OFF, no record, no allocation, no log")
  void offByDefault() {
    String saved = System.getProperty(SEATS_PROPERTY);
    try {
      System.clearProperty(SEATS_PROPERTY);
      assertSame(
          LeiosVoteTrace.Hop.OFF,
          LeiosVoteTrace.Hop.recv(line -> {}),
          "unset property ⇒ the shared no-op hop, so nothing is even constructed per connection");
      assertSame(
          LeiosVoteTrace.Hop.OFF,
          LeiosVoteTrace.Hop.OFF.on("out 1.2.3.4:4003"),
          "an unarmed hop rebinds to itself — no allocation per connection either");
      assertSame(LeiosVoteTrace.Hop.OFF, LeiosEbFollower.productionVoteHop(), "standing link");
      assertSame(LeiosVoteTrace.Hop.OFF, LeiosOfferIntake.productionVoteHop(), "intake link");

      List<String> lines = new CopyOnWriteArrayList<>();
      new LeiosVoteTrace.Hop(LeiosVoteTrace.OFF, "recv", "out 1.2.3.4:4003", lines::add)
          .observe(List.of(vote(4), vote(35)));
      assertEquals(List.of(), lines, "OFF emits nothing at all");
    } finally {
      restore(SEATS_PROPERTY, saved);
    }
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) the system property really does arm BOTH ingest paths")
  void theSystemPropertyArmsBothIngestPaths() {
    // The regression this pins is the one the SERVE hop already suffered: the trace was plumbed
    // through DemoLeiosNotifyServer but every call site used the constructor that hard-coded OFF,
    // so the property armed nothing while the code looked correctly deployed.
    String saved = System.getProperty(SEATS_PROPERTY);
    try {
      System.setProperty(SEATS_PROPERTY, "4,35");
      for (LeiosVoteTrace.Hop production :
          List.of(LeiosEbFollower.productionVoteHop(), LeiosOfferIntake.productionVoteHop())) {
        assertTrue(production.trace().enabled(), "the property must reach the ingest hop");
        assertEquals("recv", production.hop(), "the inbound hop name the offline join keys on");
      }
    } finally {
      restore(SEATS_PROPERTY, saved);
    }
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) a fault in the probe must never become a fault on the ingest path")
  void aTraceFaultNeverReachesIngest() {
    LeiosVoteTrace.Hop exploding =
        new LeiosVoteTrace.Hop(
            LeiosVoteTrace.forSeats("4"),
            "recv",
            "out 1.2.3.4:4003",
            line -> {
              throw new IllegalStateException("the sink blew up");
            });
    exploding.observe(List.of(vote(4))); // must not throw: measuring diffusion never costs it
  }

  // ---------------------------------------------------------------------------------------
  // The two ingest paths, over real muxes.
  // ---------------------------------------------------------------------------------------

  @Test
  @Timeout(60)
  @DisplayName("(+) the standing EB link stamps recv for every vote it drains")
  void theStandingLinkStampsRecv() throws Exception {
    List<String> lines = new CopyOnWriteArrayList<>();
    LeiosRelayStore upstream = new LeiosRelayStore();
    LeiosRelayStore bean = new LeiosRelayStore();
    AtomicBoolean running = new AtomicBoolean(true);

    try (Muxes muxes = new Muxes();
        LeiosClosurePuller puller =
            new LeiosClosurePuller(
                (point, timeout) -> false, bean, () -> true, 60_000, new long[] {60_000}, 1)) {
      DemoLeiosNotifyServer.Source source = upstream.notificationSource();
      MuxChannel responder = muxes.server.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID);
      Thread.ofVirtual()
          .start(() -> new DemoLeiosNotifyServer(responder, source).serve(running::get));
      upstream.putVotes(List.of(vote(4), vote(9), vote(35)));

      LeiosEbFollower.followInto(
          muxes.client.channel(DemoLeiosNotify.MINI_PROTOCOL_ID),
          muxes.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
          bean,
          1,
          LeiosEbFollower.TARGETED_REPLY_TIMEOUT_NANOS,
          puller,
          null,
          LeiosVoteDedupGate.DISABLED,
          hop("4,35", "out relay.example:4003", lines));
    } finally {
      running.set(false);
    }

    assertEquals(
        2, lines.size(), "one record per allow-listed vote in the drained batch: " + lines);
    assertTrue(lines.get(0).contains("hop=recv") && lines.get(0).contains("seat=4"), lines.get(0));
    assertTrue(lines.get(1).contains("seat=35") && lines.get(1).contains("pos=3"), lines.get(1));
    assertTrue(lines.get(0).contains("link=out relay.example:4003"), lines.get(0));
  }

  @Test
  @Timeout(60)
  @DisplayName("(+) every intake link stamps recv — INCLUDING the copy the dedup gate drops")
  void everyIntakeLinkStampsRecvEvenWhenTheGateDropsTheCopy() throws Exception {
    // THE POINT OF THE WHOLE PROBE. The same network vote arrives on every one of the ~13 links;
    // the gate admits it on whichever one wins and drops the other twelve. A probe placed after
    // the gate would therefore time only the winning route and report NOTHING for the routes we
    // are trying to compare — the measurement would answer a question nobody asked.
    List<String> fromA = new CopyOnWriteArrayList<>();
    List<String> fromB = new CopyOnWriteArrayList<>();
    LeiosRelayStore bean = new LeiosRelayStore();
    LeiosOfferBook book = new LeiosOfferBook();
    LeiosVoteDedupGate gate = new LeiosVoteDedupGate(LeiosVoteDedupGate.DEFAULT_CAPACITY);

    try (Upstream a = new Upstream();
        Upstream b = new Upstream()) {
      a.store.putVotes(List.of(vote(4), vote(9)));
      b.store.putVotes(List.of(vote(4), vote(9)));

      LeiosOfferIntake.Stats statsA =
          LeiosOfferIntake.drain(
              a.notifyChannel(),
              new LeiosClosureSource("a.example", 3001, MAGIC),
              bean,
              book,
              gate,
              1,
              null,
              hop("4", "out a.example:3001", fromA));
      LeiosOfferIntake.Stats statsB =
          LeiosOfferIntake.drain(
              b.notifyChannel(),
              new LeiosClosureSource("b.example", 3001, MAGIC),
              bean,
              book,
              gate,
              1,
              null,
              hop("4", "out b.example:3001", fromB));

      assertEquals(2, statsA.votesAdmitted(), "the first link's batch is new");
      assertEquals(0, statsB.votesAdmitted(), "the gate refuses the second link's copy");
    }

    assertEquals(1, fromA.size(), fromA.toString());
    assertEquals(1, fromB.size(), "the DROPPED copy is still timed — it crossed a real route");
    assertTrue(fromA.get(0).contains("link=out a.example:3001"), fromA.get(0));
    assertTrue(fromB.get(0).contains("link=out b.example:3001"), fromB.get(0));
    assertTrue(fromB.get(0).contains("n=2"), "n stays the WIRE batch size: " + fromB.get(0));
  }

  // ---------------------------------------------------------------------------------------
  // The wiring: a real dial, through the real follow loop, labelled by the real peer label.
  // ---------------------------------------------------------------------------------------

  @Test
  @Timeout(60)
  @DisplayName("(+) follow() binds the hop to the dialled connection's Mux.peerLabel()")
  void followBindsTheHopToTheDialledPeerLabel() throws Exception {
    List<String> lines = new CopyOnWriteArrayList<>();
    LeiosRelayStore bean = new LeiosRelayStore();
    AtomicBoolean running = new AtomicBoolean(true);
    Thread follower = null;
    try (FakeUpstream upstream = new FakeUpstream()) {
      LeiosClosureSource source = new LeiosClosureSource("127.0.0.1", upstream.port(), MAGIC);
      final int port = upstream.port();
      follower =
          Thread.ofVirtual()
              .name("test-eb-follow-recv-trace")
              .start(
                  () ->
                      LeiosEbFollower.follow(
                          source.host(),
                          source.port(),
                          source.magic(),
                          LeiosClosureSources.single(source),
                          bean,
                          running::get,
                          LeiosClosurePuller.AcquisitionListener.NONE,
                          LeiosClosureSources.AttemptObserver.NONE,
                          puller -> {},
                          new LeiosEbFollower.Tuning(60_000, 50, false, false),
                          LeiosEbFollower.OfferGraph.off(),
                          new LeiosVoteTrace.Hop(
                              LeiosVoteTrace.forSeats("4,35"), "recv", "?", lines::add)));

      upstream.acceptOneAndServe(MAGIC, List.of(vote(4), vote(9), vote(35)));

      long deadline = System.nanoTime() + 30_000_000_000L;
      while (lines.size() < 2 && System.nanoTime() < deadline) {
        Thread.sleep(20);
      }
      assertEquals(2, lines.size(), "the real follow loop emits recv for our two seats: " + lines);
      for (String line : lines) {
        assertTrue(
            line.contains("link=out 127.0.0.1:" + port),
            "the link label is the DIALLED connection's peer label, verbatim, so it joins the"
                + " serve hop's label for the same route: "
                + line);
      }
    } finally {
      running.set(false);
      if (follower != null) {
        follower.interrupt();
        follower.join(5_000);
      }
    }
  }

  private static void restore(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  /** An intake peer, already subscribed-to, over a loopback mux pair. */
  private static final class Upstream implements AutoCloseable {
    final LeiosRelayStore store = new LeiosRelayStore();
    final Muxes muxes = new Muxes();
    final AtomicBoolean running = new AtomicBoolean(true);

    Upstream() throws IOException {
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

  /**
   * A minimal real upstream for {@link LeiosEbFollower#follow}: it accepts the TCP dial, completes
   * the responder half of the handshake, answers KeepAlive (follow()'s startup probe is
   * synchronous), and serves one vote batch on mux 18.
   */
  private static final class FakeUpstream implements AutoCloseable {
    private final ServerSocket listener;
    private final List<AutoCloseable> open = new CopyOnWriteArrayList<>();
    private final AtomicBoolean running = new AtomicBoolean(true);

    FakeUpstream() throws IOException {
      listener = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
    }

    int port() {
      return listener.getLocalPort();
    }

    void acceptOneAndServe(long magic, List<DemoLeiosNotify.Vote> votes) throws IOException {
      Socket socket = listener.accept();
      socket.setTcpNoDelay(true);
      open.add(socket::close);
      Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
      open.add(mux::close);
      mux.start();
      MuxChannel handshake =
          mux.responderChannel(com.zw3rk.bean.network.mux.MiniProtocolId.HANDSHAKE);
      var proposal =
          com.zw3rk.bean.network.protocols.handshake.HandshakeServer.receiveProposal(
              handshake,
              com.zw3rk.bean.network.protocols.handshake.HandshakeServer
                  .DEFAULT_PROPOSAL_TIMEOUT_NANOS);
      com.zw3rk.bean.network.protocols.handshake.HandshakeServer.decide(
          handshake,
          proposal,
          magic,
          com.zw3rk.bean.network.protocols.handshake.Handshake.MIN_VERSION,
          com.zw3rk.bean.network.protocols.handshake.HandshakeClient.MAX_VERSION,
          0);
      Thread.ofVirtual()
          .start(
              () ->
                  new com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer(
                          mux.responderChannel(
                              com.zw3rk.bean.network.mux.MiniProtocolId.KEEP_ALIVE))
                      .run());
      LeiosRelayStore store = new LeiosRelayStore();
      DemoLeiosNotifyServer.Source source = store.notificationSource();
      Thread.ofVirtual()
          .start(
              () ->
                  new DemoLeiosNotifyServer(
                          mux.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID), source)
                      .serve(running::get));
      store.putVotes(votes);
    }

    @Override
    public void close() {
      running.set(false);
      for (AutoCloseable c : open) {
        try {
          c.close();
        } catch (Exception ignored) {
          // teardown
        }
      }
      try {
        listener.close();
      } catch (IOException ignored) {
        // teardown
      }
    }
  }
}
