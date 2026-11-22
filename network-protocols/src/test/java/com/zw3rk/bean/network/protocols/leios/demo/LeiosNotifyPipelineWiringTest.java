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
import static org.junit.jupiter.api.Assertions.assertNotNull;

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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The production loops read {@link LeiosNotifyWindow#DEPTH_PROPERTY} per connection: the standing
 * link ({@link LeiosEbFollower#follow}) and an intake link ({@link LeiosOfferIntake#run}) each send
 * the whole window on connect, and a reconnect sends it again from zero — never more than the depth
 * on any one connection.
 */
final class LeiosNotifyPipelineWiringTest {

  private static final long MAGIC = 164;
  private static final int DEPTH = 8;

  private String before;

  @BeforeEach
  void arm() {
    before = System.getProperty(LeiosNotifyWindow.DEPTH_PROPERTY);
    System.setProperty(LeiosNotifyWindow.DEPTH_PROPERTY, Integer.toString(DEPTH));
  }

  @AfterEach
  void restore() {
    if (before == null) {
      System.clearProperty(LeiosNotifyWindow.DEPTH_PROPERTY);
    } else {
      System.setProperty(LeiosNotifyWindow.DEPTH_PROPERTY, before);
    }
  }

  /** Accepts the dial, completes the handshake, answers KeepAlive (as the serve-upstream test). */
  private static final class FakeUpstream implements AutoCloseable {
    private final ServerSocket listener;
    private final List<AutoCloseable> open = new CopyOnWriteArrayList<>();

    FakeUpstream() throws IOException {
      listener = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
    }

    int port() {
      return listener.getLocalPort();
    }

    /** One accepted, handshaken connection: its socket (to drop it) and its mux-18 responder. */
    record Accepted(Socket socket, MuxChannel notifyChannel) {}

    Accepted acceptOne() throws IOException {
      Socket socket = listener.accept();
      open.add(socket);
      socket.setTcpNoDelay(true);
      Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
      open.add(mux);
      MuxChannel notify = mux.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID);
      mux.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID);
      mux.start();
      MuxChannel handshake = mux.responderChannel(MiniProtocolId.HANDSHAKE);
      NavigableMap<Integer, VersionData> proposal =
          HandshakeServer.receiveProposal(
              handshake, HandshakeServer.DEFAULT_PROPOSAL_TIMEOUT_NANOS);
      HandshakeServer.decide(
          handshake, proposal, MAGIC, Handshake.MIN_VERSION, HandshakeClient.MAX_VERSION, 0);
      Thread.ofVirtual()
          .start(() -> new KeepAliveServer(mux.responderChannel(MiniProtocolId.KEEP_ALIVE)).run());
      return new Accepted(socket, notify);
    }

    @Override
    public void close() {
      for (AutoCloseable c : open) {
        try {
          c.close();
        } catch (Exception ignored) {
          // best-effort
        }
      }
      try {
        listener.close();
      } catch (IOException ignored) {
        // best-effort
      }
    }
  }

  /** Requests that arrive on {@code notify} until it has been quiet for 300 ms. */
  private static int requestsUntilQuiet(MuxChannel notify) {
    int n = 0;
    while (true) {
      byte[] item;
      try {
        item = notify.receiveItem(TimeUnit.MILLISECONDS.toNanos(300));
      } catch (MuxException quiet) {
        return n;
      }
      assertEquals(new DemoLeiosNotify.RequestNext(), DemoLeiosNotify.decode(item));
      n++;
    }
  }

  @Test
  @Timeout(60)
  @DisplayName("standing link: the window on connect, and again from zero after a reconnect")
  void standingLinkSendsTheWindowPerConnection() throws Exception {
    AtomicBoolean running = new AtomicBoolean(true);
    LeiosRelayStore store = new LeiosRelayStore();
    try (FakeUpstream upstream = new FakeUpstream()) {
      LeiosClosureSource source = new LeiosClosureSource("localhost", upstream.port(), MAGIC);
      Thread follower =
          Thread.ofVirtual()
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
                          new LeiosEbFollower.Tuning(60_000, 50, false, false)));
      try {
        FakeUpstream.Accepted first = upstream.acceptOne();
        assertEquals(DEPTH, requestsUntilQuiet(first.notifyChannel()));
        first.socket().close(); // the upstream drops the connection
        FakeUpstream.Accepted second = upstream.acceptOne();
        assertEquals(
            DEPTH, requestsUntilQuiet(second.notifyChannel()), "a fresh window, not a top-up");
        LeiosNotifyPipelineStats.Link link =
            LeiosNotifyPipelineStats.shared().link("standing:localhost:" + upstream.port());
        assertNotNull(link);
        assertEquals(2, link.connections.sum());
        assertEquals(2L * DEPTH, link.requests());
      } finally {
        running.set(false);
        follower.interrupt();
      }
    }
  }

  @Test
  @Timeout(60)
  @DisplayName("intake link: the window on connect, and again from zero after a reconnect")
  void intakeLinkSendsTheWindowPerConnection() throws Exception {
    AtomicBoolean running = new AtomicBoolean(true);
    try (FakeUpstream upstream = new FakeUpstream()) {
      LeiosClosureSource source = new LeiosClosureSource("localhost", upstream.port(), MAGIC);
      Thread intake =
          Thread.ofVirtual()
              .start(
                  () ->
                      LeiosOfferIntake.run(
                          source,
                          new LeiosRelayStore(),
                          new LeiosOfferBook(),
                          LeiosVoteDedupGate.DISABLED,
                          running::get,
                          new LeiosOfferIntake.Tuning(60_000, 50)));
      try {
        FakeUpstream.Accepted first = upstream.acceptOne();
        assertEquals(DEPTH, requestsUntilQuiet(first.notifyChannel()));
        first.socket().close();
        FakeUpstream.Accepted second = upstream.acceptOne();
        assertEquals(DEPTH, requestsUntilQuiet(second.notifyChannel()));
        assertEquals(
            2L * DEPTH,
            LeiosNotifyPipelineStats.shared()
                .link("intake:localhost:" + upstream.port())
                .requests());
      } finally {
        running.set(false);
        intake.interrupt();
      }
    }
  }

  /** A vote that differs per call: an endless W41 producer's content. */
  private static DemoLeiosNotify.Votes nextVote(java.util.concurrent.atomic.AtomicInteger n) {
    int k = n.incrementAndGet();
    byte[] rb = new byte[32];
    rb[0] = (byte) (k >> 8);
    rb[1] = (byte) k;
    return new DemoLeiosNotify.Votes(
        List.of(new DemoLeiosNotify.Vote(rb, k & 0xFFFF, flaggedSig())));
  }

  @Test
  @Timeout(60)
  @DisplayName("intake link, W41: a stop quits with the window outstanding and gets MsgDone")
  void intakeLinkW41QuitDrainsTheWindow() throws Exception {
    AtomicBoolean running = new AtomicBoolean(true);
    java.util.concurrent.atomic.AtomicInteger served =
        new java.util.concurrent.atomic.AtomicInteger();
    java.util.concurrent.atomic.AtomicBoolean serverEnded =
        new java.util.concurrent.atomic.AtomicBoolean();
    try (FakeUpstream upstream = new FakeUpstream()) {
      LeiosClosureSource source = new LeiosClosureSource("localhost", upstream.port(), MAGIC);
      Thread intake =
          Thread.ofVirtual()
              .start(
                  () ->
                      LeiosOfferIntake.run(
                          source,
                          new LeiosRelayStore(),
                          new LeiosOfferBook(),
                          LeiosVoteDedupGate.DISABLED,
                          running::get,
                          new LeiosOfferIntake.Tuning(60_000, 50),
                          LeiosVoteTrace.Hop.OFF,
                          com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits
                              .WireGeneration.W41));
      try {
        FakeUpstream.Accepted accepted = upstream.acceptOne();
        // bean's own W41 producer, with endless content: it answers every pipelined request and,
        // after MsgQuit, cancels what is still owed and ends with MsgDone.
        Thread server =
            Thread.ofVirtual()
                .start(
                    () -> {
                      new DemoLeiosNotifyServer(
                              accepted.notifyChannel(),
                              () -> nextVote(served),
                              "intake-test",
                              com.zw3rk.bean.network.protocols.ProtocolViolationLog.shared(),
                              com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits
                                  .WireGeneration.W41)
                          .serve(() -> true);
                      serverEnded.set(true);
                    });
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (served.get() < 300 && System.nanoTime() < deadline) {
          Thread.sleep(5);
        }
        running.set(false);
        intake.join(20_000);
        server.join(10_000);
        LeiosNotifyPipelineStats.Link link =
            LeiosNotifyPipelineStats.shared().link("intake:localhost:" + upstream.port());
        assertEquals(1, link.quits(), "the quit read every owed reply and the MsgDone");
        assertEquals(0, link.outstanding.get());
        assertEquals(true, serverEnded.get(), "the producer's serve() ended after MsgDone");
      } finally {
        running.set(false);
        intake.interrupt();
      }
    }
  }

  /** A 48-byte vote signature carrying the compressed-G1 flag, which the vote decoder requires. */
  private static byte[] flaggedSig() {
    byte[] sig = new byte[48];
    sig[0] = (byte) 0x80;
    return sig;
  }
}
