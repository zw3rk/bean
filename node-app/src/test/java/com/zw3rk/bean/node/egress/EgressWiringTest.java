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
package com.zw3rk.bean.node.egress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.mux.EgressFresh;
import com.zw3rk.bean.network.mux.EgressPolicy;
import com.zw3rk.bean.network.protocols.peerselection.LedgerPeers;
import com.zw3rk.bean.network.protocols.peerselection.RelayAccessPoint;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** Boot wiring: what is installed for each setting, and the adoption half of the credit. */
final class EgressWiringTest {

  private static EgressSettings settings(double mbps) {
    return new EgressSettings(mbps, "test", false, 60, true);
  }

  @Test
  void aScheduledBootInstallsBudgetCreditAndFreshAndCloseUninstalls() {
    EgressPolicy before = EgressPolicy.installed();
    try (EgressWiring w =
        EgressWiring.start(settings(250), List.of("192.0.2.5:3003"), List.of("192.0.2.6"))) {
      EgressPolicy p = EgressPolicy.installed();
      assertSame(w.policy(), p);
      assertNotNull(p.budget());
      assertEquals(250e6 / 8, p.budget().config().bytesPerSecond());
      assertTrue(p.budget().config().localRootExpress());
      assertNotNull(p.credit());
      assertSame(w.fresh(), EgressWiring.installedFresh());
      assertTrue(p.isLocalRoot(InetAddress.getByName("192.0.2.5"), null), "a --relay IP");
      assertTrue(p.isLocalRoot(InetAddress.getByName("192.0.2.6"), null), "the --target IP");
    } catch (Exception e) {
      throw new AssertionError(e);
    }
    assertSame(before, EgressPolicy.installed());
    assertNull(EgressWiring.installedFresh());
  }

  @Test
  void anUnscheduledUnmeteredBootInstallsNothing() {
    EgressPolicy before = EgressPolicy.installed();
    try (EgressWiring w =
        EgressWiring.start(settings(0), List.of("relay.invalid:3003"), List.of("t.invalid"))) {
      assertNull(w.policy(), "off and unmetered: no policy, no thread, no DNS");
      assertSame(before, EgressPolicy.installed());
      assertNull(EgressWiring.installedFresh());
      w.startPoolRelays(() -> List.of(), relay -> List.of()); // a no-op
    }
    assertSame(before, EgressPolicy.installed());
  }

  @Test
  void anUnscheduledMeteredBootInstallsTheMeterOnly() {
    try (EgressWiring w =
        EgressWiring.start(
            new EgressSettings(0, "test", true, 60, true), List.of(), List.of("192.0.2.9"))) {
      assertNotNull(w.policy().meter());
      assertNull(w.policy().budget(), "every mux stays unscheduled");
    }
  }

  @Test
  void theUnchargedSetFollowsTheWire() {
    try (EgressWiring w =
        EgressWiring.start(
            settings(250), List.of(), List.of("192.0.2.9"), EgressPolicy.UNCHARGED_CIP_WIRE)) {
      assertEquals(EgressPolicy.UNCHARGED_CIP_WIRE, w.policy().uncharged());
    }
  }

  @Test
  void aFailedOrSlowLookupKeepsTheRelaysLastAnswer() throws Exception {
    InetAddress a = InetAddress.getByName("203.0.113.3");
    LedgerPeers.PoolRelays pool =
        new LedgerPeers.PoolRelays(
            com.zw3rk.bean.network.protocols.peerselection.Rational.of(1, 1),
            List.of(new RelayAccessPoint.Domain("pool.example", 3001)));
    java.util.Map<RelayAccessPoint, List<InetAddress>> known = new java.util.HashMap<>();
    assertEquals(
        List.of(List.of(a)),
        EgressWiring.resolveBig(List.of(pool), relay -> List.of(PeerAddress.of(a, 3001)), known));
    // the name fails for the moment: the last answer stands, as upstream's PoolRelays keeps it
    assertEquals(
        List.of(List.of(a)),
        EgressWiring.resolveBig(
            List.of(pool),
            relay -> {
              throw new IllegalStateException("SERVFAIL");
            },
            known));
    assertEquals(
        List.of(List.of(a)), EgressWiring.resolveBig(List.of(pool), r -> List.of(), known));
  }

  @Test
  void relaysAreLookedUpConcurrently() throws Exception {
    // 20 relays whose lookups each take 300 ms finish together, not in 6 s one after another
    List<LedgerPeers.PoolRelays> pools = new ArrayList<>();
    for (int i = 0; i < 20; i++) {
      pools.add(
          new LedgerPeers.PoolRelays(
              com.zw3rk.bean.network.protocols.peerselection.Rational.of(1, 20),
              List.of(new RelayAccessPoint.Domain("p" + i + ".example", 3001))));
    }
    InetAddress a = InetAddress.getByName("203.0.113.4");
    long t0 = System.nanoTime();
    List<List<InetAddress>> out =
        EgressWiring.resolveBig(
            pools,
            relay -> {
              try {
                Thread.sleep(300);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return List.of(PeerAddress.of(a, 3001));
            },
            new java.util.HashMap<>());
    long took = System.nanoTime() - t0;
    assertTrue(took < java.util.concurrent.TimeUnit.SECONDS.toNanos(3), "took " + took + " ns");
    assertTrue(out.stream().allMatch(l -> l.equals(List.of(a))));
  }

  @Test
  void theBigLedgerPoolsAreResolvedInStakeOrder() throws Exception {
    InetAddress a = InetAddress.getByName("203.0.113.1");
    InetAddress b = InetAddress.getByName("203.0.113.2");
    LedgerPeers.PoolRelays big =
        new LedgerPeers.PoolRelays(
            com.zw3rk.bean.network.protocols.peerselection.Rational.of(95, 100),
            List.of(new RelayAccessPoint.Domain("big.example", 3001)));
    LedgerPeers.PoolRelays small =
        new LedgerPeers.PoolRelays(
            com.zw3rk.bean.network.protocols.peerselection.Rational.of(5, 100),
            List.of(new RelayAccessPoint.Domain("small.example", 3001)));
    List<List<InetAddress>> out =
        EgressWiring.resolveBig(
            List.of(small, big),
            relay ->
                List.of(
                    PeerAddress.of(
                        ((RelayAccessPoint.Domain) relay).name().startsWith("big") ? a : b, 3001)),
            new java.util.HashMap<>());
    // the top-90%-stake set: the 95% pool alone (upstream's takeWhilePrev keeps the crosser)
    assertEquals(List.of(List.of(a)), out);
  }

  /** A sink that records what reached it. */
  private static final class Recording implements BlockSink {
    final List<Long> applied = new ArrayList<>();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applied.add(point.slot());
    }

    @Override
    public void rollbackTo(LedgerPoint point) {}

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.empty();
    }
  }

  @Test
  void theAdoptionObserverForwardsAndCountsOnlyFreshReadableBlocks() {
    EgressFresh fresh = new EgressFresh(-1, 0);
    AtomicLong now = new AtomicLong(1_000_000_000L);
    Recording inner = new Recording();
    EgressFreshBlockSink sink =
        new EgressFreshBlockSink(inner, fresh, slot -> slot * 1000L, slot -> 4242L, now::get);
    // a stale (catch-up) block: forwarded, sizes freshMax, refills nothing
    sink.applyBlock(new LedgerPoint(10, new byte[32]), new byte[] {1, 2, 3});
    assertEquals(List.of(10L), inner.applied);
    assertEquals(4242, fresh.freshMax());
    assertEquals(0, fresh.bytes());
    // an unreadable fresh block refills nothing and never throws into the fold
    sink.applyBlock(new LedgerPoint(1_000_000, new byte[32]), new byte[] {1, 2, 3});
    assertEquals(List.of(10L, 1_000_000L), inner.applied);
    assertEquals(0, fresh.bytes());
  }

  @Test
  void withoutAScheduledPolicyTheFollowSinkIsUnchanged() {
    Recording inner = new Recording();
    assertSame(inner, EgressFreshBlockSink.wrapIfScheduled(inner, s -> 0, s -> 0, 0));
  }

  @Test
  void theBootTipCountsAsConsideredSoARestartRefillsNothing() {
    try (EgressWiring w = EgressWiring.start(settings(250), List.of(), List.of("192.0.2.9"))) {
      BlockSink sink =
          EgressFreshBlockSink.wrapIfScheduled(new Recording(), s -> -1, s -> 1000, 500);
      assertTrue(sink instanceof EgressFreshBlockSink);
      assertEquals(0, w.fresh().addAdopted(500, 0, 1000, 0), "the boot tip's slot");
      assertEquals(1000, w.fresh().addAdopted(501, 0, 1000, 0));
    }
  }

  @Test
  void darwin2sConfiguredPeersAreLocalRoots() {
    // FullNodeMain.localRootSpecs: --peers, --relay and --relay-health; --target is added by host
    assertEquals("x.zw3rkpool.com", EgressWiring.hostOf("x.zw3rkpool.com:4003"));
    assertEquals(
        "leios-node.play.dev.cardano.org",
        EgressWiring.hostOf("leios-node.play.dev.cardano.org:3001"));
  }

  // ---- E45 W3: a dead local-root name is dropped after a bounded number of failed rounds ----

  private static InetAddress[] addr(int last) {
    try {
      return new InetAddress[] {InetAddress.getByAddress(new byte[] {10, 0, 0, (byte) last})};
    } catch (java.net.UnknownHostException e) {
      throw new AssertionError(e);
    }
  }

  @Test
  void aDeadNameKeepsItsLastAnswerForABoundedNumberOfRoundsThenIsDropped() {
    java.util.Map<String, List<InetAddress>> known = new java.util.HashMap<>();
    java.util.Map<String, Integer> failed = new java.util.HashMap<>();
    java.util.Set<String> hosts = java.util.Set.of("live.example", "dead.example");
    boolean[] deadAnswers = {true};
    EgressWiring.NameLookup lookup =
        h -> {
          if (h.equals("dead.example") && !deadAnswers[0]) {
            throw new java.net.UnknownHostException(h);
          }
          return addr(h.equals("live.example") ? 1 : 2);
        };
    EgressWiring.resolveRound(hosts, known, failed, lookup);
    assertEquals(2, known.size());

    deadAnswers[0] = false; // the name dies
    for (int round = 1; round < EgressWiring.EVICT_AFTER_FAILED_ROUNDS; round++) {
      EgressWiring.resolveRound(hosts, known, failed, lookup);
      assertTrue(known.containsKey("dead.example"), "round " + round + ": last answer is kept");
    }
    EgressWiring.resolveRound(hosts, known, failed, lookup);
    assertFalse(known.containsKey("dead.example"), "after the bound the dead name is dropped");
    assertTrue(known.containsKey("live.example"), "a live name is untouched");
  }

  @Test
  void aNameThatAnswersAgainResetsItsFailureCount() {
    java.util.Map<String, List<InetAddress>> known = new java.util.HashMap<>();
    java.util.Map<String, Integer> failed = new java.util.HashMap<>();
    java.util.Set<String> hosts = java.util.Set.of("flaky.example");
    boolean[] up = {true};
    EgressWiring.NameLookup lookup =
        h -> {
          if (!up[0]) {
            throw new java.net.UnknownHostException(h);
          }
          return addr(3);
        };
    EgressWiring.resolveRound(hosts, known, failed, lookup);
    up[0] = false;
    for (int i = 0; i < EgressWiring.EVICT_AFTER_FAILED_ROUNDS - 1; i++) {
      EgressWiring.resolveRound(hosts, known, failed, lookup);
    }
    up[0] = true;
    EgressWiring.resolveRound(hosts, known, failed, lookup); // answers: count reset
    up[0] = false;
    for (int i = 0; i < EgressWiring.EVICT_AFTER_FAILED_ROUNDS - 1; i++) {
      EgressWiring.resolveRound(hosts, known, failed, lookup);
    }
    assertTrue(known.containsKey("flaky.example"), "failures are consecutive, not cumulative");
  }
}
