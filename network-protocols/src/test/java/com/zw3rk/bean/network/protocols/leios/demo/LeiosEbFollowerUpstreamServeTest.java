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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.Handshake;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.handshake.VersionData;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.NavigableMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The two load-bearing halves of "serve bean's Leios layer to the peer we dial" ({@link
 * LeiosEbFollower#SERVE_UPSTREAM_PROPERTY}): the handshake's {@code initiatorOnly} bit, and the
 * mux 18/19 responders on the dedicated EB connection. Per that flag's Javadoc: a live thread-dump
 * census on magic-164 found bean's outbound producer with ZERO subscribed inbound peers and 37
 * peers parked never-subscribing — 180 cast votes, reached nobody, because every connection bean
 * dials advertises {@code initiatorOnly=true} ("I never serve") and never registers a responder.
 *
 * <p>Uses the package-private test seams ({@code Tuning}, the 10-arg {@code follow}, {@code
 * UpstreamServe}) — same package as {@link LeiosEbFollower}, style model {@link
 * LeiosEbFollowerStandingRotationTest} (bare-socket harness, no {@code node-app} dependency) and
 * {@code Regression_165_demo_leios_off_chain_sync_bearer}'s raw two-{@code Mux} loopback wiring.
 *
 * <p><b>Why a hand-rolled fake upstream, not {@code RelayServer}.</b> {@code RelayServer} is a pure
 * responder: it never runs LeiosNotify/LeiosFetch as an INITIATOR against an inbound connection,
 * duplex-advertising or not — that is exactly the capability this fix adds to bean's OUTBOUND side,
 * and {@code RelayServer} does not have an inbound-side counterpart to it. Testing "does the peer we
 * dial actually pull from us" therefore needs a harness that plays the PULLING peer, which no
 * production class in this codebase does. Also: {@link HandshakeServer#decide} always accepts with
 * ITS OWN version data ({@code initiatorOnly=false}, hardcoded) — never an echo of what the dialer
 * proposed — so {@code HandshakeResult.Accepted.data()} on bean's (client) side can never answer
 * "what did bean propose"; only the fake upstream's raw decoded PROPOSAL (via {@link
 * HandshakeServer#receiveProposal}) can.
 */
final class LeiosEbFollowerUpstreamServeTest {

  private static final long MAGIC = 164; // Leios testnet magic

  private static byte[] hash(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  private static byte[] sig48(int seed) {
    byte[] b = new byte[48];
    for (int i = 0; i < 48; i++) {
      b[i] = (byte) (seed + i);
    }
    b[0] |= (byte) 0x80; // the vote decoder requires the compressed-G1 flag
    return b;
  }

  private static void closeQuietly(AutoCloseable c) {
    if (c != null) {
      try {
        c.close();
      } catch (Exception ignored) {
        // best-effort
      }
    }
  }

  // -----------------------------------------------------------------------------------------
  // A hand-rolled fake upstream: accepts the TCP connection LeiosEbFollower#follow dials,
  // completes the RESPONDER side of the handshake (so the raw PROPOSAL is inspectable), and
  // answers KeepAlive (else follow()'s synchronous startup probe would block up to its 60s
  // deadline before any of the traffic under test ever happens).
  // -----------------------------------------------------------------------------------------

  private static final class FakeUpstream implements AutoCloseable {
    private final ServerSocket listener;
    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private final List<Mux> muxes = new CopyOnWriteArrayList<>();
    private final AtomicInteger accepts = new AtomicInteger();

    FakeUpstream() throws IOException {
      listener = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
    }

    int port() {
      return listener.getLocalPort();
    }

    int acceptCount() {
      return accepts.get();
    }

    /** One accepted connection: its {@link Mux}, the raw decoded handshake proposal, and the
     * underlying socket (closing it simulates the upstream dropping the connection). */
    record Accepted(Mux mux, NavigableMap<Integer, VersionData> proposal, Socket socket) {}

    /** Accept one connection, complete the handshake, and start answering KeepAlive. */
    Accepted acceptOne(long magic) throws IOException {
      Socket socket = listener.accept();
      accepts.incrementAndGet();
      sockets.add(socket);
      socket.setTcpNoDelay(true);
      Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
      muxes.add(mux);
      mux.start();
      MuxChannel handshakeChannel = mux.responderChannel(MiniProtocolId.HANDSHAKE);
      NavigableMap<Integer, VersionData> proposal =
          HandshakeServer.receiveProposal(
              handshakeChannel, HandshakeServer.DEFAULT_PROPOSAL_TIMEOUT_NANOS);
      HandshakeServer.decide(
          handshakeChannel, proposal, magic, Handshake.MIN_VERSION, HandshakeClient.MAX_VERSION, 0);
      Thread.ofVirtual()
          .name("test-fake-upstream-keepalive")
          .start(() -> new KeepAliveServer(mux.responderChannel(MiniProtocolId.KEEP_ALIVE)).run());
      return new Accepted(mux, proposal, socket);
    }

    @Override
    public void close() {
      for (Mux mux : muxes) {
        closeQuietly(mux);
      }
      for (Socket socket : sockets) {
        closeQuietly(socket);
      }
      closeQuietly(listener);
    }
  }

  private static Thread startFollow(
      FakeUpstream upstream, LeiosRelayStore store, AtomicBoolean running,
      LeiosEbFollower.Tuning tuning, String name) {
    LeiosClosureSource source = new LeiosClosureSource("localhost", upstream.port(), MAGIC);
    return Thread.ofVirtual()
        .name(name)
        .start(
            () ->
                LeiosEbFollower.follow(
                    source.host(),
                    source.port(),
                    source.magic(),
                    LeiosClosureSources.single(source),
                    store,
                    running::get,
                    LeiosClosurePuller.AcquisitionListener.NONE,
                    LeiosClosureSources.AttemptObserver.NONE,
                    puller -> {},
                    tuning));
  }

  /** Whether {@code thread} is parked in {@code LeiosRelayStore.Subscription#next} — specifically
   * its {@code CompletableFuture.get()} cursor wait, which is what makes the wait OFF the mux
   * (unlike {@code MuxChannel.receiveItem}'s condition wait, which reports the identical {@link
   * Thread.State#WAITING} and so cannot be told apart by state alone). */
  private static boolean parkedInSubscriptionNext(Thread thread) {
    for (StackTraceElement frame : thread.getStackTrace()) {
      if (frame.getClassName().startsWith("java.util.concurrent.CompletableFuture")) {
        return true;
      }
    }
    return false;
  }

  // -----------------------------------------------------------------------------------------
  // (-) characterization: today's exact behaviour, before AND after this change (flag absent).
  // -----------------------------------------------------------------------------------------

  @Test
  @Timeout(30)
  void serveUpstreamOffByDefault_handshakeAdvertisesInitiatorOnly_andMux18PullGetsNoReply()
      throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    AtomicBoolean running = new AtomicBoolean(true);
    Thread follower = null;
    try (FakeUpstream upstream = new FakeUpstream()) {
      LeiosEbFollower.Tuning tuning = new LeiosEbFollower.Tuning(60_000, 50, false, false);
      follower = startFollow(upstream, store, running, tuning, "test-eb-follow-serveoff");

      FakeUpstream.Accepted accepted = upstream.acceptOne(MAGIC);
      VersionData negotiated = accepted.proposal().get(HandshakeClient.MAX_VERSION);
      assertNotNull(negotiated, "bean proposes up to HandshakeClient.MAX_VERSION");
      assertTrue(
          negotiated.initiatorOnly(),
          "(-) flag off: bean's PROPOSAL keeps initiatorOnly=true — today's exact bytes");

      // Act as the pulling peer: request on OUR initiator role for mux 18 and confirm bean never
      // answers — with the flag off no responder is ever registered (a local map insert never
      // happens), so the request sits unread.
      MuxChannel notify18 = accepted.mux().channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
      notify18.send(new DemoLeiosNotify.RequestNext().encode());
      Thread reader =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try {
                      notify18.receiveItem();
                    } catch (RuntimeException ignored) {
                      // teardown (the fake upstream closes at the end of this test) — expected
                    }
                  });
      Thread.sleep(500);
      assertTrue(reader.isAlive(), "(-) no responder on mux 18 ⇒ the pull never gets a reply");
    } finally {
      running.set(false);
      if (follower != null) {
        follower.interrupt();
      }
    }
  }

  // -----------------------------------------------------------------------------------------
  // (+) the handshake half: flag on ⇒ duplex.
  // -----------------------------------------------------------------------------------------

  @Test
  @Timeout(30)
  void serveUpstreamOn_handshakeAdvertisesDuplex() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    AtomicBoolean running = new AtomicBoolean(true);
    Thread follower = null;
    try (FakeUpstream upstream = new FakeUpstream()) {
      LeiosEbFollower.Tuning tuning = new LeiosEbFollower.Tuning(60_000, 50, false, true);
      follower = startFollow(upstream, store, running, tuning, "test-eb-follow-serveon-hs");

      FakeUpstream.Accepted accepted = upstream.acceptOne(MAGIC);
      VersionData negotiated = accepted.proposal().get(HandshakeClient.MAX_VERSION);
      assertNotNull(negotiated, "bean proposes up to HandshakeClient.MAX_VERSION");
      assertFalse(
          negotiated.initiatorOnly(),
          "(+) flag on: bean's PROPOSAL advertises initiatorOnly=false (duplex)");
    } finally {
      running.set(false);
      if (follower != null) {
        follower.interrupt();
      }
    }
  }

  // -----------------------------------------------------------------------------------------
  // (+) the responder half: the upstream actually pulls — seed offer, then a live vote batch,
  // then the EB body over LeiosFetch.
  // -----------------------------------------------------------------------------------------

  @Test
  @Timeout(30)
  void serveUpstreamOn_upstreamPull_drainsSeedOfferThenLiveVoteBatch() throws Exception {
    List<byte[]> txBodies = List.of(new byte[] {1, 2, 3}, new byte[] {4, 5});
    DemoLeiosFetch.Block eb =
        new DemoLeiosFetch.Block(
            List.of(
                new DemoLeiosFetch.TxRef(Blake2b.hash256(txBodies.get(0)), 3),
                new DemoLeiosFetch.TxRef(Blake2b.hash256(txBodies.get(1)), 2)));
    DemoPoint point = new DemoPoint(4242, eb.computeEbHash());

    LeiosRelayStore store = new LeiosRelayStore();
    store.putEb(point, eb); // pre-seeded BEFORE the connection: notificationSource() seeds from it

    AtomicBoolean running = new AtomicBoolean(true);
    Thread follower = null;
    try (FakeUpstream upstream = new FakeUpstream()) {
      LeiosEbFollower.Tuning tuning = new LeiosEbFollower.Tuning(60_000, 50, false, true);
      follower = startFollow(upstream, store, running, tuning, "test-eb-follow-serveon-pull");

      FakeUpstream.Accepted accepted = upstream.acceptOne(MAGIC);
      assertFalse(
          accepted.proposal().get(HandshakeClient.MAX_VERSION).initiatorOnly(),
          "flag on ⇒ duplex proposal");

      MuxChannel notify18 = accepted.mux().channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
      MuxChannel fetch19 = accepted.mux().channel(DemoLeiosFetch.MINI_PROTOCOL_ID);
      long timeoutNanos = 10_000_000_000L;

      // 1) The seed: a subscriber connecting to a store that already holds an EB is seeded with
      // its BlockOffer, before any live notification.
      notify18.send(new DemoLeiosNotify.RequestNext().encode());
      DemoLeiosNotify first = DemoLeiosNotify.decode(notify18.receiveItem(timeoutNanos));
      assertTrue(first instanceof DemoLeiosNotify.BlockOffer, "seed offer for the pre-held EB");
      assertEquals(point, ((DemoLeiosNotify.BlockOffer) first).point());

      // 2) A live vote batch, cast AFTER the subscription started, reaches the same pull.
      DemoLeiosNotify.Vote vote = new DemoLeiosNotify.Vote(hash(9), 106, sig48(1));
      store.putVotes(List.of(vote));

      notify18.send(new DemoLeiosNotify.RequestNext().encode());
      DemoLeiosNotify second = DemoLeiosNotify.decode(notify18.receiveItem(timeoutNanos));
      assertTrue(second instanceof DemoLeiosNotify.Votes, "the cast vote batch arrives next");
      assertEquals(List.of(vote), ((DemoLeiosNotify.Votes) second).votes());

      // 3) The EB body is also servable over LeiosFetch (mux 19) — the fetch half serves too.
      fetch19.send(new DemoLeiosFetch.BlockRequest(point).encode());
      DemoLeiosFetch body = DemoLeiosFetch.decode(fetch19.receiveItem(timeoutNanos));
      assertTrue(body instanceof DemoLeiosFetch.Block, "the EB body is served on request");
      assertArrayEquals(
          eb.computeEbHash(),
          ((DemoLeiosFetch.Block) body).computeEbHash(),
          "the served body hashes to the same EB");
    } finally {
      running.set(false);
      if (follower != null) {
        follower.interrupt();
      }
    }
  }

  // -----------------------------------------------------------------------------------------
  // (+) the leak guard, end to end through follow(): a dropped connection releases both serve
  // threads promptly, and the follow loop survives into a reconnect.
  // -----------------------------------------------------------------------------------------

  @Test
  @Timeout(30)
  void connectionDrop_releasesTheServeThreadsAndTheirSubscription() throws Exception {
    // follow() never exposes its internal UpstreamServe (there is no per-connection handle to
    // poll from outside), so this proves the leak guard the way Regression_26 proves the
    // equivalent RelayServer fix: (a) a real protocol exchange demonstrates the notify responder
    // is genuinely UP and (b) genuinely PARKED off the mux (a RequestNext the empty-after-seed
    // store can never answer — Regression_26's own technique, `notify.receiveItem` timing out);
    // then (c) the follow loop's reconnect timing is the observable for whether close() returned
    // via a clean interrupt or fell back to its JOIN_TIMEOUT_MILLIS (1s/thread) — teardown runs
    // BEFORE the next dial, so a fast reconnect after the drop is only possible if both threads
    // actually terminated promptly.
    DemoLeiosFetch.Block eb = new DemoLeiosFetch.Block(List.of());
    DemoPoint point = new DemoPoint(4242, eb.computeEbHash());
    LeiosRelayStore store = new LeiosRelayStore();
    store.putEb(point, eb); // pre-seeded: the first pull gets an immediate BlockOffer reply

    AtomicBoolean running = new AtomicBoolean(true);
    Thread follower = null;
    try (FakeUpstream upstream = new FakeUpstream()) {
      LeiosEbFollower.Tuning tuning = new LeiosEbFollower.Tuning(60_000, 50, false, true);
      follower = startFollow(upstream, store, running, tuning, "test-eb-follow-serveon-drop");

      FakeUpstream.Accepted first = upstream.acceptOne(MAGIC);
      MuxChannel notify18 = first.mux().channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
      long timeoutNanos = 10_000_000_000L;

      // (a) UP: the seed offer answers immediately — the notify responder exists and works.
      notify18.send(new DemoLeiosNotify.RequestNext().encode());
      assertTrue(
          DemoLeiosNotify.decode(notify18.receiveItem(timeoutNanos))
              instanceof DemoLeiosNotify.BlockOffer,
          "the serve threads started for this connection and answered the seed pull");

      // (b) PARKED OFF THE MUX: nothing further is queued, so this RequestNext can never be
      // answered — nothing but Source.next()'s cursor wait explains that.
      notify18.send(new DemoLeiosNotify.RequestNext().encode());
      assertThrows(
          MuxException.class,
          () -> notify18.receiveItem(400_000_000L),
          "with nothing new to offer, the notify responder is parked in Source.next()");

      long dropNanos = System.nanoTime();
      first.socket().close(); // drop the connection mid-serve

      // acceptOne() blocks until the follow loop actually redials — the elapsed time IS the
      // observable: teardown (serve.close()) runs BEFORE the next dial, so a fast reconnect is
      // only possible if both threads terminated promptly rather than close() falling back to
      // its ~1s-per-thread join timeout.
      upstream.acceptOne(MAGIC);
      long reconnectMillis = (System.nanoTime() - dropNanos) / 1_000_000L;
      assertEquals(2, upstream.acceptCount(), "the follow loop survived and reconnected");
      assertTrue(
          reconnectMillis < 700,
          "reconnected in "
              + reconnectMillis
              + " ms — close() must interrupt both threads promptly, not fall back to its"
              + " ~1s-per-thread join timeout (which would push this past ~1050 ms)");
    } finally {
      running.set(false);
      if (follower != null) {
        follower.interrupt();
      }
    }
  }

  // -----------------------------------------------------------------------------------------
  // (-) WHY close() must interrupt: a bare mux.close() does not release a notify server parked
  // in Source.next() — a raw-server characterization, no follow() involved.
  // -----------------------------------------------------------------------------------------

  @Test
  @Timeout(30)
  void upstreamServeCloseIsLoadBearing_notifyParkedInSourceNextSurvivesBareMuxClose()
      throws Exception {
    ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
    Socket clientSocket = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
    Socket serverSocket = listener.accept();
    clientSocket.setTcpNoDelay(true);
    serverSocket.setTcpNoDelay(true);
    Mux clientMux =
        new Mux(new StreamBearer(clientSocket.getInputStream(), clientSocket.getOutputStream()));
    Mux serverMux =
        new Mux(new StreamBearer(serverSocket.getInputStream(), serverSocket.getOutputStream()));
    clientMux.start();
    serverMux.start();
    try {
      LeiosRelayStore emptyStore = new LeiosRelayStore();
      LeiosEbFollower.UpstreamServe serve =
          LeiosEbFollower.UpstreamServe.start(serverMux, emptyStore, "t", () -> true);

      // The peer sends ONE RequestNext: the notify server leaves receiveItem() (on the mux) and
      // calls source.next() — the empty store has no seed and no log entries, so it BLOCKS there,
      // OFF the mux entirely (the subscription's log-cursor future, not a mux channel read).
      // Thread.State.WAITING alone cannot tell the two apart (receiveItem()'s awaitUninterruptibly
      // reports the SAME state) — poll the actual stack instead, for the CompletableFuture frame
      // that is unique to Subscription.next()'s cursor wait.
      MuxChannel clientNotify18 = clientMux.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
      clientNotify18.send(new DemoLeiosNotify.RequestNext().encode());
      // Bounded by time, not by 300 polls: a loaded 2-vCPU runner may not schedule it in 3 s.
      long parkDeadline = System.nanoTime() + 15_000_000_000L;
      while (!parkedInSubscriptionNext(serve.notify) && System.nanoTime() < parkDeadline) {
        Thread.sleep(10);
      }
      assertTrue(
          parkedInSubscriptionNext(serve.notify),
          "the notify thread parked in Source.next() (off the mux)");

      serverMux.close(); // bare mux teardown
      Thread.sleep(500);
      assertTrue(
          serve.notify.isAlive(),
          "(-) a notify server parked in Source.next() is OFF the mux — mux.close() alone must"
              + " not release it");

      serve.close(); // the load-bearing interrupt (task #26)
      serve.notify.join(1_000);
      assertFalse(
          serve.notify.isAlive(), "(+) close() interrupts the parked subscription wait promptly");
    } finally {
      closeQuietly(clientMux);
      closeQuietly(serverMux);
      closeQuietly(clientSocket);
      closeQuietly(serverSocket);
      closeQuietly(listener);
    }
  }
}
