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
package com.zw3rk.bean.network.protocols.peerselection;

import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.protocols.peerselection.LedgerPeers.LedgerPeersKind;
import com.zw3rk.bean.network.protocols.peerselection.LedgerPeers.PoolRelays;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.random.RandomGenerator;

/**
 * The ledger-peer discovery bridge: stake-weighted-sample {@link RelayAccessPoint}s from the
 * on-chain pool relays ({@link LedgerPeers}) and resolve each to connectable {@link PeerAddress}es
 * ({@link DnsResolver}), yielding the cold peers the governor's known set is seeded/grown with.
 * This is the seam the live node wires once the ledger-peer source (CertState pool relays) is
 * maintained live — until then the {@code pools} argument is empty and discovery returns nothing.
 */
public final class LedgerPeerDiscovery {

  private LedgerPeerDiscovery() {}

  /**
   * TP-2 (#104 follow-up): how many relays resolve concurrently — the size of the DEDICATED
   * resolver pool below, so it doubles as the concurrency bound (no separate semaphore). Tunable
   * via {@code -Dbean.dns.resolver.threads} (default 8).
   */
  static final int RESOLVER_THREADS =
      Math.max(1, Integer.getInteger("bean.dns.resolver.threads", 8));

  /**
   * TP-3: a TIGHT per-lookup wait — a relay that does not resolve this fast is uninteresting (we
   * oversample a large pool), so we drop it and move on. Tunable via {@code
   * -Dbean.dns.lookup.timeout.ms} (default 1000, down from the old 5000). The native {@code
   * getAllByName} is uninterruptible, so this WAIT abandons the result fast but the pool thread
   * still runs to the OS timeout (TP-4's non-blocking resolver removes that residue).
   */
  static final long PER_LOOKUP_TIMEOUT_MILLIS =
      Math.max(1L, Long.getLong("bean.dns.lookup.timeout.ms", 1_000L));

  /** TP-3: the whole resolution round returns within this overall cap (tight; was 8000). */
  static final long DEFAULT_OVERALL_BUDGET_MILLIS =
      Math.max(1L, Long.getLong("bean.dns.round.timeout.ms", 3_000L));

  /** Daemon PLATFORM threads named {@code dns-resolver-N} (daemon ⇒ never block JVM exit). */
  private static final ThreadFactory RESOLVER_THREAD_FACTORY =
      new ThreadFactory() {
        private final AtomicInteger seq = new AtomicInteger();

        @Override
        public Thread newThread(Runnable r) {
          Thread t = new Thread(r, "dns-resolver-" + seq.incrementAndGet());
          t.setDaemon(true);
          // WS78: a lookup's failure comes back through its Future; only a failure of the pool
          // machinery itself reaches this node-wide handler.
          t.setUncaughtExceptionHandler(NodeFatal.HANDLER);
          return t;
        }
      };

  /**
   * TP-2: the DEDICATED resolver pool — a fixed pool of {@link #RESOLVER_THREADS} PLATFORM threads,
   * NOT the shared virtual-thread carriers. A native, uninterruptible {@code getAllByName} pins its
   * carrier; running resolution on the common pool let dead relays starve the forge/network virtual
   * threads (the #104 carrier explosion). A dedicated platform pool makes that blocking physically
   * unable to touch the carriers. Never closed (process-lifetime): an abandoned lookup finishes on
   * its pool thread in the background and is discarded — closing the pool would block on those
   * stragglers (TP-4 eliminates the straggler entirely). Safe to share across co-resident
   * networks: holds no per-network state; sizing is process-wide by design.
   */
  static final ExecutorService RESOLVE_POOL =
      Executors.newFixedThreadPool(RESOLVER_THREADS, RESOLVER_THREAD_FACTORY);

  /**
   * Sample {@code count} ledger peers (of the given kind) from {@code pools} and resolve them to a
   * deduplicated set of connectable addresses. Unresolvable relays simply contribute nothing.
   */
  public static Set<PeerAddress> discover(
      RandomGenerator rng,
      List<PoolRelays> pools,
      int count,
      LedgerPeersKind kind,
      DnsResolver resolver) {
    return discover(rng, pools, count, kind, resolver, 0);
  }

  /**
   * As {@link #discover(RandomGenerator, List, int, LedgerPeersKind, DnsResolver)}, but with an
   * upstream-DIVERSITY floor (#110): after the stake-weighted sample+resolve, if fewer than {@code
   * minDistinct} distinct addresses resolved, top the set up from the <b>stake-independent</b>
   * distinct-relay enumeration ({@link LedgerPeers#distinctRelays}) until it reaches {@code
   * minDistinct} or the registered relays are exhausted.
   *
   * <p>Why: on a from-genesis Dijkstra net (magic-164) the σ fold can under-credit SPO
   * stake, so {@link LedgerPeers#selectAll}'s {@code sqrt(σ)} weighting draws {@code count} copies
   * of the one pool that carries the stake — the resolved set collapses to a single upstream and
   * the "multi-peer" follow has no corroborating peer to reveal the canonical tip. The floor
   * guarantees a diverse set regardless of the (possibly wrong) stake weighting.
   *
   * <p><b>Non-regression:</b> {@code minDistinct <= 0} short-circuits BEFORE touching {@code
   * distinctRelays} — the return value, RNG consumption and resolver calls are byte-identical to
   * the 5-arg form. The stake-weighted peers keep their sampled order (added first); the floor only
   * backfills the diversity minimum, never displacing the meritocratic sample. Fail-open: floor
   * relays that do not resolve contribute nothing.
   */
  public static Set<PeerAddress> discover(
      RandomGenerator rng,
      List<PoolRelays> pools,
      int count,
      LedgerPeersKind kind,
      DnsResolver resolver,
      int minDistinct) {
    List<RelayAccessPoint> sampled =
        kind == LedgerPeersKind.BIG
            ? LedgerPeers.selectBig(rng, pools, count)
            : LedgerPeers.selectAll(rng, pools, count);
    Set<PeerAddress> resolved =
        resolveAll(
            sampled,
            resolver,
            PER_LOOKUP_TIMEOUT_MILLIS,
            DEFAULT_OVERALL_BUDGET_MILLIS,
            RESOLVE_POOL);
    if (minDistinct <= 0 || resolved.size() >= minDistinct) {
      return resolved; // floor disabled or already met — identical to the plain sample
    }
    // Diversity floor: resolve a bounded slice of the distinct registered relays (a small multiple
    // of the shortfall, so we can absorb non-resolving relays) and union until we reach
    // minDistinct.
    List<RelayAccessPoint> distinct =
        LedgerPeers.distinctRelays(pools, Math.max(minDistinct * 4, minDistinct + 8));
    Set<PeerAddress> floorResolved =
        resolveAll(
            distinct,
            resolver,
            PER_LOOKUP_TIMEOUT_MILLIS,
            DEFAULT_OVERALL_BUDGET_MILLIS,
            RESOLVE_POOL);
    Set<PeerAddress> out = new LinkedHashSet<>(resolved); // stake-weighted picks kept first
    for (PeerAddress a : floorResolved) {
      if (out.size() >= minDistinct) {
        break;
      }
      out.add(a);
    }
    return out;
  }

  /**
   * TP-2/TP-3: resolve {@code relays} to a deduplicated address set on the dedicated
   * platform-thread {@code pool} (NOT the shared carriers), bounding each lookup by {@code
   * perLookupMillis} (tight — a slow relay is dropped) and the whole round by {@code
   * overallBudgetMillis}. The pool's fixed size is the concurrency bound (no semaphore). The native
   * {@code getAllByName} is uninterruptible, so a timed-out lookup is ABANDONED (its result
   * discarded) and its pool thread runs on to the OS timeout in the background. Order-preserving
   * over {@code relays} for the addresses that beat the deadline. {@code pool} is a parameter so
   * tests can inject a sized/observable executor.
   */
  static Set<PeerAddress> resolveAll(
      List<RelayAccessPoint> relays,
      DnsResolver resolver,
      long perLookupMillis,
      long overallBudgetMillis,
      ExecutorService pool) {
    if (relays.isEmpty()) {
      return Set.of();
    }
    long deadlineNanos = System.nanoTime() + overallBudgetMillis * 1_000_000L;
    List<Future<List<PeerAddress>>> futures = new ArrayList<>(relays.size());
    for (RelayAccessPoint relay : relays) {
      // No semaphore: the fixed pool already bounds concurrency to RESOLVER_THREADS. Each task runs
      // the blocking native resolve DIRECTLY on its dedicated platform thread — one thread per
      // lookup (TP-2 collapsed the old throwaway-virtual-thread layer in SystemDnsResolver).
      futures.add(pool.submit(() -> resolver.resolve(relay)));
    }
    Set<PeerAddress> resolved = new LinkedHashSet<>();
    for (Future<List<PeerAddress>> future : futures) {
      long roundRemainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
      long waitMs = Math.max(0, Math.min(perLookupMillis, roundRemainingMs));
      try {
        resolved.addAll(future.get(waitMs, TimeUnit.MILLISECONDS));
      } catch (TimeoutException | ExecutionException slowOrFailed) {
        future.cancel(true); // abandon it — it finishes on its own and is discarded
        if (slowOrFailed.getCause() instanceof Error fatal) {
          throw fatal; // WS78: an Error is not a failed lookup; the caller's thread halts the node
        }
      } catch (InterruptedException interrupted) {
        future.cancel(true);
        Thread.currentThread().interrupt();
        break;
      }
    }
    return resolved;
  }
}
