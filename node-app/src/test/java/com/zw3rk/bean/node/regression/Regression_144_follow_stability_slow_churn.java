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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.peerselection.Churn;
import com.zw3rk.bean.network.protocols.peerselection.ChurnCadence;
import com.zw3rk.bean.node.p2p.PeerHealth;
import com.zw3rk.bean.node.p2p.StickyPeers;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;
import org.junit.jupiter.api.Test;

/**
 * Regression for task #144 — <b>follow stability: slow, meritocratic peer churn.</b>
 *
 * <p><b>The bug (deployed).</b> The production multi-peer follow re-rolled a fixed {@code
 * churnFraction = 0.25} of its peer set on <em>every</em> reconcile (~60 s), driven by {@code
 * MultiPeerFollower.follow(..., reconcileMillis = 60_000)} calling the {@code StickyPeers} supplier
 * each cycle (and after every fast eviction). That thrashed ~5 of 20 peers per minute, so the peer
 * that would have delivered the <em>current</em> tip was perpetually just-evicted or not-yet-hot —
 * keeping bean's adopted tip stale and driving the {@code [multipeer]} STALL storm (233 events).
 * The faithful slow-churn cadence existed ({@code Churn.java}: deadline {@code 3300 s + U[0,600]})
 * but nothing drove it in prod.
 *
 * <p><b>The fix.</b> Gate the proactive churn behind {@link ChurnCadence} (the reference deadline
 * cadence), key retention on real tip-delivery, and seed the retained set from the peers actually
 * connected — so a peer the fast {@link PeerHealth} path evicts frees its slot immediately (DEAD
 * eviction latency unchanged) while healthy, tip-delivering peers are held for the whole ~55 min
 * interval instead of being rotated every minute.
 *
 * <p>This pins all four required properties so the fix cannot silently regress:
 *
 * <ol>
 *   <li>the base churn cadence matches the reference (slow + jittered);
 *   <li>within one interval, a live-delivering set is <b>retained</b> across many reconciles (not
 *       rotated) — this is the assertion the pre-fix per-reconcile churn FAILS;
 *   <li>on a churn tick, a peer that <b>stopped delivering</b> the tip is demoted (dropped) ahead
 *       of the still-delivering ones;
 *   <li>a genuinely-DEAD peer is still evicted fast, and the never-strand floor keeps ≥1 peer — the
 *       cadenced churn also fails safe on a tiny (leios ~1-upstream) set.
 * </ol>
 */
final class Regression_144_follow_stability_slow_churn {

  private static final int TARGET = 20;
  // A generous hot-window so a peer's "served" stamp in the fake-clock domain reads hot until we
  // deliberately stale it — isolating the tip-delivery keying from wall-clock-window arithmetic.
  private static final long HOT = 1_000_000L;

  /** A fresh sampler yielding a distinct batch of {@code n} peers on each poll (top-up blood). */
  private static Supplier<List<String>> freshBatches(int n) {
    AtomicInteger gen = new AtomicInteger();
    return () -> {
      int g = gen.incrementAndGet();
      return java.util.stream.IntStream.range(0, n).mapToObj(i -> "F" + g + "_" + i).toList();
    };
  }

  private static ToLongFunction<String> served(Map<String, Long> m) {
    return p -> m.getOrDefault(p, Long.MIN_VALUE);
  }

  private static Set<String> asSet(List<String> l) {
    return new HashSet<>(l);
  }

  // ---- property 1: the cadence is the slow reference interval ----------------------------------

  @Test
  void baseChurnCadenceMatchesTheReferenceDeadlineInterval() {
    ChurnCadence c = ChurnCadence.deadline(() -> 0L, new Random(1));
    assertEquals(
        3_300_000L, c.baseIntervalMillis(), "reference PeerSelection/Churn.hs deadline = 3300 s");
    assertEquals(
        600_000L, c.maxFuzzMillis(), "with U[0,600 s] jitter so peers don't churn in lockstep");
    // The per-tick drop is the reference 20 %-decrease-floored-at-1, keeping the rest.
    assertEquals(16, Churn.decreaseWithMin(1, 20), "20 → keep 16 (drop 4 = 20 %)");
    assertEquals(7, Churn.decreaseWithMin(1, 8), "8 → keep 7 (drop 1)");
  }

  // ---- property 2 (the RED→GREEN core): a live set is RETAINED across an interval ---------------

  @Test
  void aLiveDeliveringSetIsRetainedAcrossManyReconcilesWithinOneInterval() {
    AtomicLong clock = new AtomicLong(0);
    Map<String, Long> serveMap = new java.util.HashMap<>();
    Set<String> live = new LinkedHashSet<>();
    ChurnCadence cadence = ChurnCadence.deadline(clock::get, new Random(0));

    Supplier<List<String>> follow =
        StickyPeers.cadenced(
            freshBatches(TARGET),
            TARGET,
            cadence,
            () -> new LinkedHashSet<>(live),
            served(serveMap),
            HOT,
            clock::get);

    // Seed: nothing connected yet ⇒ propose a full fresh set; then all of them "connect".
    List<String> seed = follow.get();
    assertEquals(TARGET, seed.size(), "seeds a full follow set");
    live.addAll(seed);
    seed.forEach(p -> serveMap.put(p, clock.get())); // all delivering the tip
    Set<String> seededSet = asSet(seed);

    // Poll every 60 s for the whole ~55 min interval — the production reconcile cadence. The set of
    // connected peers must NOT rotate: the same peers keep delivering, so they are all retained.
    // (Pre-fix: the 0.25-per-reconcile churn rotated ~5 peers each of these polls — this FAILS.)
    long edge = cadence.nextChurnAtMillis();
    int reconciles = 0;
    for (long t = 60_000; t < edge; t += 60_000) {
      final long tick = t;
      clock.set(tick);
      live.forEach(p -> serveMap.put(p, tick)); // they keep delivering the current tip
      List<String> now = follow.get();
      live.clear();
      live.addAll(now);
      assertEquals(
          seededSet,
          asSet(now),
          "within one churn interval the live follow set is fully retained (reconcile #"
              + reconciles
              + ")");
      reconciles++;
    }
    assertTrue(
        reconciles >= 50, "exercised many reconciles inside one interval; was " + reconciles);
  }

  // ---- property 3: on a churn tick, a peer that STOPPED delivering is demoted -------------------

  @Test
  void onAChurnTickThePeersThatStoppedDeliveringAreDroppedFirst() {
    AtomicLong clock = new AtomicLong(0);
    Map<String, Long> serveMap = new java.util.HashMap<>();
    Set<String> live = new LinkedHashSet<>();
    ChurnCadence cadence = ChurnCadence.deadline(clock::get, new Random(0));

    Supplier<List<String>> follow =
        StickyPeers.cadenced(
            freshBatches(TARGET),
            TARGET,
            cadence,
            () -> new LinkedHashSet<>(live),
            served(serveMap),
            HOT,
            clock::get);

    List<String> seed = follow.get();
    Set<String> seedSet = asSet(seed);
    live.addAll(seed);

    // At the churn edge: 16 peers are STILL delivering (hot), the last 4 STOPPED long ago (cold).
    long edge = cadence.nextChurnAtMillis();
    clock.set(edge);
    List<String> stillDelivering = seed.subList(0, 16);
    List<String> stopped = new ArrayList<>(seed.subList(16, 20));
    stillDelivering.forEach(p -> serveMap.put(p, edge)); // served now ⇒ hot
    stopped.forEach(p -> serveMap.put(p, edge - 2 * HOT)); // served long ago ⇒ cold

    List<String> churned = follow.get();

    assertEquals(TARGET, churned.size(), "still at target after the churn (dropped ones refilled)");
    assertTrue(
        churned.containsAll(stillDelivering),
        "the peers actively delivering the tip are RETAINED across the churn");
    for (String s : stopped) {
      assertFalse(
          churned.contains(s), "a peer that stopped delivering the tip is demoted (dropped): " + s);
    }
    long fresh = churned.stream().filter(p -> !seedSet.contains(p)).count();
    assertEquals(4, fresh, "exactly the reference 20 % (4 of 20) are rotated in from fresh");
  }

  // ---- property 4a: DEAD peers are still evicted FAST, with the never-strand floor --------------

  @Test
  void aDeadPeerIsStillEvictedFastAndTheNeverStrandFloorHolds() {
    // The DEAD path is PeerHealth (unchanged by #144): a silent peer past the grace is evicted at
    // once — the cadence change does not slow this down.
    PeerHealth.Thresholds t =
        new PeerHealth.Thresholds(
            /* lagBlocks= */ 3,
            /* lagGraceMillis= */ 10_000,
            /* silentMillis= */ 30_000,
            /* minKeep= */ 1);
    long now = 1_000_000;
    PeerHealth.Observation dead =
        new PeerHealth.Observation("dead", OptionalLong.empty(), 0, now - 60_000); // silent 60 s
    PeerHealth.Observation good =
        new PeerHealth.Observation("good", OptionalLong.of(100), now, now);

    Set<String> evict = PeerHealth.evictions(List.of(dead, good), 100, now, t);
    assertEquals(
        Set.of("dead"), evict, "the dead/silent peer is evicted fast, the healthy one kept");

    // never-strand floor: even a single dead peer is NOT evicted — dropping the only path forward
    // strands the follow (the leios/magic-164 single-upstream case).
    Set<String> loneDead = PeerHealth.evictions(List.of(dead), 100, now, t);
    assertTrue(loneDead.isEmpty(), "the last/only peer is never evicted (never-strand floor)");
  }

  // ---- property 4b: the cadenced churn fails safe on a tiny (leios ~1-upstream) set ------------

  @Test
  void proactiveChurnNeverStrandsASingleUpstreamSet() {
    AtomicLong clock = new AtomicLong(0);
    Map<String, Long> serveMap = new java.util.HashMap<>();
    Set<String> live = new LinkedHashSet<>();
    // leios follows one hub even though --ledger-peers asks for more; all stake advertises it.
    int leiosTarget = 8;
    // fresh always resolves to the SAME single upstream (the one relay magic-164 advertises).
    Supplier<List<String>> oneHub = () -> List.of("hub:3001");
    ChurnCadence cadence = ChurnCadence.deadline(clock::get, new Random(0));

    Supplier<List<String>> follow =
        StickyPeers.cadenced(
            oneHub,
            leiosTarget,
            cadence,
            () -> new LinkedHashSet<>(live),
            served(serveMap),
            HOT,
            clock::get);

    List<String> seed = follow.get();
    assertEquals(List.of("hub:3001"), seed, "the sole upstream is followed");
    live.addAll(seed);

    // Force a churn tick — keepCount = max(1, decreaseWithMin(1,8)) = 7, but only 1 is live, so the
    // floor keeps it: the proactive churn must never drop the only upstream (that is P1.3's job).
    clock.set(cadence.nextChurnAtMillis());
    List<String> churned = follow.get();
    assertTrue(churned.contains("hub:3001"), "the only upstream is NEVER proactively churned away");
    assertEquals(1, churned.size(), "and the sole-hub set stays at its single distinct upstream");
  }

  // ---- contrast: the PRE-FIX per-reconcile churn does NOT hold the set (documents the bug) ------

  @Test
  void preFixFastChurnRotatesTheSetEveryReconcile() {
    // The deployed wiring: StickyPeers.wrap(..., 0.25, ...) re-rolls 25 % on EVERY poll. Polled at
    // the reconcile cadence this rotates ~5 of 20 peers per minute — the thrash #144 removes.
    Map<String, Long> serveMap = new java.util.HashMap<>();
    Supplier<List<String>> fast =
        StickyPeers.wrap(freshBatches(TARGET), TARGET, 0.25, served(serveMap), HOT);
    List<String> c1 = fast.get();
    List<String> c2 = fast.get();
    Set<String> a = asSet(c1);
    long overlap = c2.stream().filter(a::contains).count();
    assertTrue(
        overlap <= 16,
        "the pre-fix wrap rotates ~25 % of the set on a single reconcile poll; overlap was "
            + overlap);
    assertFalse(
        asSet(c2).equals(a), "the follow set is NOT stable across a single reconcile (the bug)");
  }
}
