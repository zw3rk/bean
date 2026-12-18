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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch.Block;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch.ChunkBitmap;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch.TxRef;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosFetchAdmission.Config;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosFetchAdmission.Copy;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosFetchAdmission.Kind;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * BF-5 / LEIOS-W51 N2 (+ N11): fetch admission.
 *
 * <p>The audited upstream logic asks every offering peer for the same EB body or closure at once,
 * with no per-job multiplicity cap ({@code Jobs.hs:220-221} TODO), no global byte budget ({@code
 * Decision.hs:865-871}) and a decode + hash of every redundant reply before the discard. Bean's
 * in-window racer had the same shape (up to {@code raceWidth} full copies per EB). Now at most
 * {@code maxCopies} attempts hold one datum, a copy beyond the first needs every existing copy
 * stalled (w50 {@code Runtime.hs:299-304}), requests reserve under a node-wide byte budget, and a
 * reply for a datum already held is dropped undecoded.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
final class Regression_bf5_fetch_admission_caps {

  private static final long REPLY_TIMEOUT_NANOS = 5_000_000_000L;

  private static final List<byte[]> BODIES =
      List.of(
          new byte[] {(byte) 0x82, 0x01, 0x02},
          new byte[] {0x43, 0x0a, 0x0b, 0x0c},
          new byte[] {(byte) 0xa0});

  private static final Block EB = eb(BODIES);

  private static final DemoPoint POINT = new DemoPoint(27, EB.computeEbHash());

  /** Another non-empty EB: served under POINT it would be an EB_MISMATCH if it were decoded. */
  private static final Block OTHER_EB = eb(List.of(new byte[] {0x01}, new byte[] {0x02}));

  private final List<Mux> muxes = new CopyOnWriteArrayList<>();

  @AfterEach
  void tearDown() {
    muxes.forEach(Mux::close);
  }

  private static Block eb(List<byte[]> bodies) {
    List<TxRef> refs = new ArrayList<>();
    for (byte[] body : bodies) {
      refs.add(new TxRef(Blake2b.hash256(body), body.length));
    }
    return new Block(refs);
  }

  private static DemoPoint point(int tag) {
    byte[] hash = new byte[32];
    hash[0] = (byte) tag;
    return new DemoPoint(100 + tag, hash);
  }

  private static Config config(int copies, long hedgeMillis, long bytes) {
    return new Config(true, copies, TimeUnit.MILLISECONDS.toNanos(hedgeMillis), bytes);
  }

  // ---------------------------------------------------------------------------------------------
  // The gate itself, on a fake clock: no waiting, every decision observable.
  // ---------------------------------------------------------------------------------------------

  @Test
  @DisplayName("(+) N attempts for one datum: one copy admitted, the rest capped and send nothing")
  void manyAttemptsOneCopy() {
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    LeiosFetchAdmission admission = new LeiosFetchAdmission(config(2, 500, 1 << 20), clock::get);
    DemoPoint p = point(1);

    Copy primary = admission.enter(Kind.BODY, p, clock.get(), () -> false, () -> false);
    assertNotNull(primary, "the first copy is admitted at once (no added latency)");
    for (int i = 0; i < 7; i++) {
      assertNull(
          admission.enter(Kind.BODY, p, clock.get(), () -> false, () -> false),
          "a fresh, unstalled copy keeps the gate shut");
    }
    assertEquals(1, admission.counters().admitted());
    assertEquals(7, admission.counters().cappedMultiplicity());
    assertEquals(7, admission.counters().deferred());
    assertEquals(0, admission.counters().hedges());

    // Another datum (and the other kind of the same EB) is independent.
    assertNotNull(admission.enter(Kind.CLOSURE, p, clock.get(), () -> false, () -> false));
    assertNotNull(admission.enter(Kind.BODY, point(2), clock.get(), () -> false, () -> false));
  }

  @Test
  @DisplayName("(+) a hedge is admitted only after every copy stalled; never more than maxCopies")
  void hedgeAfterStallCappedAtK() {
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    LeiosFetchAdmission admission = new LeiosFetchAdmission(config(2, 500, 1 << 20), clock::get);
    DemoPoint p = point(3);

    Copy primary = admission.enter(Kind.CLOSURE, p, clock.get(), () -> false, () -> false);
    assertTrue(primary.request(1000, clock.get(), () -> false));
    clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(499));
    assertNull(
        admission.enter(Kind.CLOSURE, p, clock.get(), () -> false, () -> false),
        "499 ms unanswered is not yet a stall");

    clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(1));
    Copy hedge = admission.enter(Kind.CLOSURE, p, clock.get(), () -> false, () -> false);
    assertNotNull(hedge, "500 ms unanswered: one hedge");
    assertEquals(1, admission.counters().hedges());

    // The hedge's request is fresh, so the gate is shut again...
    assertTrue(hedge.request(1000, clock.get(), () -> false));
    assertNull(admission.enter(Kind.CLOSURE, p, clock.get(), () -> false, () -> false));
    // ...and even with both stalled, K = 2 is the cap.
    clock.addAndGet(TimeUnit.SECONDS.toNanos(10));
    assertNull(
        admission.enter(Kind.CLOSURE, p, clock.get(), () -> false, () -> false),
        "all copies stalled, but maxCopies is reached");
    assertEquals(2, admission.counters().admitted());

    // A copy that ends leaves at once: the next attempt is admitted (a hedge, since the other
    // remaining copy is stalled).
    primary.close();
    assertNotNull(admission.enter(Kind.CLOSURE, p, clock.get(), () -> false, () -> false));
  }

  @Test
  @DisplayName("(-) a copy between requests (or reply received) is not stalled: no hedge, ever")
  void unsentCopyNeverStalls() {
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    LeiosFetchAdmission admission = new LeiosFetchAdmission(config(2, 500, 1 << 20), clock::get);
    DemoPoint p = point(4);

    Copy primary = admission.enter(Kind.CLOSURE, p, clock.get(), () -> false, () -> false);
    clock.addAndGet(TimeUnit.SECONDS.toNanos(30));
    assertNull(admission.enter(Kind.CLOSURE, p, clock.get(), () -> false, () -> false));
    assertTrue(primary.request(10, clock.get(), () -> false));
    clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(100));
    primary.replied(); // a reply arrived: progress, the stall clock stops
    clock.addAndGet(TimeUnit.SECONDS.toNanos(30));
    assertNull(admission.enter(Kind.CLOSURE, p, clock.get(), () -> false, () -> false));
    assertEquals(0, admission.counters().hedges());

    primary.close();
    assertNotNull(
        admission.enter(Kind.CLOSURE, p, clock.get(), () -> false, () -> false),
        "the copy ended: the next attempt is a primary");
    assertEquals(0, admission.counters().hedges());
  }

  @Test
  @DisplayName("(+) the byte budget blocks admission and releases on reply, close and timeout")
  void byteBudgetBlocksAndReleases() {
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    LeiosFetchAdmission admission = new LeiosFetchAdmission(config(2, 500, 1000), clock::get);
    Copy a = admission.enter(Kind.CLOSURE, point(5), clock.get(), () -> false, () -> false);
    Copy b = admission.enter(Kind.CLOSURE, point(6), clock.get(), () -> false, () -> false);
    Copy c = admission.enter(Kind.BODY, point(7), clock.get(), () -> false, () -> false);

    assertTrue(a.request(800, clock.get(), () -> false));
    assertEquals(800, admission.counters().outstandingBytes());
    assertFalse(b.request(300, clock.get(), () -> false), "800 + 300 > 1000: held back");
    assertEquals(1, admission.counters().cappedBytes());
    assertTrue(b.request(200, clock.get(), () -> false), "800 + 200 fits");
    assertEquals(1000, admission.counters().outstandingBytes());

    a.replied(); // completion
    assertEquals(200, admission.counters().outstandingBytes());
    assertTrue(c.request(700, clock.get(), () -> false));
    b.close(); // failure: the attempt ends with its request outstanding
    assertEquals(700, admission.counters().outstandingBytes());
    c.replied(); // a reply timeout reports the same way
    assertEquals(0, admission.counters().outstandingBytes());

    // A request larger than the whole budget still goes when nothing is outstanding: delay,
    // never deadlock.
    assertTrue(a.request(5000, clock.get(), () -> false));
    assertFalse(c.request(1, clock.get(), () -> false));
    a.close();
    assertEquals(0, admission.counters().outstandingBytes());
    c.close();
  }

  @Test
  @DisplayName("(+) a waiter stops as soon as another copy landed the datum, and is counted")
  void heldWhileWaitingStops() throws Exception {
    LeiosFetchAdmission admission =
        new LeiosFetchAdmission(config(2, 60_000, 1 << 20), System::nanoTime);
    DemoPoint p = point(8);
    Copy primary = admission.enter(Kind.BODY, p, Long.MAX_VALUE, () -> false, () -> false);
    AtomicBoolean held = new AtomicBoolean();
    AtomicReference<Copy> got = new AtomicReference<>();
    CountDownLatch done = new CountDownLatch(1);
    long start = System.nanoTime();
    Thread waiter =
        Thread.ofVirtual()
            .start(
                () -> {
                  got.set(
                      admission.enter(
                          Kind.BODY,
                          p,
                          admission.deadlineAfter(30_000_000_000L),
                          held::get,
                          () -> false));
                  done.countDown();
                });
    Thread.sleep(100);
    held.set(true);
    assertTrue(done.await(5, TimeUnit.SECONDS), "the waiter returned once the datum was held");
    assertNull(got.get(), "nothing to request: the datum is held");
    assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5));
    assertEquals(1, admission.counters().heldWhileWaiting());
    waiter.join();
    primary.close();
  }

  @Test
  @DisplayName("(+) an interrupted waiter (a lost race being torn down) leaves with its flag kept")
  void interruptedWaiterLeaves() throws Exception {
    LeiosFetchAdmission admission =
        new LeiosFetchAdmission(config(2, 60_000, 1 << 20), System::nanoTime);
    DemoPoint p = point(9);
    Copy primary = admission.enter(Kind.BODY, p, Long.MAX_VALUE, () -> false, () -> false);
    AtomicBoolean flagKept = new AtomicBoolean();
    AtomicReference<Copy> got = new AtomicReference<>();
    Thread waiter =
        Thread.ofVirtual()
            .start(
                () -> {
                  got.set(
                      admission.enter(
                          Kind.BODY,
                          p,
                          admission.deadlineAfter(30_000_000_000L),
                          () -> false,
                          LeiosFetchAdmission.interrupted()));
                  flagKept.set(Thread.currentThread().isInterrupted());
                });
    Thread.sleep(100);
    waiter.interrupt();
    waiter.join(5_000);
    assertFalse(waiter.isAlive());
    assertNull(got.get());
    assertTrue(flagKept.get(), "the caller's teardown still sees the interrupt");
    primary.close();
  }

  @Test
  @DisplayName("(-) admission=false is the pre-BF-5 behaviour: every copy and request goes")
  void disabledAdmitsEverything() {
    LeiosFetchAdmission admission = new LeiosFetchAdmission(Config.disabled(), System::nanoTime);
    DemoPoint p = point(10);
    for (int i = 0; i < 8; i++) {
      Copy copy = admission.enter(Kind.BODY, p, 0, () -> false, () -> false);
      assertNotNull(copy);
      assertTrue(copy.request(Long.MAX_VALUE / 2, 0, () -> false));
    }
    assertEquals(0, admission.counters().admitted());
    assertEquals(0, admission.counters().outstandingBytes());
  }

  @Test
  @DisplayName("(+) defaults, overrides, lenient parsing and the kill switch")
  void configParsing() {
    Config d = Config.fromProperties(name -> null);
    assertTrue(d.enabled(), "default ON");
    assertEquals(LeiosFetchAdmission.MAX_COPIES_DEFAULT, d.maxCopies());
    assertEquals(2, d.maxCopies());
    assertEquals(TimeUnit.MILLISECONDS.toNanos(500), d.hedgeNanos());
    assertEquals(16L << 20, d.maxOutstandingBytes());

    Function<String, String> overrides =
        Map.of(
                LeiosFetchAdmission.MAX_COPIES_PROPERTY, "3",
                LeiosFetchAdmission.HEDGE_MILLIS_PROPERTY, " 250 ",
                LeiosFetchAdmission.MAX_OUTSTANDING_BYTES_PROPERTY, "1048576")
            ::get;
    Config o = Config.fromProperties(overrides);
    assertEquals(3, o.maxCopies());
    assertEquals(TimeUnit.MILLISECONDS.toNanos(250), o.hedgeNanos());
    assertEquals(1_048_576L, o.maxOutstandingBytes());

    Function<String, String> malformed =
        Map.of(
                LeiosFetchAdmission.MAX_COPIES_PROPERTY, "0",
                LeiosFetchAdmission.HEDGE_MILLIS_PROPERTY, "soon",
                LeiosFetchAdmission.MAX_OUTSTANDING_BYTES_PROPERTY, "-5")
            ::get;
    assertEquals(d, Config.fromProperties(malformed), "a typo costs the override, not the node");

    assertFalse(
        Config.fromProperties(Map.of(LeiosFetchAdmission.ENABLED_PROPERTY, "FALSE")::get)
            .enabled());
    assertTrue(
        Config.fromProperties(Map.of(LeiosFetchAdmission.ENABLED_PROPERTY, "yes")::get).enabled());
  }

  // ---------------------------------------------------------------------------------------------
  // The real fetch path over loopback LeiosFetch servers.
  // ---------------------------------------------------------------------------------------------

  /** A loopback LeiosFetch server for {@code store}. */
  private MuxChannel serve(DemoLeiosFetchServer.Store store) throws Exception {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    Mux clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    Mux serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    muxes.add(clientMux);
    muxes.add(serverMux);
    clientMux.start();
    serverMux.start();
    Thread.ofVirtual()
        .start(
            () ->
                new DemoLeiosFetchServer(
                        serverMux.responderChannel(MiniProtocolId.LEIOS_FETCH),
                        store,
                        "peer",
                        ProtocolViolationLog.shared(),
                        WireGeneration.W36)
                    .serve(() -> true));
    return clientMux.channel(MiniProtocolId.LEIOS_FETCH);
  }

  /** Serves EB / its closure; body requests are counted and held for {@code holdMillis}. */
  private static final class Peer implements DemoLeiosFetchServer.Store {
    final AtomicInteger bodyRequests = new AtomicInteger();
    final AtomicInteger txsRequests = new AtomicInteger();
    final AtomicInteger inFlight;
    final AtomicInteger maxInFlight;
    final long holdMillis;

    Peer(AtomicInteger inFlight, AtomicInteger maxInFlight, long holdMillis) {
      this.inFlight = inFlight;
      this.maxInFlight = maxInFlight;
      this.holdMillis = holdMillis;
    }

    @Override
    public Optional<Block> block(DemoPoint p) {
      bodyRequests.incrementAndGet();
      int now = inFlight.incrementAndGet();
      maxInFlight.accumulateAndGet(now, Math::max);
      try {
        Thread.sleep(holdMillis);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } finally {
        inFlight.decrementAndGet();
      }
      return p.equals(POINT) ? Optional.of(EB) : Optional.empty();
    }

    @Override
    public List<byte[]> txs(DemoPoint p, List<ChunkBitmap> bitmaps) {
      txsRequests.incrementAndGet();
      List<byte[]> served = new ArrayList<>();
      for (int idx : DemoLeiosFetch.selectedIndices(bitmaps)) {
        served.add(BODIES.get(idx).clone());
      }
      return served;
    }
  }

  private static ClosureFetchOutcome fetch(MuxChannel channel, LeiosRelayStore store) {
    return LeiosEbFollower.fetchClosureOnChannel(
        channel, "peer", POINT, store, REPLY_TIMEOUT_NANOS, WireGeneration.W36, null, null);
  }

  /** {@code n} peers asked for POINT at once into one store; the most body requests in flight. */
  private int fanOut(LeiosRelayStore store, int n, long holdMillis, List<ClosureFetchOutcome> out)
      throws Exception {
    AtomicInteger inFlight = new AtomicInteger();
    AtomicInteger maxInFlight = new AtomicInteger();
    List<MuxChannel> channels = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      channels.add(serve(new Peer(inFlight, maxInFlight, holdMillis)));
    }
    CountDownLatch go = new CountDownLatch(1);
    List<Thread> threads = new ArrayList<>();
    for (MuxChannel channel : channels) {
      threads.add(
          Thread.ofVirtual()
              .start(
                  () -> {
                    try {
                      go.await();
                      out.add(fetch(channel, store));
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                    }
                  }));
    }
    go.countDown();
    for (Thread t : threads) {
      t.join(30_000);
    }
    return maxInFlight.get();
  }

  @Test
  @DisplayName("(+) N2: four offering peers -> at most K=2 body copies in flight (one a hedge)")
  void fanOutIsCappedAtK() throws Exception {
    LeiosFetchAdmission admission =
        new LeiosFetchAdmission(config(2, 150, 16L << 20), System::nanoTime);
    LeiosRelayStore store = new LeiosRelayStore(admission);
    List<ClosureFetchOutcome> outcomes = new CopyOnWriteArrayList<>();

    int maxInFlight = fanOut(store, 4, 1_000, outcomes);

    assertEquals(2, maxInFlight, "one primary, one hedge after the primary stalled — never four");
    assertEquals(4, outcomes.size());
    outcomes.forEach(o -> assertTrue(o.held(), "every attempt ends holding the closure: " + o));
    assertTrue(store.hasTxs(POINT));
    assertEquals(1, admission.counters().hedges());
    assertTrue(
        admission.counters().redundantDiscarded() >= 1,
        "the hedge's late body reply is dropped undecoded");
    assertTrue(admission.counters().heldWhileWaiting() >= 2, "the other two never asked");
    assertEquals(0, admission.counters().outstandingBytes(), "every reservation returned");
  }

  @Test
  @DisplayName("(-) control: admission off, the same four peers are all asked at once (N2 shape)")
  void fanOutUncappedWhenDisabled() throws Exception {
    LeiosRelayStore store =
        new LeiosRelayStore(new LeiosFetchAdmission(Config.disabled(), System::nanoTime));
    List<ClosureFetchOutcome> outcomes = new CopyOnWriteArrayList<>();

    assertEquals(4, fanOut(store, 4, 500, outcomes));
    assertTrue(store.hasTxs(POINT));
  }

  @Test
  @DisplayName("(+) single offering peer: no added latency, no cap, no hedge")
  void singlePeerUnchanged() throws Exception {
    // A hedge time far beyond the test: any wait at the gate would show.
    LeiosFetchAdmission admission =
        new LeiosFetchAdmission(config(2, 600_000, 16L << 20), System::nanoTime);
    LeiosRelayStore store = new LeiosRelayStore(admission);
    Peer peer = new Peer(new AtomicInteger(), new AtomicInteger(), 0);
    MuxChannel channel = serve(peer);

    long start = System.nanoTime();
    assertEquals(ClosureFetchOutcome.SERVED, fetch(channel, store));
    assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5));
    assertTrue(store.hasTxs(POINT));
    assertEquals(1, peer.bodyRequests.get());
    assertEquals(1, peer.txsRequests.get());
    assertEquals(2, admission.counters().admitted(), "one body copy, one closure copy");
    assertEquals(0, admission.counters().cappedMultiplicity());
    assertEquals(0, admission.counters().cappedBytes());
    assertEquals(0, admission.counters().hedges());
    assertEquals(0, admission.counters().deferred());
    assertEquals(0, admission.counters().outstandingBytes());

    // Held: a second fetch asks nothing at all.
    assertEquals(ClosureFetchOutcome.SERVED, fetch(channel, store));
    assertEquals(1, peer.bodyRequests.get());
    assertEquals(1, peer.txsRequests.get());
  }

  @Test
  @DisplayName("(+) a stalled (silent) primary does not starve acquisition: the hedge serves it")
  void stalledPrimaryIsHedged() throws Exception {
    LeiosFetchAdmission admission =
        new LeiosFetchAdmission(config(2, 150, 16L << 20), System::nanoTime);
    LeiosRelayStore store = new LeiosRelayStore(admission);
    CountDownLatch silentAsked = new CountDownLatch(1);
    MuxChannel silent =
        serve(
            new DemoLeiosFetchServer.Store() {
              @Override
              public Optional<Block> block(DemoPoint p) {
                silentAsked.countDown();
                return Optional.empty(); // #126: a bean peer missing the body sends nothing
              }

              @Override
              public List<byte[]> txs(DemoPoint p, List<ChunkBitmap> bitmaps) {
                return List.of();
              }
            });
    MuxChannel honest = serve(new Peer(new AtomicInteger(), new AtomicInteger(), 0));

    AtomicReference<ClosureFetchOutcome> primary = new AtomicReference<>();
    Thread first =
        Thread.ofVirtual()
            .start(
                () ->
                    primary.set(
                        LeiosEbFollower.fetchClosureOnChannel(
                            silent,
                            "silent",
                            POINT,
                            store,
                            1_000_000_000L,
                            WireGeneration.W36,
                            null,
                            null)));
    assertTrue(silentAsked.await(5, TimeUnit.SECONDS), "the silent peer holds the primary copy");

    long start = System.nanoTime();
    assertEquals(ClosureFetchOutcome.SERVED, fetch(honest, store));
    long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    assertTrue(elapsedMillis < 900, "the hedge went before the primary's reply deadline");
    assertEquals(1, admission.counters().hedges());

    first.join(10_000);
    assertNotNull(primary.get());
    assertEquals(0, admission.counters().outstandingBytes(), "the timed-out request released");
  }

  @Test
  @DisplayName("(+) a body reply for a body already held is dropped undecoded, and counted")
  void redundantBodyReplyDiscarded() throws Exception {
    LeiosFetchAdmission admission =
        new LeiosFetchAdmission(config(2, 500, 16L << 20), System::nanoTime);
    LeiosRelayStore store = new LeiosRelayStore(admission);
    CountDownLatch asked = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    MuxChannel channel =
        serve(
            new DemoLeiosFetchServer.Store() {
              @Override
              public Optional<Block> block(DemoPoint p) {
                asked.countDown();
                try {
                  release.await();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
                // Not POINT's body: decoded and hashed it would be EB_MISMATCH.
                return Optional.of(OTHER_EB);
              }

              @Override
              public List<byte[]> txs(DemoPoint p, List<ChunkBitmap> bitmaps) {
                throw new AssertionError("the closure is held: nothing more is requested");
              }
            });
    AtomicReference<ClosureFetchOutcome> outcome = new AtomicReference<>();
    Thread t = Thread.ofVirtual().start(() -> outcome.set(fetch(channel, store)));
    assertTrue(asked.await(5, TimeUnit.SECONDS));
    // Another copy lands the body and its closure while this reply is in flight.
    store.putEb(POINT, EB);
    store.putTxs(POINT, BODIES);
    release.countDown();
    t.join(10_000);

    assertEquals(ClosureFetchOutcome.SERVED, outcome.get(), "the held datum, not EB_MISMATCH");
    assertEquals(1, admission.counters().redundantDiscarded());
  }

  @Test
  @DisplayName("(+) a closure reply for a closure already held is dropped undecoded, and counted")
  void redundantClosureReplyDiscarded() throws Exception {
    LeiosFetchAdmission admission =
        new LeiosFetchAdmission(config(2, 500, 16L << 20), System::nanoTime);
    LeiosRelayStore store = new LeiosRelayStore(admission);
    store.putEb(POINT, EB);
    CountDownLatch asked = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    MuxChannel channel =
        serve(
            new DemoLeiosFetchServer.Store() {
              @Override
              public Optional<Block> block(DemoPoint p) {
                throw new AssertionError("the body is held: it is never requested");
              }

              @Override
              public List<byte[]> txs(DemoPoint p, List<ChunkBitmap> bitmaps) {
                asked.countDown();
                try {
                  release.await();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
                List<byte[]> served = new ArrayList<>();
                for (int idx : DemoLeiosFetch.selectedIndices(bitmaps)) {
                  served.add(BODIES.get(idx).clone());
                }
                served.getFirst()[0] ^= 0x01; // decoded + hashed this is a commitment mismatch
                return served;
              }
            });
    long mismatchesBefore = LeiosEbFollower.closureCommitmentMismatches();
    AtomicReference<Object> outcome = new AtomicReference<>();
    Thread t =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    outcome.set(fetch(channel, store));
                  } catch (RuntimeException e) {
                    outcome.set(e);
                  }
                });
    assertTrue(asked.await(5, TimeUnit.SECONDS));
    store.putTxs(POINT, BODIES); // another copy completes the closure first
    release.countDown();
    t.join(10_000);

    assertEquals(ClosureFetchOutcome.SERVED, outcome.get(), "held; the late reply never judged");
    assertEquals(1, admission.counters().redundantDiscarded());
    assertEquals(mismatchesBefore, LeiosEbFollower.closureCommitmentMismatches());
  }

  @Test
  @DisplayName("(+) the standing BlockOffer path never re-requests a body the store holds")
  void standingOfferUsesTheHeldBody() throws Exception {
    LeiosFetchAdmission admission =
        new LeiosFetchAdmission(config(2, 500, 16L << 20), System::nanoTime);
    LeiosRelayStore store = new LeiosRelayStore(admission);
    store.putEb(POINT, EB);
    Peer peer = new Peer(new AtomicInteger(), new AtomicInteger(), 0);
    MuxChannel channel = serve(peer);

    // A puller-less caller pulls the closure inline after the body.
    LeiosEbFollower.onBlockOffer(
        new DemoLeiosNotify.BlockOffer(POINT, EB.totalTxBytes()),
        channel,
        store,
        REPLY_TIMEOUT_NANOS,
        REPLY_TIMEOUT_NANOS,
        null,
        WireGeneration.W36,
        null,
        new LeiosEbFollower.OfferTally());

    assertEquals(0, peer.bodyRequests.get(), "the held body is used, not re-fetched");
    assertEquals(1, peer.txsRequests.get());
    assertTrue(store.hasTxs(POINT));
  }
}
