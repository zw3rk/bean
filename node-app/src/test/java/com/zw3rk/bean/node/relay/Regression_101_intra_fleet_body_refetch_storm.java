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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (#101 intra-fleet churn): a swarm body pull for a body <b>no peer holds</b> must not be
 * re-fanned-out on every consumer request. Defect note
 * {@code lode/reports/2026-07-15-unified-relay-intra-fleet-churn.md}: on a stale window (its
 * producer wedged), external consumers keep requesting recent bodies the fleet no longer holds;
 * without a negative cache {@link SwarmBodyFetcher} re-dials EVERY sibling per request — a
 * self-sustaining 6PN dial storm (~3171 {@code :3001} terminations / 30 s live) that saturates the
 * accept path and starves external serving (the #184b refetch-storm class, inside the swarm).
 *
 * <p>The fix short-circuits a recently-unavailable point for a short TTL, so it is fanned out at
 * most ~once per window rather than per request/retry, while a body that later becomes available is
 * re-probed after the TTL.
 */
final class Regression_101_intra_fleet_body_refetch_storm {

  @Test
  @Timeout(15)
  void aBodyNoPeerHoldsIsNotRefannedOutWithinTheNegativeCacheWindow() {
    AtomicInteger perPeerCalls = new AtomicInteger();
    SwarmBodyFetcher.PeerBodyFetch noneHold =
        (host, point) -> {
          perPeerCalls.incrementAndGet();
          return Optional.empty(); // no peer holds it
        };
    long[] nowNanos = {0L};
    SwarmBodyFetcher fetcher =
        new SwarmBodyFetcher(
            () -> List.of("a", "b", "c"), noneHold, 1_000L, 30_000L, () -> nowNanos[0]);
    Point p = Point.at(1L, new byte[] {7});

    // The first pull fans out to all 3 peers (finds nothing) and negatively caches the point.
    assertTrue(fetcher.fetch(p).isEmpty());
    int afterFirst = perPeerCalls.get();
    assertEquals(3, afterFirst, "the first pull fans out to every peer");

    // Rapid repeats WITHIN the 1 s TTL must be short-circuited — NOT re-fanned-out (no storm).
    for (int i = 0; i < 50; i++) {
      assertTrue(fetcher.fetch(p).isEmpty());
    }
    assertEquals(
        afterFirst,
        perPeerCalls.get(),
        "a body no peer holds is not re-fanned-out within the negative-cache TTL (storm collapsed)");

    // After the TTL elapses, the point is re-probed (it may have become available meanwhile).
    nowNanos[0] = 2_000_000_000L; // 2 s > 1 s TTL
    assertTrue(fetcher.fetch(p).isEmpty());
    assertTrue(perPeerCalls.get() > afterFirst, "after the TTL the point is re-probed");

    fetcher.close();
  }

  @Test
  @Timeout(15)
  void aBodyThatBecomesAvailableIsServedNotPermanentlySuppressed() {
    boolean[] held = {false};
    byte[] body = {1, 2, 3};
    SwarmBodyFetcher.PeerBodyFetch maybe =
        (host, point) -> held[0] ? Optional.of(body) : Optional.empty();
    long[] nowNanos = {0L};
    SwarmBodyFetcher fetcher =
        new SwarmBodyFetcher(() -> List.of("a"), maybe, 1_000L, 30_000L, () -> nowNanos[0]);
    Point p = Point.at(1L, new byte[] {7});

    assertTrue(fetcher.fetch(p).isEmpty(), "unavailable at first — negatively cached");
    held[0] = true; // a peer now holds it
    assertTrue(fetcher.fetch(p).isEmpty(), "still short-circuited within the TTL (acceptable)");

    // After the TTL it is re-probed and served; the success clears the negative entry so the next
    // pull is served immediately (never permanently suppressed).
    nowNanos[0] = 2_000_000_000L;
    assertArrayEquals(body, fetcher.fetch(p).orElseThrow(), "served after the TTL when available");
    assertArrayEquals(body, fetcher.fetch(p).orElseThrow(), "served again — no lingering suppression");

    fetcher.close();
  }

  @Test
  @Timeout(15)
  void theNegativeCacheTtlEscalatesForAPersistentlyUnavailableBody() {
    // A fixed short TTL still storms on a WIDE stale range (every distinct missing body re-probed
    // once per base TTL). The TTL must ESCALATE per consecutive miss so a persistently-unavailable
    // body is re-probed ever more rarely — a re-probe interval that worked at the base TTL no longer
    // re-probes once the TTL has doubled.
    AtomicInteger fanOuts = new AtomicInteger();
    SwarmBodyFetcher.PeerBodyFetch noneHold =
        (host, point) -> {
          fanOuts.incrementAndGet();
          return Optional.empty();
        };
    long[] nowNanos = {0L};
    SwarmBodyFetcher fetcher =
        new SwarmBodyFetcher(() -> List.of("a"), noneHold, 1_000L, 8_000L, () -> nowNanos[0]);
    Point p = Point.at(1L, new byte[] {9});

    fetcher.fetch(p); // t=0: miss #1 → TTL 1s → expiry 1s
    assertEquals(1, fanOuts.get());

    nowNanos[0] = 1_000_000_000L; // +1s: past the base TTL → re-probe → miss #2 → TTL 2s → expiry 3s
    fetcher.fetch(p);
    assertEquals(2, fanOuts.get(), "re-probed after the base 1s TTL");

    nowNanos[0] = 2_000_000_000L; // +1s more: WITHIN the escalated 2s window (expiry 3s) → skip
    fetcher.fetch(p);
    assertEquals(2, fanOuts.get(), "a 1s gap no longer re-probes — the TTL escalated to 2s");

    nowNanos[0] = 3_000_000_000L; // past the 2s expiry → re-probe → miss #3 → TTL 4s
    fetcher.fetch(p);
    assertEquals(3, fanOuts.get(), "re-probed only after the escalated 2s TTL");

    fetcher.close();
  }
}
