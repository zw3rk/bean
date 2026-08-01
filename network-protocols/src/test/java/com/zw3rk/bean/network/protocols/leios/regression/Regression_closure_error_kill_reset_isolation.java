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
package com.zw3rk.bean.network.protocols.leios.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetchServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotifyServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosClosurePuller;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosEbFollower;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (2026-07-17 closure-loss RCA) — an upstream <b>connection-killing closure reply</b>
 * must cost a throwaway socket, never the standing notify stream. The w27+ upstream offers an EB
 * before completing its own closure ({@code missingEbTxs}, {@code LeiosDemoLogic.hs:431}); a
 * {@code MsgLeiosBlockTxsRequest} naming a tx its DB lacks hits {@code error "Missing txBytes for
 * offset …"} ({@code LeiosDemoLogic.hs:182}) → TCP reset. When the pull rode the standing
 * notify/fetch connection, the reset killed the notify stream too and the EB was never re-offered:
 * 89 resets : 89 permanently lost closures (1:1, audited), ~75% of announced closures lost, votes
 * on ~31% of EBs.
 *
 * <p>Pins (the owner-approved strategy — {@link LeiosClosurePuller} wired into {@code
 * followInto}):
 *
 * <ul>
 *   <li><b>reset isolation</b> — a bare-BlockOffer closure is pulled on a fresh throwaway
 *       connection; an upstream kill there is retried on another fresh connection, the closure
 *       lands, and the standing notify stream keeps delivering offers;
 *   <li><b>defer-then-pull</b> — when the peer's {@code BlockTxsOffer} arrives within the defer
 *       window, the pull happens on the standing link (offer ⇒ the peer holds the closure ⇒ no
 *       error possible) and NO throwaway connection is dialed;
 *   <li><b>escalation</b> — an offered-but-failed standing pull falls back to the throwaway
 *       ladder;
 *   <li><b>bounded give-up</b> — an upstream that always kills exhausts the ladder cleanly: no
 *       wedge, no unbounded redials, the standing follow continues.
 * </ul>
 */
final class Regression_closure_error_kill_reset_isolation {

  private static final long MAGIC = 164;

  // ---------------------------------------------------------------------------------------------
  // Harness
  // ---------------------------------------------------------------------------------------------

  /** A connected loopback TCP mux pair for the STANDING link (the Regression_126 pattern). */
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
   * The upstream the THROWAWAY connections dial: a real TCP accept loop (handshake + LeiosFetch
   * responder) over a backing store, whose first {@code killBudget} closure requests emulate the
   * upstream {@code error "Missing txBytes…"} — the whole connection is torn down mid-request.
   */
  private static final class KillingUpstream implements AutoCloseable {
    private final ServerSocket listener;
    private final LeiosRelayStore backing;
    private final AtomicInteger killBudget;
    final AtomicInteger kills = new AtomicInteger();
    final ConcurrentHashMap<Long, AtomicInteger> txsAsksBySlot = new ConcurrentHashMap<>();
    private volatile boolean running = true;

    KillingUpstream(LeiosRelayStore backing, int killFirstN) throws IOException {
      this.backing = backing;
      this.killBudget = new AtomicInteger(killFirstN);
      this.listener = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
      Thread.ofVirtual()
          .name("killing-upstream-accept")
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

    int txsAsks(DemoPoint p) {
      AtomicInteger n = txsAsksBySlot.get(p.slot());
      return n == null ? 0 : n.get();
    }

    private void serveOne(Socket s) {
      try {
        Mux mux = new Mux(new StreamBearer(s.getInputStream(), s.getOutputStream()));
        mux.start();
        HandshakeServer.respond(mux.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC);
        DemoLeiosFetchServer.Store gate =
            new DemoLeiosFetchServer.Store() {
              @Override
              public java.util.Optional<DemoLeiosFetch.Block> block(DemoPoint p) {
                return backing.block(p);
              }

              @Override
              public List<byte[]> txs(DemoPoint p, List<DemoLeiosFetch.ChunkBitmap> bitmaps) {
                txsAsksBySlot.computeIfAbsent(p.slot(), k -> new AtomicInteger()).incrementAndGet();
                if (killBudget.getAndDecrement() > 0) {
                  // The upstream `error`: the exception tears down the whole connection.
                  kills.incrementAndGet();
                  try {
                    s.close();
                  } catch (IOException ignored) {
                    // closing is the kill — nothing else to do
                  }
                  return List.of();
                }
                return backing.txs(p, bitmaps);
              }
            };
        new DemoLeiosFetchServer(mux.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID), gate)
            .serve(() -> running);
      } catch (RuntimeException | IOException ended) {
        // connection over (or killed) — the accept loop keeps serving new dials
      }
    }

    @Override
    public void close() throws IOException {
      running = false;
      listener.close();
    }
  }

  /** Wraps a fetch store, counting closure (txs) requests — pins standing-link request counts. */
  private static final class CountingStore implements DemoLeiosFetchServer.Store {
    private final DemoLeiosFetchServer.Store inner;
    final AtomicInteger txsRequests = new AtomicInteger();
    volatile boolean serveEmpty; // when set, closure replies carry no bodies (a failing peer)

    CountingStore(DemoLeiosFetchServer.Store inner) {
      this.inner = inner;
    }

    @Override
    public java.util.Optional<DemoLeiosFetch.Block> block(DemoPoint p) {
      return inner.block(p);
    }

    @Override
    public List<byte[]> txs(DemoPoint p, List<DemoLeiosFetch.ChunkBitmap> bitmaps) {
      txsRequests.incrementAndGet();
      return serveEmpty ? List.of() : inner.txs(p, bitmaps);
    }
  }

  private static List<byte[]> txs(int count, int seed) {
    List<byte[]> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      out.add(new byte[] {(byte) i, (byte) seed, 0x66});
    }
    return out;
  }

  private static DemoLeiosFetch.Block ebOver(List<byte[]> bodies) {
    return new DemoLeiosFetch.Block(
        bodies.stream().map(b -> new DemoLeiosFetch.TxRef(Blake2b.hash256(b), b.length)).toList());
  }

  private static void poll(java.util.function.BooleanSupplier done) throws InterruptedException {
    for (int i = 0; i < 400 && !done.getAsBoolean(); i++) {
      Thread.sleep(25);
    }
    assertTrue(done.getAsBoolean(), "condition not reached within the poll budget");
  }

  /** Serve notify (from {@code upstream}'s subscription) + fetch ({@code store}) on the muxes. */
  private static void serveStanding(
      Muxes m, LeiosRelayStore upstream, DemoLeiosFetchServer.Store fetchStore, AtomicBoolean run) {
    Thread.ofVirtual()
        .start(
            () ->
                new DemoLeiosFetchServer(
                        m.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID), fetchStore)
                    .serve(run::get));
    Thread.ofVirtual()
        .start(
            () ->
                new DemoLeiosNotifyServer(
                        m.server.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID),
                        upstream.notificationSource())
                    .serve(run::get));
  }

  /** Run the puller-wired follow loop on its own thread (ends when the muxes close). */
  private static Thread startFollow(
      Muxes m, LeiosRelayStore consumer, LeiosClosurePuller puller) {
    return Thread.ofVirtual()
        .name("test-standing-follow")
        .start(
            () -> {
              try {
                LeiosEbFollower.followInto(
                    m.client.channel(DemoLeiosNotify.MINI_PROTOCOL_ID),
                    m.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
                    consumer,
                    Integer.MAX_VALUE,
                    2_000_000_000L,
                    puller);
              } catch (RuntimeException ended) {
                // the standing link closed — the loop ends with it (mirrors follow())
              }
            });
  }

  // ---------------------------------------------------------------------------------------------
  // Pins
  // ---------------------------------------------------------------------------------------------

  @Test
  @Timeout(45)
  void upstreamKillCostsAThrowawaySocketNeverTheNotifyStream() throws Exception {
    List<byte[]> bodies1 = txs(3, 1);
    DemoLeiosFetch.Block eb1 = ebOver(bodies1);
    DemoPoint p1 = new DemoPoint(5001, eb1.computeEbHash());
    List<byte[]> bodies2 = txs(2, 2);
    DemoLeiosFetch.Block eb2 = ebOver(bodies2);
    DemoPoint p2 = new DemoPoint(5002, eb2.computeEbHash());

    // The standing upstream: offers EB bodies but NEVER a BlockTxsOffer (bare offers — the
    // degraded-net shape); its fetch store serves bodies only. Closure requests on the standing
    // link would be the RCA bug — counted and asserted zero.
    LeiosRelayStore standingUpstream = new LeiosRelayStore();
    standingUpstream.putEb(p1, eb1);
    CountingStore standingFetch = new CountingStore(standingUpstream);

    // The dial target: holds BOTH closures; the FIRST closure request anywhere on it kills the
    // connection (the upstream error), later requests serve.
    LeiosRelayStore dialBacking = new LeiosRelayStore();
    dialBacking.putEb(p1, eb1);
    dialBacking.putTxs(p1, bodies1);
    dialBacking.putEb(p2, eb2);
    dialBacking.putTxs(p2, bodies2);

    LeiosRelayStore consumer = new LeiosRelayStore();
    ConcurrentHashMap<Long, List<byte[]>> persisted = new ConcurrentHashMap<>();
    consumer.setEbTxObserver(
        (slot, ebHash, txs) -> persisted.put(slot, txs)); // #193 persist populate point still fires

    AtomicBoolean run = new AtomicBoolean(true);
    AtomicInteger dials = new AtomicInteger();
    try (Muxes m = new Muxes();
        KillingUpstream killer = new KillingUpstream(dialBacking, 1)) {
      serveStanding(m, standingUpstream, standingFetch, run);
      try (LeiosClosurePuller puller =
          new LeiosClosurePuller(
              (point, timeout) -> {
                dials.incrementAndGet();
                return LeiosEbFollower.fetchClosure(
                    "127.0.0.1", killer.port(), MAGIC, point, consumer);
              },
              consumer,
              run::get,
              150,
              new long[] {0, 250, 500},
              2)) {
        startFollow(m, consumer, puller);

        // The first throwaway dial is killed by the upstream error; the ladder's next rung dials
        // a FRESH connection and completes the closure.
        poll(() -> consumer.hasTxs(p1));
        assertEquals(1, killer.kills.get(), "the first closure request hit the error-kill");
        assertTrue(dials.get() >= 2, "the retry used a fresh throwaway connection");
        assertEquals(
            0,
            standingFetch.txsRequests.get(),
            "the standing link NEVER carries a bare-offer closure request (the RCA bug)");
        assertEquals(3, persisted.get(p1.slot()).size(), "#193 persist fired for the closure");

        // The standing notify stream survived the kill: a NEW offer still flows and is fetched.
        standingUpstream.putEb(p2, eb2);
        poll(() -> consumer.block(p2).isPresent());
        poll(() -> consumer.hasTxs(p2)); // its ladder pulls from the (now serving) upstream
      } finally {
        run.set(false);
      }
    }
  }

  @Test
  @Timeout(45)
  void offerWithinDeferPullsOnTheStandingLinkWithoutDialing() throws Exception {
    List<byte[]> bodies = txs(3, 3);
    DemoLeiosFetch.Block eb = ebOver(bodies);
    DemoPoint p = new DemoPoint(6001, eb.computeEbHash());

    // The upstream COMPLETED its closure: the subscription seeds BlockOffer + BlockTxsOffer.
    LeiosRelayStore standingUpstream = new LeiosRelayStore();
    standingUpstream.putEb(p, eb);
    standingUpstream.putTxs(p, bodies);
    CountingStore standingFetch = new CountingStore(standingUpstream);

    LeiosRelayStore consumer = new LeiosRelayStore();
    AtomicBoolean run = new AtomicBoolean(true);
    AtomicInteger dials = new AtomicInteger();
    try (Muxes m = new Muxes()) {
      serveStanding(m, standingUpstream, standingFetch, run);
      try (LeiosClosurePuller puller =
          new LeiosClosurePuller(
              (point, timeout) -> {
                dials.incrementAndGet();
                return false;
              },
              consumer,
              run::get,
              500,
              new long[] {0},
              2)) {
        LeiosEbFollower.Stats stats =
            LeiosEbFollower.followInto(
                m.client.channel(DemoLeiosNotify.MINI_PROTOCOL_ID),
                m.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
                consumer,
                2, // exactly the seeded BlockOffer + BlockTxsOffer
                2_000_000_000L,
                puller);

        assertEquals(1, stats.ebsStored());
        assertEquals(3, stats.verifiedTxs(), "the closure was pulled on the STANDING link");
        assertTrue(consumer.hasTxs(p));
        assertTrue(standingFetch.txsRequests.get() >= 1, "the on-offer pull used the offer path");
        Thread.sleep(800); // well past the defer + rung 0
        assertEquals(0, dials.get(), "no throwaway connection when the offer arrives in time");
        assertEquals(0, puller.pendingCount());
      } finally {
        run.set(false);
      }
    }
  }

  @Test
  @Timeout(45)
  void offeredButFailedStandingPullEscalatesToTheLadder() throws Exception {
    List<byte[]> bodies = txs(2, 4);
    DemoLeiosFetch.Block eb = ebOver(bodies);
    DemoPoint p = new DemoPoint(6002, eb.computeEbHash());

    // The upstream OFFERS the closure but its standing fetch serves empty replies (a broken
    // peer): the standing pull exhausts, then the ladder must salvage on a throwaway connection.
    LeiosRelayStore standingUpstream = new LeiosRelayStore();
    standingUpstream.putEb(p, eb);
    standingUpstream.putTxs(p, bodies);
    CountingStore standingFetch = new CountingStore(standingUpstream);
    standingFetch.serveEmpty = true;

    LeiosRelayStore dialBacking = new LeiosRelayStore();
    dialBacking.putEb(p, eb);
    dialBacking.putTxs(p, bodies);

    LeiosRelayStore consumer = new LeiosRelayStore();
    AtomicBoolean run = new AtomicBoolean(true);
    AtomicInteger dials = new AtomicInteger();
    try (Muxes m = new Muxes();
        KillingUpstream killer = new KillingUpstream(dialBacking, 0)) {
      serveStanding(m, standingUpstream, standingFetch, run);
      try (LeiosClosurePuller puller =
          new LeiosClosurePuller(
              (point, timeout) -> {
                dials.incrementAndGet();
                return LeiosEbFollower.fetchClosure(
                    "127.0.0.1", killer.port(), MAGIC, point, consumer);
              },
              consumer,
              run::get,
              400,
              new long[] {0, 200},
              2)) {
        startFollow(m, consumer, puller);
        poll(() -> consumer.hasTxs(p));
        assertTrue(dials.get() >= 1, "the failed standing pull escalated to the ladder");
        assertTrue(
            standingFetch.txsRequests.get() >= 1, "the standing on-offer pull was attempted first");
      } finally {
        run.set(false);
      }
    }
  }

  @Test
  @Timeout(45)
  void alwaysKillingUpstreamExhaustsTheLadderCleanly() throws Exception {
    List<byte[]> bodies1 = txs(2, 5);
    DemoLeiosFetch.Block eb1 = ebOver(bodies1);
    DemoPoint p1 = new DemoPoint(7001, eb1.computeEbHash());
    List<byte[]> bodies2 = txs(2, 6);
    DemoLeiosFetch.Block eb2 = ebOver(bodies2);
    DemoPoint p2 = new DemoPoint(7002, eb2.computeEbHash());

    LeiosRelayStore standingUpstream = new LeiosRelayStore();
    standingUpstream.putEb(p1, eb1);
    CountingStore standingFetch = new CountingStore(standingUpstream);

    LeiosRelayStore dialBacking = new LeiosRelayStore();
    dialBacking.putEb(p1, eb1);
    dialBacking.putTxs(p1, bodies1);
    dialBacking.putEb(p2, eb2);
    dialBacking.putTxs(p2, bodies2);

    LeiosRelayStore consumer = new LeiosRelayStore();
    AtomicBoolean run = new AtomicBoolean(true);
    try (Muxes m = new Muxes();
        KillingUpstream killer = new KillingUpstream(dialBacking, Integer.MAX_VALUE)) {
      serveStanding(m, standingUpstream, standingFetch, run);
      try (LeiosClosurePuller puller =
          new LeiosClosurePuller(
              (point, timeout) ->
                  LeiosEbFollower.fetchClosure("127.0.0.1", killer.port(), MAGIC, point, consumer),
              consumer,
              run::get,
              100,
              new long[] {0, 120, 240},
              2)) {
        startFollow(m, consumer, puller);

        // The ladder dials exactly once per rung, then gives up — no wedge, no unbounded retry.
        poll(() -> killer.txsAsks(p1) == 3);
        poll(() -> puller.pendingCount() == 0);
        Thread.sleep(400);
        assertEquals(3, killer.txsAsks(p1), "no redials after the ladder is exhausted");
        assertFalse(consumer.hasTxs(p1), "the closure is honestly absent (given up)");

        // The standing notify stream is untouched: the next offer still flows and its EB body
        // is fetched + stored on the standing link.
        standingUpstream.putEb(p2, eb2);
        poll(() -> consumer.block(p2).isPresent());
        assertEquals(
            0, standingFetch.txsRequests.get(), "still no closure requests on the standing link");
      } finally {
        run.set(false);
      }
    }
  }
}
