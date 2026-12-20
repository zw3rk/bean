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
package com.zw3rk.bean.network.mux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** The credit buckets (PoolAllowances.hs): κ, the stranger lock, partners, pools, uncharged. */
final class EgressCreditTest {

  private static final long S = TimeUnit.SECONDS.toNanos(1);
  private static final long FRESH_MAX = 1000; // capacity 2·κ·1000 = 3000

  private final AtomicLong fresh = new AtomicLong();

  private EgressCredit credit() {
    return new EgressCredit(fresh::get, () -> FRESH_MAX, EgressCredit.DEFAULT_STRANGER_LOCK_NANOS);
  }

  private static EgressCredit.StandingSource always(EgressCredit.Standing s) {
    return now -> s;
  }

  @Test
  void thePureCoreMirrorsPoolAllowances() {
    assertEquals(150, EgressCredit.kappa(100)); // κ = 3/2
    assertEquals(1, EgressCredit.kappa(1)); // rounded down
    assertEquals(3000, EgressCredit.capacity(1000)); // 2·κ·freshMax
    assertEquals(150, EgressCredit.credit(1000, 100, 0));
    assertEquals(3000, EgressCredit.credit(1000, 1_000_000, 0), "capped at the capacity");
    assertEquals(0, EgressCredit.credit(1000, 100, 500), "never below zero");
    // at zero credit nothing is charged: a peer at rest runs up no debt
    assertEquals(500, EgressCredit.charge(1000, 100, 9999, 500));
    // a bucket left alone reads full; spending the capacity then empties it
    long c = EgressCredit.charge(1000, 1_000_000, 3000, 0);
    assertEquals(0, EgressCredit.credit(1000, 1_000_000, c));
    assertEquals(0, EgressCredit.credit(1000, 100, EgressCredit.lockedCharged(100, 0)));
    assertEquals(3000, EgressCredit.credit(1000, 100, EgressCredit.resetCharged(1000, 100)));
    assertEquals(887, TimeUnit.NANOSECONDS.toSeconds(EgressCredit.DEFAULT_STRANGER_LOCK_NANOS));
  }

  @Test
  void aStrangersBucketIsLocked887sFromItsConnectionThenOpensEmpty() throws Exception {
    EgressCredit cr = credit();
    long t0 = 1_000 * S;
    EgressRule r =
        cr.rule(
            InetAddress.getByName("198.51.100.1"),
            always(EgressCredit.Standing.OTHER),
            t0,
            EgressPolicy.UNCHARGED_DEMO_WIRE);
    fresh.set(10_000); // plenty announced: irrelevant while locked
    assertEquals(EgressTier.REST, r.tierAt(t0));
    assertEquals(EgressTier.REST, r.tierAt(t0 + 886 * S), "still inside the lock");
    // the lock passes: the bucket opens EMPTY at this reading, so still rest
    assertEquals(EgressTier.REST, r.tierAt(t0 + 887 * S));
    // fresh bytes arrive: κ·100 = 150 of credit, the stranger tier
    fresh.addAndGet(100);
    assertEquals(EgressTier.STRANGER, r.tierAt(t0 + 900 * S));
    // serving 150 bytes of BlockFetch spends it: rest again
    r.charge(t0 + 900 * S, MiniProtocolId.BLOCK_FETCH.number(), 150);
    assertEquals(EgressTier.REST, r.tierAt(t0 + 901 * S));
  }

  @Test
  void aReconnectionStartsTheLockOver() throws Exception {
    EgressCredit cr = credit();
    InetAddress a = InetAddress.getByName("198.51.100.2");
    EgressRule first = cr.rule(a, always(EgressCredit.Standing.OTHER), 0, Set.of());
    first.tierAt(887 * S); // opens
    fresh.addAndGet(100);
    assertEquals(EgressTier.STRANGER, first.tierAt(900 * S));
    EgressRule again = cr.rule(a, always(EgressCredit.Standing.OTHER), 900 * S, Set.of());
    assertEquals(EgressTier.REST, again.tierAt(901 * S), "a new connection is locked again");
    assertEquals(EgressTier.REST, again.tierAt((900 + 886) * S));
  }

  @Test
  void aPartnerSpendsItsOwnBucketAndFallsBackWithoutCredit() throws Exception {
    EgressCredit cr = credit();
    AtomicReference<EgressCredit.Standing> standing =
        new AtomicReference<>(EgressCredit.Standing.OTHER);
    EgressRule r =
        cr.rule(InetAddress.getByName("198.51.100.3"), now -> standing.get(), 0, Set.of());
    r.tierAt(887 * S); // the own bucket opens
    fresh.addAndGet(200); // 300 of credit
    assertEquals(EgressTier.STRANGER, r.tierAt(1_000 * S));
    // after the tenure, hot both ways: the partner tier, behind local roots only
    standing.set(EgressCredit.Standing.PARTNER);
    assertEquals(EgressTier.PARTNER, r.tierAt(9_000 * S));
    r.charge(9_000 * S, MiniProtocolId.CHAIN_SYNC.number(), 300);
    // a partner without credit is the peer it would otherwise be: here, rest
    assertEquals(EgressTier.REST, r.tierAt(9_001 * S));
  }

  @Test
  void aBigLedgerPoolsRelaysShareThePoolsBucketPortIgnored() throws Exception {
    EgressCredit cr = credit();
    InetAddress relay = InetAddress.getByName("203.0.113.10");
    cr.rebuild(1, EgressCredit.indexOf(List.of(List.of(relay))));
    assertTrue(cr.isPoolRelay(relay));
    // two connections from the relay's IP, whatever their ports
    EgressRule a = cr.rule(relay, always(EgressCredit.Standing.OTHER), 0, Set.of());
    EgressRule b = cr.rule(relay, always(EgressCredit.Standing.OTHER), 0, Set.of());
    // rebuilt empty: no credit, so rest, and the stranger lock does not apply to the pool bucket
    assertEquals(EgressTier.REST, a.tierAt(1 * S));
    fresh.addAndGet(100); // 150 of credit for the pool
    assertEquals(EgressTier.POOL, a.tierAt(2 * S), "pool credit, no lock wait");
    assertEquals(EgressTier.POOL, b.tierAt(2 * S));
    a.charge(2 * S, 19, 150); // LeiosFetch on the live (demo) wire
    assertEquals(EgressTier.REST, b.tierAt(3 * S), "the relays share one bucket");
    // a partner from a pool relay without own credit falls to the pool tier
    fresh.addAndGet(100);
    EgressRule p = cr.rule(relay, always(EgressCredit.Standing.PARTNER), 0, Set.of());
    assertEquals(EgressTier.POOL, p.tierAt(4 * S));
  }

  @Test
  void aPoolCountChangeRebuildsEmptyAReindexKeepsCredit() throws Exception {
    EgressCredit cr = credit();
    InetAddress relay = InetAddress.getByName("203.0.113.11");
    InetAddress moved = InetAddress.getByName("203.0.113.12");
    cr.rebuild(1, Map.of(relay, new int[] {0}));
    fresh.addAndGet(100);
    assertEquals(150, cr.poolCredit(0));
    cr.reindex(Map.of(moved, new int[] {0})); // the relay moved: same pools
    assertEquals(150, cr.poolCredit(0), "a reindex refills nothing and drains nothing");
    assertFalse(cr.isPoolRelay(relay));
    assertTrue(cr.isPoolRelay(moved));
    cr.rebuild(2, Map.of(moved, new int[] {0})); // the pool count changed
    assertEquals(0, cr.poolCredit(0), "a rebuild starts every bucket empty");
  }

  @Test
  void keepAliveAndLeiosNotifyAreNeverChargedEverythingElseIs() throws Exception {
    // Run.hs:1085-1086: esUnchargedProtocols = [keepAliveMiniProtocolNum, leiosNotify (18)]
    // on the demo wire (the live one) LeiosNotify is 18 and LeiosFetch 19
    assertEquals(Set.of(8, 18), EgressPolicy.UNCHARGED_DEMO_WIRE);
    EgressCredit cr = credit();
    InetAddress relay = InetAddress.getByName("203.0.113.20");
    cr.rebuild(1, Map.of(relay, new int[] {0}));
    EgressRule r =
        cr.rule(relay, always(EgressCredit.Standing.OTHER), 0, EgressPolicy.UNCHARGED_DEMO_WIRE);
    fresh.addAndGet(1000); // 1500 of credit
    r.tierAt(1 * S);
    r.charge(1 * S, MiniProtocolId.KEEP_ALIVE.number(), 1400);
    r.charge(1 * S, 18, 1400); // LeiosNotify: announcements, offers, votes
    assertEquals(1500, cr.poolCredit(0), "uncharged protocols bypass the credit");
    r.charge(1 * S, 19, 100); // LeiosFetch
    r.charge(1 * S, MiniProtocolId.BLOCK_FETCH.number(), 100);
    r.charge(1 * S, MiniProtocolId.CHAIN_SYNC.number(), 100);
    r.charge(1 * S, MiniProtocolId.TX_SUBMISSION2.number(), 100);
    r.charge(1 * S, MiniProtocolId.PEER_SHARING.number(), 100);
    assertEquals(1000, cr.poolCredit(0), "LeiosFetch, BlockFetch, ChainSync, tx, peer-sharing");
  }

  @Test
  void onTheCipWireTheBulkFetchIsChargedAndTheNotificationsAreNot() throws Exception {
    // bean's provisional CIP wire numbers the fetch 0x4C03 (MiniProtocolId.LEIOS_FETCH): it must
    // not ride the demo wire's uncharged set there. Peras 16/17 are charged on every wire.
    assertEquals(Set.of(8, 0x4C01, 0x4C02, 0x4C04), EgressPolicy.UNCHARGED_CIP_WIRE);
    assertFalse(EgressPolicy.UNCHARGED_CIP_WIRE.contains(16), "PerasCert is charged");
    assertFalse(EgressPolicy.UNCHARGED_CIP_WIRE.contains(17), "PerasVote is charged");
    assertEquals(Set.of(8), EgressPolicy.UNCHARGED_NO_LEIOS);
    EgressCredit cr = credit();
    InetAddress relay = InetAddress.getByName("203.0.113.21");
    cr.rebuild(1, Map.of(relay, new int[] {0}));
    EgressRule r =
        cr.rule(relay, always(EgressCredit.Standing.OTHER), 0, EgressPolicy.UNCHARGED_CIP_WIRE);
    fresh.addAndGet(1000); // 1500 of credit
    r.tierAt(1 * S);
    r.charge(1 * S, MiniProtocolId.LEIOS_ANNOUNCE.number(), 500);
    r.charge(1 * S, MiniProtocolId.LEIOS_BLOCK_NOTIFY.number(), 500);
    r.charge(1 * S, MiniProtocolId.LEIOS_VOTES.number(), 500);
    assertEquals(1500, cr.poolCredit(0));
    r.charge(1 * S, MiniProtocolId.LEIOS_FETCH.number(), 500);
    assertEquals(1000, cr.poolCredit(0), "the CIP wire's fetch is charged");
  }

  @Test
  void aLocalRootNeedsNoCredit() throws Exception {
    EgressCredit cr = credit();
    EgressRule r =
        cr.rule(
            InetAddress.getByName("192.0.2.1"),
            always(EgressCredit.Standing.LOCAL_ROOT),
            0,
            Set.of());
    assertEquals(EgressTier.LOCAL_ROOT, r.tierAt(0), "no credit, no lock: always first");
  }

  @Test
  void freshBytesCountOnceAndOnlyWhileFresh() {
    EgressFresh f = new EgressFresh(100, 0);
    assertEquals(0, f.addAdopted(100, 0, 5000, 0), "at or below the boot tip: not counted");
    assertEquals(5100, f.addAdopted(101, 1000, 5000, 100), "block plus announced EB");
    assertEquals(0, f.addAdopted(101, 1000, 5000, 100), "re-adopted at the same slot");
    assertEquals(0, f.addAdopted(102, EgressFresh.WINDOW_MILLIS + 1, 5000, 0), "catch-up");
    assertEquals(0, f.addAdopted(102, 0, 5000, 0), "the stale block's slot was considered");
    assertEquals(700, f.addClosure(700, 1000, false));
    assertEquals(0, f.addClosure(700, EgressFresh.WINDOW_MILLIS + 1, false));
    assertEquals(700, f.addClosure(700, EgressFresh.WINDOW_MILLIS + 1, true), "forged: fresh");
    assertEquals(5100 + 1400, f.bytes());
    f.setFreshMax(1234);
    assertEquals(1234, f.freshMax());
  }
}
