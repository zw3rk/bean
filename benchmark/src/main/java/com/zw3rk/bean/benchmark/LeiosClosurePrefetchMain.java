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
package com.zw3rk.bean.benchmark;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetchServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosEbFollower;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.leios.LeiosClosurePrefetchPool;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

/**
 * WS85 — <b>serial vs. bounded-parallel EB closure fetch</b>, measured on a local loopback relay.
 *
 * <p>WS72 measured the production targeted closure fetch at 2.5-13 s per EB on a real from-genesis
 * follow of the public Leios testnet, dialled <b>serially</b> at the certifying RB — collapsing
 * throughput from ~100 blocks/s to 4-35 slots/s. This driver reproduces the SHAPE of that
 * bottleneck on a loopback fake relay with a controlled, injected per-fetch delay (so the run
 * completes in seconds, not hours, while still proving the effect): first the pre-WS85 behaviour (N
 * closures, fetched one at a time, each a fresh connection — exactly {@link
 * LeiosEbFollower#fetchClosure(String, int, long, DemoPoint, LeiosRelayStore)}, the call the fold's
 * {@code obtainClosure} makes at the certifying RB), then the WS85 behaviour ({@link
 * LeiosClosurePrefetchPool} schedules all N the instant they are "announced", bounded concurrency).
 *
 * <p><b>What this does and does not prove.</b> It proves the mechanism: N independent, serial,
 * fixed-latency dials take ~N × delay; the same N dials under a bound of P take ~⌈N/P⌉ × delay. It
 * does NOT reproduce the live network's actual 2.5-13 s distribution (no live system is contacted —
 * see the WS85 brief) or the full fold pipeline's interleaving of plain-RB apply time against the
 * announce→certify gap; that head start is a real, additional advantage WS85 gets in production
 * (the gap is spent BEFORE the certifying RB even arrives) that this harness does not need to show
 * the core parallel-vs-serial effect.
 *
 * <p>Run: {@code nix develop -c gradle :benchmark:leiosClosurePrefetchProfile} (defaults below), or
 * with {@code -PleiosPrefetchArgs="--n=20 --delay-ms=300 --parallelism=4 --per-peer=4"}.
 */
public final class LeiosClosurePrefetchMain {

  private static final long MAGIC = 164;

  public static void main(String[] args) throws Exception {
    int n = intArg(args, "--n", 12);
    long delayMillis = longArg(args, "--delay-ms", 500);
    int parallelism = intArg(args, "--parallelism", 4);
    int perPeer = intArg(args, "--per-peer", 4);

    System.out.println(
        "n="
            + n
            + " delayMs="
            + delayMillis
            + " defaultParallelism="
            + parallelism
            + " defaultPerPeer="
            + perPeer);

    // Scenario 1: BEFORE — the pre-WS85 behaviour, one closure at a time.
    long baselineMs;
    int baselineDials;
    try (Upstream upstream = new Upstream(delayMillis)) {
      List<DemoPoint> points = buildPoints(upstream, n);
      baselineMs = runSerialBaseline(upstream, points);
      baselineDials = upstream.accepted();
    }
    System.out.printf(
        "before (serial, pre-WS85)         total=%6d ms  (%.0f ms/EB)  dials=%d%n",
        baselineMs, baselineMs / (double) n, baselineDials);

    // Scenario 2: AFTER, shipped defaults, WORST case — all N EBs announced in one burst (zero
    // announce->certify gap, the least favourable case for a prefetcher) and the bound (default 4)
    // is smaller than N=12, so most EBs fall back to the ordinary synchronous fetch.
    //
    // WS97 instrumentation (`dials`): this is also the exact shape of the WS93 finding — the
    // certifying fetch re-dials an EB whose prefetch is still in flight ("both attempt #1 and
    // attempt #2 SERVED for the same EB"). `dials` > n here is that duplication made visible as a
    // number: every EB whose prefetch had not yet landed by the time the fallback loop below
    // checks it pays for TWO connections (the background prefetch's own, plus the fallback's),
    // not one.
    long boundedBurstMs;
    int boundedBurstDials;
    try (Upstream upstream = new Upstream(delayMillis)) {
      List<DemoPoint> points = buildPoints(upstream, n);
      boundedBurstMs = runBoundedParallelWithFallback(upstream, points, parallelism, perPeer);
      boundedBurstDials = upstream.accepted();
    }
    System.out.printf(
        "after  (bounded, default=%d, burst)  total=%6d ms  (%.0f ms/EB)  speedup=%.2fx "
            + " dials=%d%n",
        parallelism,
        boundedBurstMs,
        boundedBurstMs / (double) n,
        baselineMs / (double) Math.max(1, boundedBurstMs),
        boundedBurstDials);

    // Scenario 3: AFTER, bound sized to the batch — demonstrates the mechanism cleanly (N
    // independent dials, bounded only by a parallelism that is not the limiting factor here).
    long fullyParallelMs;
    int fullyParallelDials;
    try (Upstream upstream = new Upstream(delayMillis)) {
      List<DemoPoint> points = buildPoints(upstream, n);
      fullyParallelMs = runBoundedParallelWaitOnly(upstream, points, n, n);
      fullyParallelDials = upstream.accepted();
    }
    System.out.printf(
        "after  (bounded, sized to n=%d)      total=%6d ms  (%.0f ms/EB)  speedup=%.2fx "
            + " dials=%d%n",
        n,
        fullyParallelMs,
        fullyParallelMs / (double) n,
        baselineMs / (double) Math.max(1, fullyParallelMs),
        fullyParallelDials);

    // Scenario 4: WS97 — burst, exactly like scenario 2, but the certifying ("fallback") ask JOINS
    // an in-flight prefetch instead of re-dialling it. Same n/delay/parallelism/perPeer as scenario
    // 2, so the `dials` column is the direct before/after comparison for the WS93 duplicate-dial
    // finding.
    long joinedBurstMs;
    int joinedBurstDials;
    try (Upstream upstream = new Upstream(delayMillis)) {
      List<DemoPoint> points = buildPoints(upstream, n);
      joinedBurstMs = runBoundedParallelJoiningInFlight(upstream, points, parallelism, perPeer);
      joinedBurstDials = upstream.accepted();
    }
    System.out.printf(
        "after  (bounded, default=%d, burst, WS97 join) total=%6d ms  (%.0f ms/EB)  speedup=%.2fx"
            + "  dials=%d%n",
        parallelism,
        joinedBurstMs,
        joinedBurstMs / (double) n,
        baselineMs / (double) Math.max(1, joinedBurstMs),
        joinedBurstDials);
  }

  /** The pre-WS85 behaviour: one closure at a time, each its own connection. */
  private static long runSerialBaseline(Upstream upstream, List<DemoPoint> points) {
    LeiosRelayStore client = new LeiosRelayStore();
    long t0 = System.nanoTime();
    for (DemoPoint p : points) {
      boolean held =
          LeiosEbFollower.fetchClosure(upstream.host(), upstream.port(), MAGIC, p, client);
      if (!held) {
        throw new IllegalStateException("baseline fetch did not land for " + p);
      }
    }
    return (System.nanoTime() - t0) / 1_000_000L;
  }

  private static LeiosClosurePrefetchPool openPool(
      Upstream upstream, LeiosRelayStore client, int parallelism, int perPeer) {
    LeiosClosurePrefetchPool.Dial dial =
        (slot, ebHash) ->
            LeiosEbFollower.fetchClosure(
                upstream.host(), upstream.port(), MAGIC, new DemoPoint(slot, ebHash), client);
    EbFoldingBlockSink.ClosureResolver held = client::txsFor;
    // The bounded-concurrency constructor is a package-private test seam (mirrors
    // LeiosSharedClosureBudget); from here, outside the package, the public 3-arg constructor
    // reads the SAME bounds via the documented system properties.
    System.setProperty(
        LeiosClosurePrefetchPool.PARALLELISM_PROPERTY, Integer.toString(parallelism));
    System.setProperty(LeiosClosurePrefetchPool.PER_PEER_PROPERTY, Integer.toString(perPeer));
    return new LeiosClosurePrefetchPool(dial, held, upstream.host() + ":" + upstream.port());
  }

  /**
   * WS85, WORST case: every EB "announced" in one burst (zero announce→certify gap — no head start
   * at all) under a bound smaller than N. A spent global bound SKIPS, by design (see the class doc)
   * — it never queues — so a straggler that never got a prefetch slot must still be obtained
   * somehow: exactly what {@code obtainClosure} does in production at the certifying RB, a direct
   * synchronous fetch on this thread.
   */
  private static long runBoundedParallelWithFallback(
      Upstream upstream, List<DemoPoint> points, int parallelism, int perPeer) {
    LeiosRelayStore client = new LeiosRelayStore();
    try (LeiosClosurePrefetchPool pool = openPool(upstream, client, parallelism, perPeer)) {
      long t0 = System.nanoTime();
      for (DemoPoint p : points) {
        pool.schedule(p.slot(), p.ebHash());
      }
      for (DemoPoint p : points) {
        if (client.txsFor(p.slot(), p.ebHash()).isEmpty()) {
          boolean held =
              LeiosEbFollower.fetchClosure(upstream.host(), upstream.port(), MAGIC, p, client);
          if (!held) {
            throw new IllegalStateException("fallback fetch did not land for " + p);
          }
        }
      }
      long totalMs = (System.nanoTime() - t0) / 1_000_000L;
      System.out.println("  " + pool.statusLine());
      return totalMs;
    }
  }

  /**
   * WS97 — exactly {@link #runBoundedParallelWithFallback} (same burst, same bound), except the
   * certifying ("fallback") ask JOINS an in-flight prefetch — {@link
   * LeiosClosurePrefetchPool#joinInFlight} — instead of dialling a second connection for it. This
   * is the production fix: a round that finds a live prefetch does not dial at all; it just polls
   * the store (mirroring {@code EbFoldingBlockSink#awaitClosure}, which already runs after every
   * fetch round) until the prefetch's own dial lands it.
   */
  private static long runBoundedParallelJoiningInFlight(
      Upstream upstream, List<DemoPoint> points, int parallelism, int perPeer) {
    LeiosRelayStore client = new LeiosRelayStore();
    try (LeiosClosurePrefetchPool pool = openPool(upstream, client, parallelism, perPeer)) {
      long t0 = System.nanoTime();
      for (DemoPoint p : points) {
        pool.schedule(p.slot(), p.ebHash());
      }
      for (DemoPoint p : points) {
        if (client.txsFor(p.slot(), p.ebHash()).isEmpty()) {
          boolean held;
          if (pool.joinInFlight(p.ebHash())) {
            // Joined: no dial here — poll the store (bounded) like obtainClosure's awaitClosure.
            held = awaitHeld(client, p, 15_000);
          } else {
            held = LeiosEbFollower.fetchClosure(upstream.host(), upstream.port(), MAGIC, p, client);
          }
          if (!held) {
            throw new IllegalStateException("joined/fallback fetch did not land for " + p);
          }
        }
      }
      long totalMs = (System.nanoTime() - t0) / 1_000_000L;
      System.out.println("  " + pool.statusLine());
      return totalMs;
    }
  }

  private static boolean awaitHeld(LeiosRelayStore client, DemoPoint p, long timeoutMillis) {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (System.nanoTime() < deadline) {
      if (!client.txsFor(p.slot(), p.ebHash()).isEmpty()) {
        return true;
      }
      sleepQuiet(20);
    }
    return !client.txsFor(p.slot(), p.ebHash()).isEmpty();
  }

  private static void sleepQuiet(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * WS85, the mechanism alone: a bound that is not the limiting factor (parallelism/perPeer ≥ N),
   * so every EB gets a prefetch slot — waits for the pool itself to land all N, with no fallback
   * dial. Shows the speedup bounded concurrency alone gives, independent of the burst-vs-bound
   * interaction {@link #runBoundedParallelWithFallback} measures.
   */
  private static long runBoundedParallelWaitOnly(
      Upstream upstream, List<DemoPoint> points, int parallelism, int perPeer)
      throws InterruptedException {
    LeiosRelayStore client = new LeiosRelayStore();
    try (LeiosClosurePrefetchPool pool = openPool(upstream, client, parallelism, perPeer)) {
      long t0 = System.nanoTime();
      for (DemoPoint p : points) {
        pool.schedule(p.slot(), p.ebHash());
      }
      long deadlineNanos = t0 + java.util.concurrent.TimeUnit.MINUTES.toNanos(2);
      for (DemoPoint p : points) {
        while (client.txsFor(p.slot(), p.ebHash()).isEmpty()) {
          if (System.nanoTime() > deadlineNanos) {
            throw new IllegalStateException("timed out waiting for the prefetch of " + p);
          }
          Thread.sleep(5);
        }
      }
      long totalMs = (System.nanoTime() - t0) / 1_000_000L;
      System.out.println("  " + pool.statusLine());
      return totalMs;
    }
  }

  private static List<DemoPoint> buildPoints(Upstream upstream, int n) {
    List<DemoPoint> points = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      byte[] tx0 = new byte[] {(byte) i, (byte) 0xA0};
      byte[] tx1 = new byte[] {(byte) i, (byte) 0xA1};
      List<byte[]> txs = List.of(tx0, tx1);
      DemoLeiosFetch.Block eb =
          new DemoLeiosFetch.Block(
              txs.stream()
                  .map(b -> new DemoLeiosFetch.TxRef(Blake2b.hash256(b), b.length))
                  .toList());
      DemoPoint point = new DemoPoint(1000L + i, eb.computeEbHash());
      upstream.seed(point, eb, txs);
      points.add(point);
    }
    return points;
  }

  private static int intArg(String[] args, String name, int fallback) {
    String v = stringArg(args, name);
    return v == null ? fallback : Integer.parseInt(v);
  }

  private static long longArg(String[] args, String name, long fallback) {
    String v = stringArg(args, name);
    return v == null ? fallback : Long.parseLong(v);
  }

  private static String stringArg(String[] args, String name) {
    String prefix = name + "=";
    for (String a : args) {
      if (a.startsWith(prefix)) {
        return a.substring(prefix.length());
      }
    }
    return null;
  }

  /**
   * A loopback LeiosFetch relay seeded with a fixed set of (point → EB, txs), each {@code block()}
   * request delayed by a configurable amount — standing in for WS72's measured 2.5-13 s real dial
   * cost without this driver taking minutes to run.
   */
  private static final class Upstream implements AutoCloseable {
    private final ServerSocket listener;
    private final LeiosRelayStore backing = new LeiosRelayStore();
    private final long delayMillis;
    private volatile boolean running = true;
    // WS97 instrumentation: every accepted connection is one real dial. WS93 measured both a
    // prefetch's own dial AND the certifying fetch's redundant re-dial being SERVED for the same
    // EB ("both attempt #1 and attempt #2 SERVED"); this counter makes that duplication visible as
    // a number (connections > n) instead of only as a log line to grep for.
    private final java.util.concurrent.atomic.AtomicInteger accepted =
        new java.util.concurrent.atomic.AtomicInteger();

    Upstream(long delayMillis) throws IOException {
      this.delayMillis = delayMillis;
      this.listener = new ServerSocket(0, 64, InetAddress.getLoopbackAddress());
      Thread.ofPlatform()
          .name("leios-prefetch-bench-upstream")
          .start(
              () -> {
                while (running) {
                  try {
                    Socket s = listener.accept();
                    accepted.incrementAndGet();
                    Thread.ofVirtual().start(() -> serveOne(s));
                  } catch (IOException closed) {
                    return;
                  }
                }
              });
    }

    /** Total connections this upstream has accepted — one per real dial. */
    int accepted() {
      return accepted.get();
    }

    void seed(DemoPoint point, DemoLeiosFetch.Block eb, List<byte[]> txs) {
      backing.putEb(point, eb);
      backing.putTxs(point, txs);
    }

    String host() {
      return listener.getInetAddress().getHostAddress();
    }

    int port() {
      return listener.getLocalPort();
    }

    private DemoLeiosFetchServer.Store delayed() {
      return new DemoLeiosFetchServer.Store() {
        @Override
        public java.util.Optional<DemoLeiosFetch.Block> block(DemoPoint point) {
          sleep(delayMillis); // the dominant cost WS72 measured, injected here deliberately
          return backing.block(point);
        }

        @Override
        public List<byte[]> txs(DemoPoint point, List<DemoLeiosFetch.ChunkBitmap> bitmaps) {
          return backing.txs(point, bitmaps);
        }
      };
    }

    private void serveOne(Socket s) {
      try {
        Mux mux = new Mux(new StreamBearer(s.getInputStream(), s.getOutputStream()));
        mux.start();
        HandshakeServer.respond(mux.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC);
        new DemoLeiosFetchServer(mux.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID), delayed())
            .serve(() -> running);
      } catch (RuntimeException | IOException ended) {
        // connection over — the accept loop keeps serving the next one
      }
    }

    private static void sleep(long millis) {
      try {
        Thread.sleep(millis);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
    }

    @Override
    public void close() throws IOException {
      running = false;
      listener.close();
    }
  }
}
