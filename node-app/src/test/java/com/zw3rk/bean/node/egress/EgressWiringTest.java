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
  void anUnscheduledBootInstallsNoBudget() {
    try (EgressWiring w = EgressWiring.start(settings(0), List.of(), List.of())) {
      assertNull(w.policy().budget(), "off: every mux stays unscheduled");
      assertNull(EgressWiring.installedFresh());
    }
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
                        ((RelayAccessPoint.Domain) relay).name().startsWith("big") ? a : b, 3001)));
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
    assertSame(inner, EgressFreshBlockSink.wrapIfScheduled(inner, s -> 0, s -> 0));
  }

  @Test
  void darwin2sConfiguredPeersAreLocalRoots() {
    // FullNodeMain.localRootSpecs: --peers, --relay and --relay-health; --target is added by host
    assertEquals("x.zw3rkpool.com", EgressWiring.hostOf("x.zw3rkpool.com:4003"));
    assertEquals(
        "leios-node.play.dev.cardano.org",
        EgressWiring.hostOf("leios-node.play.dev.cardano.org:3001"));
  }
}
