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
package com.zw3rk.bean.network.protocols.txsubmission2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * The tx-submission V2 shared state against upstream's rules (ouroboros-network {@code 2f1c154f}
 * {@code Inbound/V2/State.hs}, {@code Tier.hs}, {@code Policy.hs}), on a hand-driven clock.
 */
final class TxInboundV2RegistryTest {

  private static final long MS = 1_000_000L;

  private final AtomicLong clock = new AtomicLong(1_000_000_000_000L);

  private TxInboundV2Registry registry(TxInboundV2Policy policy, Set<String> roots) {
    return new TxInboundV2Registry(policy, clock::get, 7, roots::contains);
  }

  private TxInboundV2Registry registry() {
    return registry(TxInboundV2Policy.defaults(), Set.of());
  }

  private void advance(long nanos) {
    clock.addAndGet(nanos);
  }

  private static TxSubmission2Message.TxIdAndSize id(int n, long size) {
    byte[] b = new byte[32];
    b[0] = (byte) n;
    b[1] = (byte) (n >> 8);
    return new TxSubmission2Message.TxIdAndSize(b, size);
  }

  private static TxSubmission2Message.TxIdAndSize id(int n) {
    return id(n, 300);
  }

  private static TxInboundV2Registry.Key key(TxSubmission2Message.TxIdAndSize id) {
    return new TxInboundV2Registry.Key(id.txId());
  }

  private static TxInboundV2Policy policy(int fastPeers, double sourceRate) {
    TxInboundV2Policy d = TxInboundV2Policy.defaults();
    return new TxInboundV2Policy(
        d.maxNumTxIdsToRequest(),
        d.maxUnacknowledgedTxIds(),
        d.txsSizeInflightPerPeer(),
        d.txInflightMultiplicity(),
        d.bufferedTxsMinLifetimeNanos(),
        d.scoreRate(),
        d.scoreMax(),
        d.scoreAcceptDecrement(),
        d.interTxSpaceNanos(),
        d.inflightTimeoutNanos(),
        d.maxPeerClaimDelayNanos(),
        fastPeers,
        d.txSlowCadenceNanos(),
        d.txSlowJitter(),
        d.txTierRotationNanos(),
        sourceRate,
        d.txSourceWindowNanos(),
        0);
  }

  // ----- policy ------------------------------------------------------------------------------

  @Test
  void defaultsAreUpstreamsDefaultTxDecisionPolicy() {
    TxInboundV2Policy p = TxInboundV2Policy.defaults();
    assertEquals(10, p.maxNumTxIdsToRequest(), "Policy.hs:114 (6 at rc-2026w43)");
    assertEquals(10, p.maxUnacknowledgedTxIds());
    assertEquals(65_540L * 6, p.txsSizeInflightPerPeer());
    assertEquals(2, p.txInflightMultiplicity());
    assertEquals(2_000 * MS, p.bufferedTxsMinLifetimeNanos());
    assertEquals(250 * MS, p.interTxSpaceNanos());
    assertEquals(600 * MS, p.inflightTimeoutNanos());
    assertEquals(250 * MS, p.maxPeerClaimDelayNanos());
    assertEquals(20, p.txFastPeers());
    assertEquals(500 * MS, p.txSlowCadenceNanos());
    assertEquals(0.2, p.txSlowJitter());
    assertEquals(293_000 * MS, p.txTierRotationNanos());
    assertEquals(1.0, p.txSourceRate());
    assertEquals(10_000 * MS, p.txSourceWindowNanos());
    assertEquals(60_000 * MS, p.initDelayNanos(), "defaultTxSubmissionInitDelay = 60");
    assertEquals(10, p.txIdsPerRequest());
  }

  @Test
  void anInsanePolicyIsRefusedLikeSaneTxDecisionPolicy() {
    TxInboundV2Policy d = TxInboundV2Policy.defaults();
    assertThrows(
        IllegalArgumentException.class,
        () -> new TxInboundV2Policy(0, 10, 1, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 0, 1, 0),
        "maxNumTxIdsToRequest 0");
    assertThrows(
        IllegalArgumentException.class,
        () -> new TxInboundV2Policy(10, 10, 1, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1.0, 1, 0, 1, 0),
        "jitter 1 would open the slow gate on some draws");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new TxInboundV2Policy(
                10,
                10,
                1,
                2,
                0,
                0,
                0,
                0,
                d.interTxSpaceNanos(),
                d.interTxSpaceNanos() - 1,
                0,
                0,
                0,
                0,
                1,
                0,
                1,
                0),
        "inflightTimeout below interTxSpace");
  }

  // ----- tiers -------------------------------------------------------------------------------

  @Test
  void localRootsAreFastAndTheSaltedOrderKeepsTwentyFast() {
    TxInboundV2Registry r = registry(TxInboundV2Policy.defaults(), Set.of("out root:1"));
    TxInboundV2Registry.Peer root = r.join("out root:1");
    List<TxInboundV2Registry.Peer> others = new ArrayList<>();
    for (int i = 0; i < 21; i++) {
      others.add(r.join("in 10.0.0." + i + ":5000"));
    }
    assertEquals(TxInboundV2Tiers.Tier.FAST, r.effectiveTier(root));
    long fast =
        others.stream().filter(p -> r.effectiveTier(p) == TxInboundV2Tiers.Tier.FAST).count();
    assertEquals(20, fast, "txFastPeers = 20 of the non-root peers");
    assertEquals(new TxInboundV2Registry.Census(1, 20, 0, 1), r.census());

    // a departure moves the next peer up at once
    TxInboundV2Registry.Peer leaver =
        others.stream()
            .filter(p -> r.effectiveTier(p) == TxInboundV2Tiers.Tier.FAST)
            .findFirst()
            .orElseThrow();
    leaver.close();
    assertEquals(new TxInboundV2Registry.Census(1, 20, 0, 0), r.census());
  }

  @Test
  void aSlowPeerWaitsTheJitteredCadenceBetweenTxIdRequestsAndAFastPeerDoesNot() {
    TxInboundV2Registry r = registry(policy(0, 1), Set.of("out root:1"));
    TxInboundV2Registry.Peer slow = r.join("in 1.2.3.4:5");
    TxInboundV2Registry.Peer root = r.join("out root:1");
    assertEquals(TxInboundV2Tiers.Tier.SLOW, r.effectiveTier(slow));
    assertEquals(0, r.gateWaitNanos(slow), "no gate before the first request");
    for (int i = 0; i < 50; i++) {
      r.noteTxIdRequest(slow);
      long wait = r.gateWaitNanos(slow);
      assertTrue(wait >= 400 * MS && wait <= 600 * MS, "0.5 s ± 20 %: " + wait);
      advance(wait);
      assertEquals(0, r.gateWaitNanos(slow), "the gate opens at its deadline");
    }
    r.noteTxIdRequest(root);
    assertEquals(0, r.gateWaitNanos(root), "a local root is never gated");
  }

  @Test
  void aSlowPeerDeliveringNovelTxsBecomesASourceAndFastWhileItLasts() {
    TxInboundV2Registry r = registry(policy(0, 1), Set.of());
    TxInboundV2Registry.Peer p = r.join("in 1.2.3.4:5");
    assertEquals(10, TxInboundV2Tiers.sourceCount(r.policy()), "1 tx/s over 10 s");
    r.recordAccepted(p, 9);
    assertEquals(TxInboundV2Tiers.Tier.SLOW, r.effectiveTier(p), "9 of 10 is not yet a source");
    r.recordAccepted(p, 1);
    assertEquals(TxInboundV2Tiers.Tier.FAST, r.effectiveTier(p), "10 inside the window");
    advance(10_000 * MS + 1);
    assertEquals(TxInboundV2Tiers.Tier.SLOW, r.effectiveTier(p), "the oldest left the window");
  }

  @Test
  void aCoinFastPeerDoesNotMakeItselfASource() {
    TxInboundV2Registry r = registry(policy(20, 1), Set.of());
    TxInboundV2Registry.Peer p = r.join("in 1.2.3.4:5");
    r.recordAccepted(p, 10);
    assertEquals(new TxInboundV2Registry.Census(0, 1, 0, 0), r.census());
  }

  @Test
  void tierHelpersMatchUpstream() {
    TxInboundV2Policy d = TxInboundV2Policy.defaults();
    assertEquals(400 * MS, TxInboundV2Tiers.slowWaitNanos(d, 0.0));
    assertEquals(500 * MS, TxInboundV2Tiers.slowWaitNanos(d, 0.5));
    assertTrue(TxInboundV2Tiers.slowWaitNanos(d, 0.999999) < 600 * MS);
    long seed = 12345;
    for (int i = 0; i < 1000; i++) {
      TxInboundV2Tiers.Draw draw = TxInboundV2Tiers.nextJitter(seed);
      assertTrue(draw.u() >= 0 && draw.u() < 1);
      assertEquals(draw, TxInboundV2Tiers.nextJitter(seed), "a function of the seed");
      seed = draw.nextSeed();
    }
    List<TxInboundV2Tiers.Ranked> peers = new ArrayList<>();
    for (int i = 0; i < 30; i++) {
      peers.add(new TxInboundV2Tiers.Ranked("p" + i, i));
    }
    assertEquals(20, TxInboundV2Tiers.orderFast(20, 1, peers).size());
    assertEquals(3, TxInboundV2Tiers.orderFast(20, 1, peers.subList(0, 3)).size());
    assertEquals(0, TxInboundV2Tiers.orderFast(0, 1, peers).size());
    assertFalse(
        TxInboundV2Tiers.orderFast(5, 1, peers).equals(TxInboundV2Tiers.orderFast(5, 2, peers)),
        "a new salt reorders the fast tier");
  }

  // ----- the tx table ------------------------------------------------------------------------

  @Test
  void theFirstAdvertiserClaimsAndASecondWaitsOutTheLeaseThenJoinsUpToTheCap() {
    TxInboundV2Registry r = registry();
    TxInboundV2Registry.Peer a = r.join("a");
    TxInboundV2Registry.Peer b = r.join("b");
    TxInboundV2Registry.Peer c = r.join("c");
    var x = id(1);
    assertEquals(List.of(x), r.advertise(a, List.of(x), t -> false));
    assertEquals(List.of(x), r.claim(a, List.of(x), List.of()));
    r.advertise(b, List.of(x), t -> false);
    r.advertise(c, List.of(x), t -> false);
    assertEquals(List.of(), r.claim(b, List.of(x), List.of()), "inside a's 250 ms lease");
    advance(250 * MS);
    assertEquals(List.of(x), r.claim(b, List.of(x), List.of()), "multiplicity 2: b joins");
    assertEquals(List.of(), r.claim(c, List.of(x), List.of()), "the cap binds");
    assertFalse(r.ackable(c, key(x)), "c must not acknowledge an unresolved txid");
  }

  @Test
  void aLeaseHeldPastTheInflightTimeoutRaisesTheCapForAThirdPeer() {
    TxInboundV2Registry r = registry();
    TxInboundV2Registry.Peer a = r.join("a");
    TxInboundV2Registry.Peer b = r.join("b");
    TxInboundV2Registry.Peer c = r.join("c");
    var x = id(1);
    r.advertise(a, List.of(x), t -> false);
    r.claim(a, List.of(x), List.of());
    r.advertise(b, List.of(x), t -> false);
    r.advertise(c, List.of(x), t -> false);
    advance(250 * MS);
    r.claim(b, List.of(x), List.of()); // b's lease now: until +500 ms
    assertEquals(TxInboundV2Registry.Delivery.BUFFERED, r.deliver(b, key(x), false));
    advance(599 * MS);
    assertEquals(List.of(), r.claim(b, List.of(), List.of(key(x))), "b's bump: not yet due");
    assertEquals(List.of(), r.claim(c, List.of(x), List.of()), "not yet stuck");
    advance(1 * MS);
    // b holds the body but cannot submit (say, behind an earlier txid): its own bump lets c in
    assertEquals(List.of(), r.claim(b, List.of(), List.of(key(x))));
    assertEquals(List.of(x), r.claim(c, List.of(x), List.of()), "cap 2 → 3 after 600 ms");
  }

  @Test
  void anOmittedBodyReleasesTheLeaseAtOnce() {
    TxInboundV2Registry r = registry();
    TxInboundV2Registry.Peer a = r.join("a");
    TxInboundV2Registry.Peer b = r.join("b");
    var x = id(1);
    r.advertise(a, List.of(x), t -> false);
    r.claim(a, List.of(x), List.of());
    r.advertise(b, List.of(x), t -> false);
    long gen = r.generation();
    r.omit(a, key(x));
    assertTrue(r.generation() > gen, "a released lease wakes the other advertisers");
    assertTrue(r.ackable(a, key(x)), "a is done with it");
    assertEquals(List.of(x), r.claim(b, List.of(x), List.of()), "no lease wait any more");
  }

  @Test
  void anOmittedTxCanBeReannouncedAndRefetchedByTheSamePeer() {
    // W50 (network#5490): an omission (the tx left the peer's mempool between announce and
    // request) must not become a permanent suppression — when the peer re-announces the txid,
    // the same peer can claim it again.
    TxInboundV2Registry r = registry();
    TxInboundV2Registry.Peer a = r.join("a");
    var x = id(1);
    assertEquals(List.of(x), r.advertise(a, List.of(x), t -> false));
    assertEquals(List.of(x), r.claim(a, List.of(x), List.of()));
    r.omit(a, key(x)); // body omitted: lease released, attempt dropped
    advance(250 * MS);
    assertEquals(
        List.of(x),
        r.advertise(a, List.of(x), t -> false),
        "a re-announcement after omission is active again, not suppressed");
    assertEquals(
        List.of(x), r.claim(a, List.of(x), List.of()), "and claimable by the same peer again");
  }

  @Test
  void anAcceptedTxIsRetainedSoLaterAdvertisersNeitherFetchNorWait() {
    TxInboundV2Registry r = registry();
    TxInboundV2Registry.Peer a = r.join("a");
    TxInboundV2Registry.Peer b = r.join("b");
    var x = id(1);
    r.advertise(a, List.of(x), t -> false);
    r.claim(a, List.of(x), List.of());
    r.advertise(b, List.of(x), t -> false);
    assertFalse(r.ackable(b, key(x)));
    assertEquals(TxInboundV2Registry.Delivery.BUFFERED, r.deliver(a, key(x), false));
    assertTrue(r.markSubmitting(a, key(x)));
    assertFalse(r.markSubmitting(b, key(x)), "only one peer submits a txid");
    r.submitted(a, key(x), true);
    assertTrue(r.ackable(b, key(x)), "resolved elsewhere: b acknowledges without fetching");
    TxInboundV2Registry.Peer c = r.join("c");
    assertEquals(List.of(), r.advertise(c, List.of(x), t -> false), "retained: not fetched");
    advance(2_000 * MS + 1);
    assertEquals(List.of(x), r.advertise(c, List.of(x), t -> false), "retention expired");
  }

  @Test
  void aRejectedTxStaysClaimableForItsOtherAdvertisers() {
    TxInboundV2Registry r = registry();
    TxInboundV2Registry.Peer a = r.join("a");
    TxInboundV2Registry.Peer b = r.join("b");
    var x = id(1);
    r.advertise(a, List.of(x), t -> false);
    r.claim(a, List.of(x), List.of());
    r.advertise(b, List.of(x), t -> false);
    r.deliver(a, key(x), false);
    r.markSubmitting(a, key(x));
    r.submitted(a, key(x), false);
    assertTrue(r.ackable(a, key(x)), "a is done with it");
    assertFalse(r.ackable(b, key(x)), "still unresolved for b");
    assertEquals(List.of(x), r.claim(b, List.of(x), List.of()), "the lease was released");
  }

  @Test
  void aTxIdInTheMempoolIsResolvedAndRetained() {
    TxInboundV2Registry r = registry();
    TxInboundV2Registry.Peer a = r.join("a");
    var x = id(1);
    assertEquals(List.of(), r.advertise(a, List.of(x), t -> true));
    assertTrue(r.isRetained(x.txId()));
    assertEquals(0, r.activeEntries());
  }

  @Test
  void aTxIdAnnouncedTwiceIsOneEntryClaimedOnce() {
    TxInboundV2Registry r = registry();
    TxInboundV2Registry.Peer a = r.join("a");
    var x = id(1);
    assertEquals(List.of(x), r.advertise(a, List.of(x, x), t -> false));
    assertEquals(List.of(x), r.claim(a, List.of(x, x), List.of()));
  }

  @Test
  void theByteBudgetIsSoftByOneTx() {
    TxInboundV2Registry r = registry();
    TxInboundV2Registry.Peer a = r.join("a");
    long budget = TxInboundV2Policy.defaults().txsSizeInflightPerPeer();
    var big = id(1, budget + 1);
    var small = id(2, 10);
    r.advertise(a, List.of(big, small), t -> false);
    assertEquals(
        List.of(big), r.claim(a, List.of(big, small), List.of()), "the first tx always fits");
    var y = id(3, budget - 100);
    var z = id(4, 200);
    TxInboundV2Registry.Peer b = r.join("b");
    r.advertise(b, List.of(y, z), t -> false);
    assertEquals(List.of(y), r.claim(b, List.of(y, z), List.of()), "stop at the first overflow");
  }

  @Test
  void rejectionsDelayAPeersClaimsAndAcceptsForgiveThem() {
    TxInboundV2Registry r = registry();
    TxInboundV2Registry.Peer a = r.join("a");
    r.applyEvents(a, 0, 100);
    long delay = r.claimDelayNanos(a, clock.get());
    assertTrue(delay >= 10 * MS && delay <= 250 * MS, "score 100 of 900: " + delay);
    var x = id(1);
    r.advertise(a, List.of(x), t -> false);
    assertEquals(List.of(), r.claim(a, List.of(x), List.of()), "a fresh entry waits the delay");
    advance(delay);
    assertEquals(List.of(x), r.claim(a, List.of(x), List.of()));
    r.applyEvents(a, 34, 0);
    assertEquals(0, r.score(a), 1e-9, "34 accepts × 3 forgive 100");
  }

  @Test
  void aLeavingPeerReleasesItsClaimsAndItsEntriesAreCollected() {
    TxInboundV2Registry r = registry();
    TxInboundV2Registry.Peer a = r.join("a");
    TxInboundV2Registry.Peer b = r.join("b");
    var x = id(1);
    var y = id(2);
    r.advertise(a, List.of(x, y), t -> false);
    r.claim(a, List.of(x, y), List.of());
    r.advertise(b, List.of(x), t -> false);
    a.close();
    assertEquals(1, r.activeEntries(), "y had no other advertiser");
    assertEquals(List.of(x), r.claim(b, List.of(x), List.of()), "a's lease went with it");
    assertEquals(1, r.livePeers());
    b.close();
    assertEquals(0, r.activeEntries());
  }

  private static TxInboundV2Policy withBatchCap(TxInboundV2Policy d, long perBatch) {
    return new TxInboundV2Policy(
        d.maxNumTxIdsToRequest(),
        d.maxUnacknowledgedTxIds(),
        d.txsSizeInflightPerPeer(),
        d.txInflightMultiplicity(),
        d.bufferedTxsMinLifetimeNanos(),
        d.scoreRate(),
        d.scoreMax(),
        d.scoreAcceptDecrement(),
        d.interTxSpaceNanos(),
        d.inflightTimeoutNanos(),
        d.maxPeerClaimDelayNanos(),
        d.txFastPeers(),
        d.txSlowCadenceNanos(),
        d.txSlowJitter(),
        d.txTierRotationNanos(),
        d.txSourceRate(),
        d.txSourceWindowNanos(),
        d.initDelayNanos(),
        perBatch);
  }

  // CN174 (-) and regression: one request never claims past txsSizePerBatch, except its first tx.
  @Test
  void cn174_aBatchStopsAtTheHardPerBatchCap() {
    TxInboundV2Registry r = registry(withBatchCap(TxInboundV2Policy.defaults(), 700), Set.of());
    TxInboundV2Registry.Peer a = r.join("a");
    var x = id(1, 300);
    var y = id(2, 300);
    var z = id(3, 300);
    r.advertise(a, List.of(x, y, z), t -> false);
    assertEquals(List.of(x, y), r.claim(a, List.of(x, y, z), List.of()), "900 B > the 700 B cap");
  }

  // CN174: the first tx of a batch is allowed even when it alone exceeds the cap.
  @Test
  void cn174_theFirstTxIsAllowedEvenAboveTheCap() {
    TxInboundV2Registry r = registry(withBatchCap(TxInboundV2Policy.defaults(), 100), Set.of());
    TxInboundV2Registry.Peer a = r.join("a");
    var x = id(1, 300);
    var y = id(2, 50);
    r.advertise(a, List.of(x, y), t -> false);
    assertEquals(List.of(x), r.claim(a, List.of(x, y), List.of()));
  }

  // CN174 (+): the default cap leaves the default window untouched.
  @Test
  void cn174_defaultCapDoesNotBindTheDefaultWindow() {
    assertEquals(2_449_997L, TxInboundV2Policy.defaults().txsSizePerBatch());
    TxInboundV2Registry r = registry();
    TxInboundV2Registry.Peer a = r.join("a");
    List<TxSubmission2Message.TxIdAndSize> ids = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      ids.add(id(i, 300));
    }
    r.advertise(a, ids, t -> false);
    assertEquals(ids, r.claim(a, ids, List.of()));
  }

  /** x raised to cap 3 by a stuck lease, then a, b and c give up their attempts without acking. */
  private void raiseCapAndAbandon(
      TxInboundV2Registry r,
      TxInboundV2Registry.Peer a,
      TxInboundV2Registry.Peer b,
      TxInboundV2Registry.Peer c,
      TxSubmission2Message.TxIdAndSize x) {
    r.advertise(a, List.of(x), t -> false);
    r.claim(a, List.of(x), List.of());
    r.advertise(b, List.of(x), t -> false);
    r.advertise(c, List.of(x), t -> false);
    advance(250 * MS);
    r.claim(b, List.of(x), List.of());
    r.deliver(b, key(x), false);
    advance(600 * MS);
    r.claim(b, List.of(), List.of(key(x)));
    assertEquals(List.of(x), r.claim(c, List.of(x), List.of()), "cap 2 -> 3");
    r.abandon(a, key(x));
    r.abandon(b, key(x));
    r.abandon(c, key(x));
  }

  private int claimsByThreeFreshPeers(TxInboundV2Registry r, TxSubmission2Message.TxIdAndSize x) {
    TxInboundV2Registry.Peer d = r.join("d");
    TxInboundV2Registry.Peer e = r.join("e");
    TxInboundV2Registry.Peer f = r.join("f");
    r.advertise(d, List.of(x), t -> false);
    r.advertise(e, List.of(x), t -> false);
    r.advertise(f, List.of(x), t -> false);
    int claimed = r.claim(d, List.of(x), List.of()).size();
    advance(250 * MS);
    claimed += r.claim(e, List.of(x), List.of()).size();
    advance(250 * MS);
    claimed += r.claim(f, List.of(x), List.of()).size();
    return claimed;
  }

  // CN176 (-) and regression: while a peer still holds the txid unacknowledged, its entry (with the
  // raised cap 3) outlives the moment nobody advertises or attempts it.
  @Test
  void cn176_theEntryOutlivesItsAdvertisersWhileAcksArePending() {
    TxInboundV2Registry r = registry();
    var a = r.join("a");
    var b = r.join("b");
    var c = r.join("c");
    var x = id(1);
    raiseCapAndAbandon(r, a, b, c, x);
    assertEquals(3, claimsByThreeFreshPeers(r, x), "the retained entry keeps cap 3");
  }

  // CN176 (+): once every holder acknowledges, the entry is dropped and a re-advertisement starts
  // again at cap 2.
  @Test
  void cn176_afterTheAcksTheEntryIsGoneAndTheCapIsBackToTwo() {
    TxInboundV2Registry r = registry();
    var a = r.join("a");
    var b = r.join("b");
    var c = r.join("c");
    var x = id(1);
    raiseCapAndAbandon(r, a, b, c, x);
    r.unadvertise(a, List.of(key(x)));
    r.unadvertise(b, List.of(key(x)));
    r.unadvertise(c, List.of(key(x)));
    assertEquals(2, claimsByThreeFreshPeers(r, x));
  }
}
