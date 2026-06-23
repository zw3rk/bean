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
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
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

  /** #129: at most this many relays resolved concurrently (caps simultaneous native-DNS pins). */
  private static final int DEFAULT_MAX_CONCURRENCY = 8;

  /** #129: a whole resolution round returns within this budget, however many relays are dead. */
  private static final long DEFAULT_OVERALL_BUDGET_MILLIS = 8_000;

  /**
   * A shared virtual-thread pool for the resolutions. Never closed (process-lifetime): an abandoned
   * lookup that outlived its deadline finishes in the background (its native getAllByName is
   * uninterruptible) and is discarded — closing the pool would block on those stragglers.
   */
  private static final ExecutorService RESOLVE_POOL = Executors.newVirtualThreadPerTaskExecutor();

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
    List<RelayAccessPoint> sampled =
        kind == LedgerPeersKind.BIG
            ? LedgerPeers.selectBig(rng, pools, count)
            : LedgerPeers.selectAll(rng, pools, count);
    return resolveAll(sampled, resolver, DEFAULT_OVERALL_BUDGET_MILLIS, DEFAULT_MAX_CONCURRENCY);
  }

  /**
   * #129: resolve {@code relays} to a deduplicated address set <b>concurrently</b>, capped at
   * {@code maxConcurrency} simultaneous lookups and an {@code overallBudgetMillis} deadline for the
   * whole round. The old serial loop blocked up to N×(per-relay 5s timeout) — ~200s for a 40-relay
   * round full of dead DNS — and the uninterruptible orphaned native lookups pinned ForkJoinPool
   * carriers. Running them in parallel caps wall-time at ~one timeout; the concurrency bound stops a
   * round from spawning N native lookups at once; the deadline guarantees the governor's reconcile
   * never stalls past the budget (relays still resolving at the deadline simply contribute nothing
   * this round). Order-preserving over {@code relays} for the addresses that beat the deadline.
   */
  static Set<PeerAddress> resolveAll(
      List<RelayAccessPoint> relays,
      DnsResolver resolver,
      long overallBudgetMillis,
      int maxConcurrency) {
    if (relays.isEmpty()) {
      return Set.of();
    }
    Semaphore gate = new Semaphore(Math.max(1, maxConcurrency));
    long deadlineNanos = System.nanoTime() + overallBudgetMillis * 1_000_000L;
    List<Future<List<PeerAddress>>> futures = new ArrayList<>(relays.size());
    for (RelayAccessPoint relay : relays) {
      futures.add(
          RESOLVE_POOL.submit(
              () -> {
                gate.acquire(); // bound simultaneous native lookups
                try {
                  return resolver.resolve(relay);
                } finally {
                  gate.release();
                }
              }));
    }
    Set<PeerAddress> resolved = new LinkedHashSet<>();
    for (Future<List<PeerAddress>> future : futures) {
      long remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
      try {
        resolved.addAll(future.get(Math.max(0, remainingMs), TimeUnit.MILLISECONDS));
      } catch (TimeoutException | ExecutionException slowOrFailed) {
        future.cancel(true); // abandon it — it finishes on its own and is discarded
      } catch (InterruptedException interrupted) {
        future.cancel(true);
        Thread.currentThread().interrupt();
        break;
      }
    }
    return resolved;
  }
}
