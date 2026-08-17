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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Tests the async control loop {@link PeerSelectionLoop}. The deterministic cases use an
 * <b>inline</b> executor ({@code Runnable::run}) so each job completes before {@code execute}
 * returns — making the dispatch→complete cycle and the {@code inProgress} tracking observable
 * step-by-step. A final case runs on real virtual threads to exercise the concurrent path.
 */
final class PeerSelectionLoopTest {

  private static final Executor INLINE = Runnable::run;

  private static PeerAddress peer(int n) {
    return new PeerAddress.Ipv4(0x0A000000L + n, 3001);
  }

  private static Set<PeerAddress> peers(int... ns) {
    Set<PeerAddress> s = new java.util.LinkedHashSet<>();
    for (int n : ns) {
      s.add(peer(n));
    }
    return s;
  }

  /**
   * A routable public test peer (8.8.8.n). Used where PS-1's public-address filter applies — i.e.
   * for <em>discovered</em> (peer-shared) addresses — since the default {@link #peer} range is 10.x
   * (RFC1918 private), which the filter drops from discovery.
   */
  private static PeerAddress publicPeer(int n) {
    return new PeerAddress.Ipv4(0x08080800L + n, 3001);
  }

  private static Set<PeerAddress> publicPeers(int... ns) {
    Set<PeerAddress> s = new java.util.LinkedHashSet<>();
    for (int n : ns) {
      s.add(publicPeer(n));
    }
    return s;
  }

  private static PeerSelectionTargets targets(int known, int established, int active) {
    return new PeerSelectionTargets(0, known, established, active, 0, 0, 0);
  }

  private static PeerSelectionLoop loop(
      Executor exec, FakeCm cm, PeerSelectionTargets t, Set<PeerAddress> roots) {
    return new PeerSelectionLoop(cm, t, PeerSelectionPolicy.deterministic(), exec, roots, Set.of());
  }

  // ---- thread-safe fakes (shared by the inline + virtual-thread cases) --------------------

  private static final class FakeConn implements PeerConnection {
    final PeerAddress peer;
    final List<PeerAddress> shareResult;
    final boolean peerSharingCapable;
    int activated;
    int deactivated;
    int closed;
    int shared; // how many times the loop asked us for peers
    volatile boolean alive = true; // flip to simulate the peer dropping us on its own

    FakeConn(PeerAddress peer, List<PeerAddress> shareResult, boolean peerSharingCapable) {
      this.peer = peer;
      this.shareResult = shareResult;
      this.peerSharingCapable = peerSharingCapable;
    }

    @Override
    public PeerAddress peer() {
      return peer;
    }

    @Override
    public boolean isAlive() {
      return alive;
    }

    @Override
    public boolean isPeerSharingCapable() {
      return peerSharingCapable;
    }

    @Override
    public void activate() {
      activated++;
    }

    @Override
    public void deactivate() {
      deactivated++;
    }

    @Override
    public List<PeerAddress> sharePeers(int amount) {
      shared++;
      return shareResult;
    }

    @Override
    public void close() {
      closed++;
    }
  }

  private static final class FakeCm implements ConnectionManager {
    final Set<PeerAddress> failing;
    final List<PeerAddress> shareResult;
    boolean peerSharingCapable = true; // the connections this cm hands out negotiate PeerSharing
    final Map<PeerAddress, Integer> attempts = new ConcurrentHashMap<>();
    final Map<PeerAddress, FakeConn> made = new ConcurrentHashMap<>();

    FakeCm(Set<PeerAddress> failing, List<PeerAddress> shareResult) {
      this.failing = failing;
      this.shareResult = shareResult;
    }

    @Override
    public Optional<PeerConnection> connect(PeerAddress peer) {
      attempts.merge(peer, 1, Integer::sum);
      if (failing.contains(peer)) {
        return Optional.empty();
      }
      return Optional.of(
          made.computeIfAbsent(peer, p -> new FakeConn(p, shareResult, peerSharingCapable)));
    }
  }

  // ---- inline (deterministic) -------------------------------------------------------------

  @Test
  void inProgressIsTrackedBetweenDispatchAndCompletion() {
    FakeCm cm = new FakeCm(Set.of(), List.of());
    PeerSelectionLoop loop = loop(INLINE, cm, targets(4, 4, 0), peers(1, 2, 3, 4));

    loop.tick(); // dispatches PromoteCold{1,2,3,4}; jobs run inline, completions queued (not
    // drained)
    assertEquals(
        peers(1, 2, 3, 4), loop.snapshot().inProgress().promoteCold(), "promotion is in progress");
    assertTrue(loop.establishedPeers().isEmpty(), "not yet established (completion not drained)");

    loop.tick(); // drains the 4 completions
    assertTrue(
        loop.snapshot().inProgress().promoteCold().isEmpty(), "in-progress cleared on completion");
    assertEquals(4, loop.establishedPeers().size());
  }

  @Test
  void reapsAConnectionThatDroppedOnItsOwn() {
    FakeCm cm = new FakeCm(Set.of(), List.of());
    PeerSelectionLoop loop = loop(INLINE, cm, targets(2, 2, 0), peers(1, 2));
    loop.runUntilSettled(100);
    assertEquals(2, loop.establishedPeers().size());

    cm.made.get(peer(1)).alive = false; // peer 1 dropped us — the loop wasn't notified
    loop.tick(); // the reap step (start of tick) frees the slot
    assertFalse(
        loop.establishedPeers().contains(peer(1)),
        "a connection that reports !isAlive() is reaped from established");
    assertEquals(1, cm.made.get(peer(1)).closed, "the reap closes the dead connection");
  }

  @Test
  void convergesToTargetWithInlineExecutor() {
    FakeCm cm = new FakeCm(Set.of(), List.of());
    PeerSelectionLoop loop = loop(INLINE, cm, targets(6, 4, 2), peers(1, 2, 3, 4, 5, 6));
    loop.runUntilSettled(100);
    assertEquals(4, loop.establishedPeers().size());
    assertEquals(2, loop.activePeers().size());
  }

  @Test
  void rootReplacementsAreActorQueuedFifoAndDoNotCloseAnActivePeer() {
    FakeCm cm = new FakeCm(Set.of(), List.of());
    PeerSelectionLoop loop = loop(INLINE, cm, targets(5, 1, 1), peers(1));
    loop.runUntilSettled(100);
    assertEquals(peers(1), loop.activePeers());

    Set<PeerAddress> intermediateConfigured = new java.util.LinkedHashSet<>(peers(2));
    Set<PeerAddress> intermediateLocal = new java.util.LinkedHashSet<>(peers(3));
    loop.replaceRoots(intermediateConfigured, intermediateLocal);
    intermediateConfigured.clear();
    intermediateLocal.clear();
    loop.replaceRoots(peers(4), peers(5));

    assertEquals(peers(1), loop.configuredRoots());
    assertTrue(
        loop.knownPeers().stream().noneMatch(peers(2, 3, 4, 5)::contains),
        "replacement commands do not mutate actor state on the caller thread");

    loop.tick();

    assertEquals(peers(4), loop.configuredRoots());
    assertEquals(peers(5), loop.localRoots());
    assertEquals(
        peers(1, 2, 3, 4, 5),
        loop.knownPeers(),
        "the intermediate roots prove both queued replacements ran in FIFO order");
    assertEquals(peers(1), loop.activePeers());
    assertEquals(0, cm.made.get(peer(1)).closed, "root replacement never closes an active peer");
  }

  @Test
  void shedsEstablishedWhenTargetLowered() {
    // The memory-pressure governor's mechanism: lowering the established/active target makes the
    // loop
    // disconnect the excess peers (cutting native socket-I/O memory), converging down to the new
    // cap.
    FakeCm cm = new FakeCm(Set.of(), List.of());
    PeerSelectionLoop loop = loop(INLINE, cm, targets(6, 6, 6), peers(1, 2, 3, 4, 5, 6));
    loop.runUntilSettled(100);
    assertEquals(6, loop.establishedPeers().size());

    loop.setTargets(targets(6, 2, 2)); // governor sheds to 2 under pressure
    loop.runUntilSettled(100);
    assertEquals(2, loop.establishedPeers().size(), "lowering the target disconnects the excess");
    assertEquals(2, loop.activePeers().size());
  }

  @Test
  void peerShareGrowsKnownSet() {
    // PS-1: peer-shared (discovered) addresses must be routable/public to be admitted, so the
    // shared set uses public IPs; the roots stay on the private test range (roots are operator-
    // trusted and not filtered).
    FakeCm cm = new FakeCm(Set.of(), List.copyOf(publicPeers(10, 11, 12)));
    PeerSelectionLoop loop = loop(INLINE, cm, targets(5, 3, 0), peers(1, 2));
    loop.runUntilSettled(100);
    assertTrue(loop.knownPeers().containsAll(publicPeers(10, 11, 12)), "shared peers joined known");
    assertEquals(5, loop.knownPeers().size());
    assertEquals(3, loop.establishedPeers().size());
  }

  @Test
  void coolOffMapStaysBoundedUnderAnUnboundedTailOfDeadPeers() {
    // Regression (observer OOM): the per-peer cool-off maps grew with every distinct dead address a
    // node dials over time (×3 networks) — the memory leak. They are now hard-capped
    // (MAX_COOLOFF_ENTRIES, evicting the oldest), so a long churn of dead peers cannot grow them.
    int n = PeerSelectionLoop.MAX_COOLOFF_ENTRIES + 250;
    Set<PeerAddress> roots = new java.util.LinkedHashSet<>();
    for (int i = 1; i <= n; i++) {
      roots.add(new PeerAddress.Ipv4(0x0A000000L + i, 3001)); // distinct churnable root peers
    }
    // Every peer fails to connect → after MAX_CONNECT_RETRIES it is forgotten + cooled off +
    // dropped
    // from known; the cool-off map accrues all n distinct addresses and must evict down to the cap.
    FakeCm cm = new FakeCm(new java.util.HashSet<>(roots), List.of());
    PeerSelectionLoop loop =
        new PeerSelectionLoop(
            cm, targets(n, 1000, 0), PeerSelectionPolicy.deterministic(), INLINE, roots, Set.of());
    loop.runUntilSettled(100000); // dial→fail→forget every root (settles once known drains)

    assertTrue(loop.cooloffTrackedCount() > 0, "the dead peers did cool off");
    assertTrue(
        loop.cooloffTrackedCount() <= PeerSelectionLoop.MAX_COOLOFF_ENTRIES,
        "cool-off map stays bounded: " + loop.cooloffTrackedCount());
  }

  @Test
  void neverAsksAPeerThatDidNotNegotiatePeerSharing() {
    // The asker must have negotiated PeerSharing — sending a request to a peer that did not makes
    // it
    // RST the whole connection (the ~30s peer-reset root cause). With no capable established peer,
    // the loop simply does not peer-share (and never resets one).
    FakeCm cm = new FakeCm(Set.of(), List.copyOf(publicPeers(10, 11)));
    cm.peerSharingCapable = false;
    PeerSelectionLoop loop = loop(INLINE, cm, targets(8, 1, 0), peers(1));
    loop.runUntilSettled(100);
    assertEquals(0, cm.made.get(peer(1)).shared, "a non-PeerSharing peer is never asked for peers");
    assertEquals(
        peers(1), loop.knownPeers(), "no discovery from an un-askable peer (and no reset)");
  }

  @Test
  void peerSharedNonPublicAddressesAreFiltered() {
    // PS-1: a malicious peer shares non-routable addresses — a loopback and an RFC1918 private one
    // —
    // which must be dropped; only the public address is admitted to `known`.
    PeerAddress loopback = new PeerAddress.Ipv4(0x7F000001L, 3001); // 127.0.0.1
    PeerAddress privateAddr = new PeerAddress.Ipv4(0x0A000063L, 3001); // 10.0.0.99
    PeerAddress publicAddr = publicPeer(20); // 8.8.8.20
    FakeCm cm = new FakeCm(Set.of(), List.of(loopback, privateAddr, publicAddr));
    PeerSelectionLoop loop = loop(INLINE, cm, targets(5, 1, 0), peers(1));
    loop.runUntilSettled(100);
    assertTrue(loop.knownPeers().contains(publicAddr), "the public shared peer is admitted");
    assertFalse(loop.knownPeers().contains(loopback), "a shared loopback address is filtered");
    assertFalse(loop.knownPeers().contains(privateAddr), "a shared private address is filtered");
  }

  @Test
  void peerShareNeverPushesKnownPastTheTarget() {
    // PS-3: a peer that floods far more addresses than the known-target must not inflate `known`,
    // even transiently — the cap is at insert time, not left to ForgetCold's per-tick trim. Asserts
    // the invariant after EVERY tick: without the insert cap, the share tick spikes known above the
    // target before ForgetCold can trim it.
    FakeCm cm = new FakeCm(Set.of(), List.copyOf(publicPeers(10, 11, 12, 13, 14, 15, 16, 17)));
    PeerSelectionLoop loop = loop(INLINE, cm, targets(2, 1, 0), peers(1)); // known target 2
    for (int i = 0; i < 50; i++) {
      loop.tick();
      assertTrue(
          loop.knownPeers().size() <= 2,
          "known must never exceed the target (PS-3), even right after a peer-share flood");
    }
  }

  @Test
  void failingPeerForgottenAfterRetries() {
    FakeCm cm = new FakeCm(peers(2), List.of());
    PeerSelectionLoop loop = loop(INLINE, cm, targets(3, 2, 0), peers(1, 2, 3));
    loop.runUntilSettled(100);
    assertFalse(loop.knownPeers().contains(peer(2)));
    assertEquals(PeerSelectionLoop.MAX_CONNECT_RETRIES, cm.attempts.get(peer(2)));
    assertEquals(peers(1, 3), loop.establishedPeers());
  }

  @Test
  void aLocalRootIsNeverForgottenEvenWhenItKeepsFailing() {
    PeerAddress root = peer(2); // a local root that never connects
    FakeCm cm = new FakeCm(Set.of(root), List.of());
    PeerSelectionLoop loop =
        new PeerSelectionLoop(
            cm,
            targets(3, 2, 0),
            PeerSelectionPolicy.deterministic(),
            INLINE,
            peers(1, 3), // churnable root peers
            Set.of(root)); // local root — the protected bootstrap anchor
    loop.runUntilSettled(100);
    assertTrue(
        loop.knownPeers().contains(root),
        "a local root is never forgotten — known cannot drain to empty + wedge with no peer to"
            + " retry");
  }

  @Test
  void aForgottenAddressCoolingOffIsNotReAdmittedFromPeerSharing() {
    PeerAddress dead = publicPeer(2); // public (passes PS-1) so the cool-off is the ONLY gate
    // publicPeer(2) never connects, and PeerSharing keeps re-offering it.
    FakeCm cm = new FakeCm(Set.of(dead), List.of(dead));
    PeerSelectionLoop loop = loop(INLINE, cm, targets(8, 2, 0), publicPeers(1, 2));
    loop.runUntilSettled(100);
    assertFalse(
        loop.knownPeers().contains(dead), "the dead address stays out of known while cooling off");
    assertEquals(
        PeerSelectionLoop.MAX_CONNECT_RETRIES,
        cm.attempts.get(dead),
        "dialed N times then cooled off — re-discovery via PeerSharing does not re-dial it");
  }

  @Test
  void demotionOnLoweredTargets() {
    FakeCm cm = new FakeCm(Set.of(), List.of());
    PeerSelectionLoop loop = loop(INLINE, cm, targets(4, 4, 4), peers(1, 2, 3, 4));
    loop.runUntilSettled(100);
    assertEquals(4, loop.activePeers().size());

    loop.setTargets(targets(4, 4, 2));
    loop.runUntilSettled(100);
    assertEquals(2, loop.activePeers().size());
    assertEquals(2, cm.made.values().stream().filter(c -> c.deactivated > 0).count());

    loop.setTargets(targets(4, 2, 2));
    loop.runUntilSettled(100);
    assertEquals(2, loop.establishedPeers().size());
    assertEquals(2, cm.made.values().stream().filter(c -> c.closed > 0).count());
    assertEquals(4, loop.knownPeers().size(), "closed peers return to cold, still known");
  }

  @Test
  void metricsDeprioritizeAFlakyPeer() {
    // The byQuality-default constructor (no explicit policy): a peer that fails to connect drops in
    // quality, so once the healthy peers fill the established target the flaky one is parked, not
    // established — and not endlessly retried.
    FakeCm cm = new FakeCm(peers(2), List.of()); // peer 2 always fails
    PeerSelectionLoop loop =
        new PeerSelectionLoop(cm, targets(4, 2, 0), INLINE, peers(1, 2, 3, 4), Set.of());
    loop.runUntilSettled(100);
    assertEquals(2, loop.establishedPeers().size());
    assertFalse(
        loop.establishedPeers().contains(peer(2)), "flaky peer deprioritized, not established");
    assertTrue(
        loop.knownPeers().contains(peer(2)), "flaky peer is parked (still known), not forgotten");
    assertEquals(1, cm.attempts.get(peer(2)), "tried once, then deprioritized below healthy peers");
  }

  // ---- concurrent (virtual threads) -------------------------------------------------------

  @Test
  @Timeout(20)
  void convergesOnVirtualThreads() throws InterruptedException {
    try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
      FakeCm cm = new FakeCm(Set.of(), List.of());
      PeerSelectionLoop loop = loop(exec, cm, targets(8, 4, 2), peers(1, 2, 3, 4, 5, 6, 7, 8));
      // Drive ticks from this (control) thread; jobs run on virtual threads and post completions.
      long deadlineNanos = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();
      while ((loop.establishedPeers().size() < 4 || loop.activePeers().size() < 2)
          && System.nanoTime() < deadlineNanos) {
        loop.tick();
        Thread.sleep(1); // let in-flight virtual-thread jobs post their completions
      }
      assertEquals(4, loop.establishedPeers().size(), "established converges via async jobs");
      assertEquals(2, loop.activePeers().size(), "active converges via async jobs");
    }
  }
}
