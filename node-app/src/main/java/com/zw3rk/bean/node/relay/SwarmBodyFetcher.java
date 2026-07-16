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
package com.zw3rk.bean.node.relay;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.blockfetch.FetchedBlockVerifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The intra-swarm <b>on-demand</b> body fetcher (#58 W8.3): wired as a {@link
 * WindowedChainReader.BodyFetcher} so a swarm machine — which header-only-follows its peers and
 * holds only the header for most blocks — pulls a block body via BlockFetch from a peer machine
 * <b>only when a consumer actually requests it</b> (a downstream public peer, or another machine
 * pulling transitively). The window caches the result, so a body crosses the expensive 6PN swarm
 * link <b>once, only on real demand</b> — never the eager full-block flood.
 *
 * <p>The per-peer transport is a pluggable {@link PeerBodyFetch}; in production a {@link
 * SwarmConnectionPool} that reuses pre-authenticated muxes (see #146). A single body request is
 * fanned out to <b>every current peer in parallel</b> (virtual threads) under a <b>sub-second
 * deadline</b>: the first peer to answer wins, and a slow/unreachable peer can no longer serialise
 * the pull (the old serial, fresh-TCP-per-peer, 5 s-connect loop). If none answer within the
 * deadline the fetch fails soft (empty) and the consumer's next on-demand pull retries — mirroring
 * ouroboros-network's forked BlockFetch decision thread ({@code BlockFetch/Decision.hs:251}). The
 * fetch still resolves transitively toward the ingress (a peer holding only the header pulls the
 * body on demand itself, caching at each hop).
 */
final class SwarmBodyFetcher implements WindowedChainReader.BodyFetcher, AutoCloseable {

  /**
   * Overall sub-second deadline for one body pull across all peers (#146). A peer past this is
   * abandoned — its straggler thread is interrupted and the pull fails soft to a later on-demand
   * retry. Kept comfortably above {@link SwarmConnectionPool}'s sub-second connect so a merely-slow
   * (not dead) peer still lands.
   */
  private static final long FETCH_DEADLINE_MILLIS = 900L;

  /**
   * Grace the straggler reaper (#101 R-FANOUT) waits <b>past</b> the fetch deadline before
   * interrupting a still-blocked branch. The reaper is a safety net for branches still stuck AFTER
   * the pull has returned — not a hard deadline racing the poll. Firing it a short grace later lets
   * the pull cleanly fail soft first (so a branch interrupted at the boundary can never inject a
   * late body into an already-decided pull), and still bounds a genuinely dead peer's lingering to
   * a negligible extra interval.
   */
  private static final long STRAGGLER_REAP_GRACE_MILLIS = 100L;

  /**
   * #101 intra-fleet churn: after a body pull returns EMPTY (no current peer holds it), remember
   * the point as unavailable for this window and short-circuit repeat pulls for it — so a body no
   * peer holds (a stale window whose producer is wedged, the #184b refetch-storm class) is fanned
   * out at most ~once per window instead of on every consumer request/retry. Without this, a
   * re-requested unavailable body re-dials every sibling per attempt, a self-sustaining 6PN dial
   * storm that saturates the accept path and starves EXTERNAL serving (defect note {@code
   * lode/reports/2026-07-15-unified-relay-intra-fleet-churn.md}). The BASE TTL is short so a body
   * that becomes available (the window catches up) is re-probed within a slot or two.
   */
  private static final long DEFAULT_NEGATIVE_CACHE_TTL_MILLIS = 1_000L;

  /**
   * Escalation cap. A fixed short TTL still storms when the stale range is WIDE (a wedged producer:
   * every distinct missing body re-probed once per base TTL sums to a high aggregate dial rate). So
   * the TTL DOUBLES from the base per CONSECUTIVE miss, up to this cap — a persistently-unavailable
   * body backs off to a ~30 s re-probe within a handful of misses, collapsing the aggregate rate,
   * while a transient miss (available on the next probe) is still served within a second or two. A
   * pull that finds the body resets the escalation.
   */
  private static final long MAX_NEGATIVE_CACHE_TTL_MILLIS = 30_000L;

  /** Hard cap on the negative cache so a wide unavailable range cannot grow it unbounded. */
  private static final int NEGATIVE_CACHE_MAX_ENTRIES = 8_192;

  /**
   * Fetch one block body from ONE peer host — a single per-peer transport attempt. The production
   * impl ({@link SwarmConnectionPool}) reuses a pooled, pre-authenticated mux; a test may inject a
   * fake. Returns empty (never throws) when that peer is down / lacks the body / times out.
   */
  @FunctionalInterface
  interface PeerBodyFetch {
    Optional<byte[]> fetch(String host, Point point);
  }

  private final Supplier<List<String>> peerHosts; // current peer hosts (6PN IPv6), from discovery
  private final PeerBodyFetch peerFetch;
  private final long baseNegativeCacheTtlNanos;
  private final long maxNegativeCacheTtlNanos;
  private final LongSupplier nanoClock;
  private final long
      fetchDeadlineNanos; // overall per-pull deadline; also the straggler-interrupt bound
  // #101 negative cache: point -> (nanoClock expiry, consecutive-miss count). A pull that finds the
  // body clears the entry; one that finds none sets/refreshes it with an ESCALATING TTL.
  private final ConcurrentHashMap<Point, Miss> unavailable = new ConcurrentHashMap<>();

  /**
   * A negatively-cached point: re-probeable once {@code nanoClock >= expiryNanos}; {@code misses}
   * drives the escalating back-off so a persistently-unavailable point is re-probed ever more
   * rarely.
   */
  private record Miss(long expiryNanos, int misses) {}

  /** Production wiring: pooled, pre-authenticated per-peer muxes over the peer's fan-out port. */
  SwarmBodyFetcher(Supplier<List<String>> peerHosts, int peerPort, long networkMagic) {
    this(peerHosts, new SwarmConnectionPool(peerPort, networkMagic));
  }

  /** Test/injection seam: drive the fan-out over a supplied per-peer transport. */
  SwarmBodyFetcher(Supplier<List<String>> peerHosts, PeerBodyFetch peerFetch) {
    this(
        peerHosts,
        peerFetch,
        DEFAULT_NEGATIVE_CACHE_TTL_MILLIS,
        MAX_NEGATIVE_CACHE_TTL_MILLIS,
        System::nanoTime);
  }

  /** Test seam: also inject the base + max negative-cache TTL and a nano clock for determinism. */
  SwarmBodyFetcher(
      Supplier<List<String>> peerHosts,
      PeerBodyFetch peerFetch,
      long baseNegativeCacheTtlMillis,
      long maxNegativeCacheTtlMillis,
      LongSupplier nanoClock) {
    this(
        peerHosts,
        peerFetch,
        baseNegativeCacheTtlMillis,
        maxNegativeCacheTtlMillis,
        nanoClock,
        FETCH_DEADLINE_MILLIS);
  }

  /**
   * Test seam: also inject the per-pull fetch deadline (drives the deferred straggler interrupt).
   */
  SwarmBodyFetcher(
      Supplier<List<String>> peerHosts,
      PeerBodyFetch peerFetch,
      long baseNegativeCacheTtlMillis,
      long maxNegativeCacheTtlMillis,
      LongSupplier nanoClock,
      long fetchDeadlineMillis) {
    this.peerHosts = peerHosts;
    this.peerFetch = peerFetch;
    this.baseNegativeCacheTtlNanos = baseNegativeCacheTtlMillis * 1_000_000L;
    this.maxNegativeCacheTtlNanos = maxNegativeCacheTtlMillis * 1_000_000L;
    this.nanoClock = nanoClock;
    this.fetchDeadlineNanos = fetchDeadlineMillis * 1_000_000L;
  }

  @Override
  public Optional<byte[]> fetch(Point point) {
    long now = nanoClock.getAsLong();
    Miss cached = unavailable.get(point);
    if (cached != null && now < cached.expiryNanos) {
      // #101 intra-fleet churn: this body was unavailable across the fleet very recently — do NOT
      // re-fan-out (which re-dials every sibling). Short-circuit until the (escalating) TTL
      // elapses;
      // a later pull re-probes, so a body that becomes available (the window catches up) is not
      // lost, only deferred. This collapses the self-sustaining :3001 dial storm.
      return Optional.empty();
    }
    Optional<byte[]> body = fanOut(point);
    if (body.isEmpty()) {
      // Carry the prior consecutive-miss count forward so the back-off keeps escalating.
      rememberUnavailable(point, now, cached == null ? 0 : cached.misses);
    } else {
      unavailable.remove(point); // available again — clear the negative entry + its escalation
    }
    return body;
  }

  /**
   * Record {@code point} unavailable with an ESCALATING TTL (base doubled per consecutive miss up
   * to the cap), bounding the cache.
   */
  private void rememberUnavailable(Point point, long now, int priorMisses) {
    if (unavailable.size() >= NEGATIVE_CACHE_MAX_ENTRIES) {
      // Opportunistically drop expired entries before growing past the cap; if the cap is still
      // full of LIVE entries, skip caching this one rather than growing unbounded.
      unavailable.values().removeIf(m -> now >= m.expiryNanos());
      if (unavailable.size() >= NEGATIVE_CACHE_MAX_ENTRIES) {
        return;
      }
    }
    int misses = priorMisses + 1;
    unavailable.put(point, new Miss(now + negativeTtlNanos(misses), misses));
  }

  /** Base TTL doubled per consecutive miss, capped — a persistently-unavailable point backs off. */
  private long negativeTtlNanos(int misses) {
    long ttl = baseNegativeCacheTtlNanos;
    for (int i = 1; i < misses && ttl < maxNegativeCacheTtlNanos; i++) {
      ttl *= 2; // overflow-safe: the loop stops once ttl reaches the (small) cap
    }
    return Math.min(ttl, maxNegativeCacheTtlNanos);
  }

  /** The parallel per-peer fan-out (#146): first peer to answer within the deadline wins. */
  private Optional<byte[]> fanOut(Point point) {
    List<String> hosts = peerHosts.get();
    if (hosts.isEmpty()) {
      return Optional.empty();
    }
    // Parallel fan-out (#146): ask EVERY current peer for the body concurrently on a virtual thread
    // and take the FIRST that answers, within FETCH_DEADLINE_MILLIS — so a slow/unreachable peer
    // never serialises the pull. Each branch reports its result (present or empty) to the queue.
    BlockingQueue<Optional<byte[]>> results = new LinkedBlockingQueue<>();
    List<Thread> branches = new ArrayList<>(hosts.size());
    for (String host : hosts) {
      branches.add(
          Thread.ofVirtual()
              .name("swarm-body-fetch-" + host)
              .start(
                  () -> {
                    Optional<byte[]> body;
                    try {
                      body = peerFetch.fetch(host, point);
                    } catch (RuntimeException failSoft) {
                      body = Optional.empty();
                    }
                    results.add(body);
                  }));
    }
    long deadlineNanos = System.nanoTime() + fetchDeadlineNanos;
    // Defer the straggler interrupt to the DEADLINE, not to "winner-found" (#101 R-FANOUT). A warm
    // peer wins in ~1 ms while cold siblings are still mid-handshake; interrupting them the instant
    // the winner answers tears down their half-open connections so they NEVER complete a handshake
    // and never pool a mux — the next fetch re-dials, is cut off again, forever (a
    // serving-throughput
    // -proportional `terminated LOCAL` dial storm that defeats the #146 pool). Instead a reaper
    // lets
    // every branch run until the deadline: a cold sibling finishes its handshake and pools its mux
    // (so future fetches reuse it — no re-dial), while a genuinely dead peer still blocked at the
    // deadline is interrupted so it cannot linger unbounded (its interruptible socket read unwinds
    // and the pool invalidates that connection).
    startStragglerReaper(branches, deadlineNanos);
    try {
      for (int answered = 0; answered < hosts.size(); answered++) {
        long waitNanos = deadlineNanos - System.nanoTime();
        if (waitNanos <= 0) {
          break; // sub-second deadline hit — fail soft (a later on-demand pull retries)
        }
        Optional<byte[]> body = results.poll(waitNanos, TimeUnit.NANOSECONDS);
        if (body == null) {
          break; // deadline elapsed with no further answers
        }
        if (body.isPresent()) {
          return body; // winner — losing branches keep running (the reaper bounds them)
        }
      }
      return Optional.empty();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return Optional.empty();
    }
  }

  /**
   * Interrupt any still-running fan-out branch at the deadline (#101 R-FANOUT). Runs on its own
   * virtual thread so branches keep making progress (completing a handshake, pooling a mux) after
   * the winner has already been returned; only a branch still blocked at the deadline is torn down.
   * A branch that finishes before the deadline is already gone, so its interrupt is a harmless
   * no-op.
   */
  private void startStragglerReaper(List<Thread> branches, long deadlineNanos) {
    Thread.ofVirtual()
        .name("swarm-body-fetch-reaper")
        .start(
            () -> {
              long reapAtNanos = deadlineNanos + STRAGGLER_REAP_GRACE_MILLIS * 1_000_000L;
              long remainingNanos = reapAtNanos - System.nanoTime();
              if (remainingNanos > 0) {
                try {
                  TimeUnit.NANOSECONDS.sleep(remainingNanos);
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                  return; // reaper itself cancelled (close()) — leave branches to their own bounds
                }
              }
              for (Thread branch : branches) {
                branch.interrupt();
              }
            });
  }

  @Override
  public void close() {
    if (peerFetch instanceof AutoCloseable closeable) {
      try {
        closeable.close();
      } catch (Exception ignored) {
        // best-effort shutdown of the pooled connections
      }
    }
  }

  /**
   * RELAY-14: evict a departed sibling's pooled body-fetch connection. Wired from {@link
   * RelaySwarm#reconcileOnce}'s departure path (the {@code onPeerDepart} hook) so a sibling that
   * leaves discovery no longer lingers in the pool until process close. A no-op for an injected
   * (test) transport that is not the production {@link SwarmConnectionPool}.
   */
  void forgetHost(String host) {
    if (peerFetch instanceof SwarmConnectionPool pool) {
      pool.forget(host);
    }
  }

  /**
   * Validate a single-block BlockFetch reply against the requested {@code point} and unwrap the
   * tag-24 wrapper so the window stores verbatim block bytes. Empty if the reply is not exactly the
   * requested block. Package-private so both the production dial and {@link SwarmConnectionPool}
   * share the identical verification.
   */
  static Optional<byte[]> verifiedBody(List<byte[]> blocks, Point point) {
    if (blocks.size() != 1) {
      return Optional.empty();
    }
    BlockView view = BlockView.decode(blocks.get(0));
    if (!Arrays.equals(view.headerHash(), point.hash()) || view.header().slot() != point.slotNo()) {
      return Optional.empty();
    }
    return Optional.of(
        FetchedBlockVerifier.verify(blocks.get(0), view.header(), point).bareBlock());
  }
}
