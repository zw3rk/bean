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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@link ClosurePullTimers}: off it costs nothing and records nothing; on, every closure pull gets
 * one line naming its path, rung, connection kind and the connection's age, and the summary folds
 * the lines by connection and lock state.
 */
final class ClosurePullTimersTest {

  private static final long MAGIC = 164;
  private static final long REPLY_TIMEOUT_NANOS = 2_000_000_000L;

  private final List<String> lines = new CopyOnWriteArrayList<>();

  @AfterEach
  void uninstall() {
    ClosurePullTimers.install(null);
  }

  private ClosurePullTimers installCapturing(AtomicLong clock, long summaryMillis) {
    ClosurePullTimers timers = new ClosurePullTimers(lines::add, clock::get, summaryMillis);
    ClosurePullTimers.install(timers);
    return timers;
  }

  /** Parse {@code key=value} tokens of one line. */
  private static Map<String, String> fields(String line) {
    Map<String, String> out = new HashMap<>();
    for (String token : line.split(" ")) {
      int eq = token.indexOf('=');
      if (eq > 0) {
        out.put(token.substring(0, eq), token.substring(eq + 1));
      }
    }
    return out;
  }

  private List<String> pullLines() {
    return lines.stream().filter(l -> l.startsWith("⏱️ closure-pull ")).toList();
  }

  @Test
  @DisplayName("(-) off: begin is null, within runs the body bare, finish records nothing")
  void offIsInert() {
    assertNull(ClosurePullTimers.active());
    ClosurePullTimers.Pull pull =
        ClosurePullTimers.begin(
            ClosurePullTimers.PATH_RACE, 0, "a:1", new DemoPoint(1, new byte[32]));
    assertNull(pull);
    assertEquals("ran", ClosurePullTimers.within(pull, () -> "ran"));
    assertNull(ClosurePullTimers.current(), "nothing is bound when off");
    ClosurePullTimers.finish(pull, ClosureFetchOutcome.SERVED); // no NPE, no line
    assertTrue(lines.isEmpty());
  }

  @Test
  @DisplayName("(+) a line carries every field; age past 887 s reads locked=no")
  void lineFields() {
    installCapturing(new AtomicLong(), Long.MAX_VALUE);
    DemoPoint point = new DemoPoint(42, new byte[32]);
    ClosurePullTimers.Pull pull =
        ClosurePullTimers.begin(
            ClosurePullTimers.PATH_OFFER, ClosurePullTimers.NO_RUNG, "b:2", point);
    ClosurePullTimers.within(
        pull,
        () -> {
          ClosurePullTimers.Pull bound = ClosurePullTimers.current();
          bound.connection(ClosurePullTimers.Conn.STANDING, 900_000, 0);
          bound.received(1000);
          bound.received(500);
          bound.verified(7);
          return null;
        });
    assertNull(ClosurePullTimers.current(), "the binding ends with within");
    ClosurePullTimers.finish(pull, ClosureFetchOutcome.SERVED);

    Map<String, String> f = fields(pullLines().getFirst());
    assertEquals("OFFER", f.get("path"));
    assertEquals("-", f.get("rung"));
    assertEquals("b:2", f.get("src"));
    assertEquals("42", f.get("slot"));
    assertEquals("000000000000", f.get("eb"));
    assertEquals("STANDING", f.get("conn"));
    assertEquals("900000", f.get("age_ms"));
    assertEquals("no", f.get("locked"));
    assertEquals("0", f.get("setup_ms"));
    assertEquals("SERVED", f.get("outcome"));
    assertEquals("1500", f.get("bytes"));
    assertEquals("7", f.get("txs"));
    assertTrue(f.containsKey("ms"));
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) a racing rung over a fresh dial: path=RACE rung=0 conn=FRESH, bytes and txs")
  void racingFreshDial() throws Exception {
    installCapturing(new AtomicLong(), Long.MAX_VALUE);
    List<byte[]> txs = bodies(3, 1);
    DemoLeiosFetch.Block eb = ebOver(txs);
    DemoPoint point = new DemoPoint(1581003, eb.computeEbHash());
    LeiosRelayStore serving = new LeiosRelayStore();
    serving.putEb(point, eb);
    serving.putTxs(point, txs);
    LeiosRelayStore local = new LeiosRelayStore();
    try (Upstream up = new Upstream(serving)) {
      LeiosClosureSource source = new LeiosClosureSource("127.0.0.1", up.port(), MAGIC);
      LeiosClosureSources sources =
          LeiosClosureSources.of(source, List.of(new LeiosClosureSource("127.0.0.1", 1, MAGIC)));
      LeiosClosurePuller.Dialer racer =
          sources.racingDialer(
              (s, p, timeout, connection) ->
                  LeiosEbFollower.fetchClosureOutcome(
                      s.host(), s.port(), s.magic(), p, local, timeout, connection),
              LeiosClosureSources.AttemptObserver.NONE,
              1);
      assertTrue(racer.pull(point, REPLY_TIMEOUT_NANOS, 0));
    }
    Map<String, String> f = fields(awaitPullLine());
    assertEquals("RACE", f.get("path"));
    assertEquals("0", f.get("rung"));
    assertTrue(f.get("src").startsWith("127.0.0.1:"), f.get("src"));
    assertEquals("FRESH", f.get("conn"));
    assertEquals("yes", f.get("locked"), "a fresh dial is always inside the stranger lock");
    assertEquals("SERVED", f.get("outcome"));
    assertEquals("3", f.get("txs"));
    assertTrue(Long.parseLong(f.get("bytes")) > 0, "body and tx replies are counted");
    assertTrue(Long.parseLong(f.get("age_ms")) >= 0);
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) a rotating rung names its rung; a dead peer is CONNECT_FAILED with conn=NONE")
  void rotatingRungAndConnectFailure() throws Exception {
    installCapturing(new AtomicLong(), Long.MAX_VALUE);
    int dead = deadPort();
    LeiosClosureSources sources =
        LeiosClosureSources.of(
            new LeiosClosureSource("127.0.0.1", dead, MAGIC),
            List.of(new LeiosClosureSource("localhost", dead, MAGIC)));
    LeiosRelayStore local = new LeiosRelayStore();
    LeiosClosurePuller.Dialer rotating =
        sources.rotatingDialer(
            (s, p, timeout) ->
                LeiosEbFollower.fetchClosureOutcome(
                    s.host(), s.port(), s.magic(), p, local, timeout),
            LeiosClosureSources.AttemptObserver.NONE);
    DemoPoint point = new DemoPoint(5, new byte[32]);
    rotating.pull(point, REPLY_TIMEOUT_NANOS, 1);
    Map<String, String> f = fields(pullLines().getFirst());
    assertEquals("ROTATE", f.get("path"));
    assertEquals("1", f.get("rung"));
    assertEquals("localhost:" + dead + ":164", f.get("src"), "rung 1 rotates onto source 1");
    assertEquals("NONE", f.get("conn"));
    assertEquals("-1", f.get("age_ms"));
    assertEquals("?", f.get("locked"));
    assertEquals("CONNECT_FAILED", f.get("outcome"));
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) the directed dial reports the fetch's own outcome, not just held/missed")
  void directedDialReportsOutcome() throws Exception {
    installCapturing(new AtomicLong(), Long.MAX_VALUE);
    LeiosRelayStore local = new LeiosRelayStore();
    DemoPoint point = new DemoPoint(6, new byte[32]);
    int dead = deadPort();
    try (LeiosClosurePuller puller =
        new LeiosClosurePuller((p, t) -> false, local, () -> true, 0, new long[] {}, 1)) {
      puller.armOfferGraph(
          new LeiosOfferBook(),
          (p, source, timeout) ->
              LeiosEbFollower.fetchClosureOutcome(
                      source.host(), source.port(), source.magic(), p, local, timeout)
                  .held());
      puller.offerDirected(point, new LeiosClosureSource("127.0.0.1", dead, MAGIC));
      Map<String, String> f = fields(awaitPullLine());
      assertEquals("DIRECTED", f.get("path"));
      assertEquals("-", f.get("rung"));
      assertEquals("CONNECT_FAILED", f.get("outcome"));
    }
  }

  @Test
  @DisplayName("(+) the summary folds by conn and lock state, counts held, and resets its window")
  void summaryAggregates() {
    AtomicLong clock = new AtomicLong(1_000_000);
    ClosurePullTimers timers = installCapturing(clock, 60_000);
    timers.setStatus(() -> "fetch-links: n=13");
    record(
        ClosurePullTimers.PATH_RACE,
        0,
        ClosurePullTimers.Conn.FRESH,
        40,
        ClosureFetchOutcome.SERVED);
    record(
        ClosurePullTimers.PATH_RACE,
        0,
        ClosurePullTimers.Conn.FRESH,
        40,
        ClosureFetchOutcome.EB_ABSENT);
    record(
        ClosurePullTimers.PATH_DIRECTED,
        ClosurePullTimers.NO_RUNG,
        ClosurePullTimers.Conn.LINK,
        1_000_000,
        ClosureFetchOutcome.SERVED);
    assertTrue(lines.stream().noneMatch(l -> l.contains("summary")), "the window is not over");
    clock.addAndGet(60_000);
    record(
        ClosurePullTimers.PATH_RACE,
        1,
        ClosurePullTimers.Conn.FRESH,
        30,
        ClosureFetchOutcome.SERVED);
    String summary =
        lines.stream()
            .filter(l -> l.startsWith("⏱️ closure-pull-summary"))
            .findFirst()
            .orElseThrow();
    assertTrue(summary.contains("window_s=60"), summary);
    assertTrue(summary.contains("FRESH/locked n=3 held=2"), summary);
    assertTrue(summary.contains("LINK/aged n=1 held=1"), summary);
    assertTrue(summary.contains("EB_ABSENT:1"), summary);
    assertTrue(summary.contains("RACE0=1") && summary.contains("RACE1=1"), summary);
    assertTrue(summary.contains("DIRECTED=1"), summary);
    assertTrue(summary.endsWith(" | fetch-links: n=13"), "the link status rides the summary");
    assertEquals(4, timers.totalPulls());
    String next = timers.summaryNow();
    assertFalse(next.contains("FRESH/locked"), "the window was reset: " + next);
  }

  private static void record(
      String path, int rung, ClosurePullTimers.Conn conn, long ageMillis, ClosureFetchOutcome o) {
    ClosurePullTimers.Pull pull =
        ClosurePullTimers.begin(path, rung, "x:1", new DemoPoint(7, new byte[32]));
    pull.connection(conn, ageMillis, 0);
    ClosurePullTimers.finish(pull, o);
  }

  @Test
  @Timeout(45)
  @DisplayName("(+) the standing link's on-offer pull: path=OFFER conn=STANDING, txs and bytes")
  void standingOfferPull() throws Exception {
    installCapturing(new AtomicLong(), Long.MAX_VALUE);
    List<byte[]> txs = bodies(2, 9);
    DemoLeiosFetch.Block eb = ebOver(txs);
    DemoPoint point = new DemoPoint(4711, eb.computeEbHash());
    LeiosRelayStore upstream = new LeiosRelayStore();
    upstream.putEb(point, eb);
    upstream.putTxs(point, txs);
    LeiosRelayStore consumer = new LeiosRelayStore();
    java.util.concurrent.atomic.AtomicBoolean running =
        new java.util.concurrent.atomic.AtomicBoolean(true);
    try (MuxPair m = new MuxPair();
        LeiosClosurePuller puller =
            new LeiosClosurePuller((pt, t) -> false, consumer, running::get)) {
      Thread.ofVirtual()
          .start(
              () ->
                  new DemoLeiosFetchServer(
                          m.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID), upstream)
                      .serve(running::get));
      java.util.concurrent.LinkedBlockingQueue<DemoLeiosNotify> script =
          new java.util.concurrent.LinkedBlockingQueue<>(
              List.of(new DemoLeiosNotify.BlockTxsOffer(point), new DemoLeiosNotify.Done()));
      Thread.ofVirtual()
          .start(
              () ->
                  new DemoLeiosNotifyServer(
                          m.server.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID), script::take)
                      .serve(running::get));
      LeiosEbFollower.followInto(
          m.client.channel(DemoLeiosNotify.MINI_PROTOCOL_ID),
          m.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
          consumer,
          8,
          REPLY_TIMEOUT_NANOS,
          puller);
      assertTrue(consumer.hasTxs(point));
    } finally {
      running.set(false);
    }
    Map<String, String> f = fields(pullLines().getFirst());
    assertEquals("OFFER", f.get("path"));
    assertEquals("STANDING", f.get("conn"));
    assertEquals("0", f.get("setup_ms"), "a standing pull pays no dial");
    assertEquals("SERVED", f.get("outcome"));
    assertEquals("2", f.get("txs"));
    assertTrue(Long.parseLong(f.get("bytes")) > 0);
  }

  /** A connected loopback TCP mux pair. */
  private static final class MuxPair implements AutoCloseable {
    final Mux client;
    final Mux server;
    private final ServerSocket listener;
    private final Socket clientSocket;
    private final Socket serverSocket;

    MuxPair() throws IOException {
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

  private String awaitPullLine() throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      List<String> got = pullLines();
      if (!got.isEmpty()) {
        return got.getFirst();
      }
      Thread.sleep(10);
    }
    throw new AssertionError("no closure-pull line; lines=" + lines);
  }

  // ---------------------------------------------------------------------------------------------
  // Harness: one accept-loop TCP upstream serving a LeiosRelayStore
  // ---------------------------------------------------------------------------------------------

  private static final class Upstream implements AutoCloseable {
    private final ServerSocket listener;
    private final DemoLeiosFetchServer.Store store;
    private volatile boolean running = true;

    Upstream(LeiosRelayStore backing) throws IOException {
      this.store =
          new DemoLeiosFetchServer.Store() {
            @Override
            public Optional<DemoLeiosFetch.Block> block(DemoPoint p) {
              return backing.block(p);
            }

            @Override
            public List<byte[]> txs(DemoPoint p, List<DemoLeiosFetch.ChunkBitmap> bitmaps) {
              return backing.txs(p, bitmaps);
            }
          };
      this.listener = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
      Thread.ofVirtual()
          .start(
              () -> {
                while (running) {
                  try {
                    Socket s = listener.accept();
                    Thread.ofVirtual().start(() -> serveOne(s));
                  } catch (IOException closed) {
                    return;
                  }
                }
              });
    }

    int port() {
      return listener.getLocalPort();
    }

    private void serveOne(Socket s) {
      try {
        Mux mux = new Mux(new StreamBearer(s.getInputStream(), s.getOutputStream()));
        mux.start();
        HandshakeServer.respond(mux.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC);
        new DemoLeiosFetchServer(mux.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID), store)
            .serve(() -> running);
      } catch (RuntimeException | IOException ended) {
        // connection over
      }
    }

    @Override
    public void close() throws IOException {
      running = false;
      listener.close();
    }
  }

  private static List<byte[]> bodies(int count, int seed) {
    List<byte[]> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      out.add(new byte[] {(byte) i, (byte) seed, 0x5a});
    }
    return out;
  }

  private static DemoLeiosFetch.Block ebOver(List<byte[]> txs) {
    return new DemoLeiosFetch.Block(
        txs.stream().map(b -> new DemoLeiosFetch.TxRef(Blake2b.hash256(b), b.length)).toList());
  }

  private static int deadPort() throws IOException {
    try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      return s.getLocalPort();
    }
  }
}
