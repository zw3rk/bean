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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The node budget's schedule, driven one step at a time with an injected clock: strict tier order
 * under saturation, the fast path, bean's local-root express, the floor, the slice, re-ranking at
 * the grant, and a queued request failing fast when its connection closes.
 */
final class EgressBudgetTest {

  private static final long MS = TimeUnit.MILLISECONDS.toNanos(1);

  /** 1000 B/s, a 1000 B bucket, no slice, floor or rotation, express as given. */
  private static EgressBudget.Config plain(boolean express) {
    return new EgressBudget.Config(1000, 1000, 0, 0, 0, express, 7L);
  }

  private static EgressRule mutable(AtomicReference<EgressTier> tier) {
    return new EgressRule() {
      @Override
      public EgressTier tierAt(long nowNanos) {
        return tier.get();
      }

      @Override
      public void charge(long nowNanos, int protocolId, int bytes) {}
    };
  }

  @Test
  void strictTierOrderUnderSaturation() {
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    EgressBudget b = new EgressBudget(plain(false), clock::get);
    // the first request takes the full bucket on the fast path: the budget is now saturated
    assertNull(b.queueForTest(b.register(EgressRule.fixed(EgressTier.REST)), 3, 1000));
    // queue worst first, so arrival order is the reverse of the tier order
    Map<String, Object> queued = new LinkedHashMap<>();
    queued.put("unranked", b.queueForTest(b.register(null), 3, 100));
    queued.put("rest", b.queueForTest(b.register(EgressRule.fixed(EgressTier.REST)), 3, 100));
    queued.put(
        "stranger", b.queueForTest(b.register(EgressRule.fixed(EgressTier.STRANGER)), 3, 100));
    queued.put("pool", b.queueForTest(b.register(EgressRule.fixed(EgressTier.POOL)), 3, 100));
    queued.put("partner", b.queueForTest(b.register(EgressRule.fixed(EgressTier.PARTNER)), 3, 100));
    queued.put(
        "localRoot", b.queueForTest(b.register(EgressRule.fixed(EgressTier.LOCAL_ROOT)), 3, 100));
    queued.values().forEach(w -> assertNotNull(w));
    List<String> served = new ArrayList<>();
    for (int round = 0; round < 6; round++) {
      // nothing is served before the bytes are there
      for (Map.Entry<String, Object> e : queued.entrySet()) {
        if (!served.contains(e.getKey())) {
          assertFalse(b.attemptForTest(e.getValue()), e.getKey() + " served early");
        }
      }
      clock.addAndGet(100 * MS); // exactly one request's 100 bytes refill
      // every waiter tries, worst first: only the head of the cascade is served
      int grantedThisRound = 0;
      for (Map.Entry<String, Object> e : queued.entrySet()) {
        if (!served.contains(e.getKey()) && b.attemptForTest(e.getValue())) {
          served.add(e.getKey());
          grantedThisRound++;
        }
      }
      assertEquals(1, grantedThisRound, "one grant per refill, round " + round);
    }
    assertEquals(List.of("localRoot", "partner", "pool", "stranger", "rest", "unranked"), served);
    assertEquals(0, b.queuedForTest());
  }

  @Test
  void theFastPathServesAnyTierWhenNobodyWaits() {
    AtomicLong clock = new AtomicLong(0);
    EgressBudget b = new EgressBudget(plain(false), clock::get);
    // "served only when the budget idles": a rest peer with nobody queued and tokens there
    assertNull(b.queueForTest(b.register(EgressRule.fixed(EgressTier.REST)), 3, 400));
    assertNull(b.queueForTest(b.register(null), 3, 400));
    // a third finds the bucket short and queues
    assertNotNull(b.queueForTest(b.register(EgressRule.fixed(EgressTier.REST)), 3, 400));
  }

  @Test
  void localRootExpressDoesNotWaitWhileTheDebtIsSmallAndIsCharged() {
    AtomicLong clock = new AtomicLong(0);
    EgressBudget b = new EgressBudget(plain(true), clock::get);
    EgressBudget.Connection rest = b.register(EgressRule.fixed(EgressTier.REST));
    assertNull(b.queueForTest(rest, 3, 1000)); // saturate
    Object waiting = b.queueForTest(rest, 3, 500);
    assertNotNull(waiting);
    EgressBudget.Connection lr = b.register(EgressRule.fixed(EgressTier.LOCAL_ROOT));
    // our own block to our relay with the bucket empty and a peer queued: on credit, at once,
    // up to the debt bound of EXPRESS_MAX_DEBT_CAPACITIES buckets (4000 B here)
    for (int i = 0; i < EgressBudget.EXPRESS_MAX_DEBT_CAPACITIES; i++) {
      assertNull(b.queueForTest(lr, 3, 1000), "express request " + i + " queued");
    }
    EgressBudget.Stats s = b.stats();
    assertEquals(4000, s.expressBytes());
    assertEquals(-4000.0, s.level(), 1e-6, "the express bytes are charged to the budget");
    // the queued rest peer now waits for that debt to be repaid
    clock.addAndGet(4_000 * MS);
    assertFalse(b.attemptForTest(waiting));
  }

  @Test
  void expressDebtIsBoundedBeyondItALocalRootQueuesAtTheHead() {
    // review probe P1: a local root pulling at 4x the budget for 10 s left an unbounded debt; a
    // rest peer's keep-alive reply then waited 30 s after the burst ended
    AtomicLong clock = new AtomicLong(0);
    EgressBudget b = new EgressBudget(plain(true), clock::get);
    EgressBudget.Connection lr = b.register(EgressRule.fixed(EgressTier.LOCAL_ROOT));
    List<Object> queued = new ArrayList<>();
    double lowest = 0;
    for (int sec = 0; sec < 10; sec++) {
      for (int i = 0; i < 4; i++) {
        queued.removeIf(b::attemptForTest);
        Object w = b.queueForTest(lr, 3, 1000);
        if (w != null) {
          queued.add(w);
        }
        lowest = Math.min(lowest, b.stats().level());
      }
      clock.addAndGet(1000 * MS);
    }
    assertFalse(queued.isEmpty(), "past the bound a local root queues, as upstream");
    double bound = -(double) EgressBudget.EXPRESS_MAX_DEBT_CAPACITIES * 1000;
    assertTrue(lowest >= bound, "debt " + lowest + " passed the bound " + bound);
    // the burst ends: its queued local-root requests are still served first, at the head; the rest
    // peer's keep-alive reply behind them goes within the keep-alive bound, never the 30 s the
    // unbounded debt cost
    EgressBudget.Connection rest = b.register(EgressRule.fixed(EgressTier.REST));
    Object ka = b.queueForTest(rest, MiniProtocolId.KEEP_ALIVE.number(), 20);
    long waitedMs = 0;
    while (ka != null && !b.attemptForTest(ka)) {
      queued.removeIf(b::attemptForTest);
      clock.addAndGet(100 * MS);
      waitedMs += 100;
      assertTrue(waitedMs <= 100_000, "the keep-alive reply never went");
    }
    assertTrue(waitedMs <= 10_000, "keep-alive waited " + waitedMs + " ms after the burst");
  }

  @Test
  void aKeepAliveReplyNeverWaitsPastItsBound() {
    AtomicLong clock = new AtomicLong(0);
    EgressBudget b = new EgressBudget(plain(false), clock::get);
    EgressBudget.Connection rest = b.register(EgressRule.fixed(EgressTier.REST));
    rest.chargeDirect(100_000); // 100 s of our own debt at 1000 B/s
    Object ka = b.queueForTest(rest, MiniProtocolId.KEEP_ALIVE.number(), 20);
    Object bf = b.queueForTest(rest, MiniProtocolId.BLOCK_FETCH.number(), 20);
    assertNotNull(ka);
    clock.addAndGet(EgressBudget.KEEP_ALIVE_MAX_WAIT_NANOS - MS);
    assertFalse(b.attemptForTest(ka), "inside the bound it waits like any reply");
    clock.addAndGet(MS);
    assertTrue(b.attemptForTest(ka), "at the bound it goes on credit");
    assertFalse(b.attemptForTest(bf), "only keep-alive is bounded");
    assertEquals(20, b.stats().keepAliveBoundBytes());
    // the peer's keep-alive client waits 60 s for the reply (KeepAlive/Codec.hs:115)
    assertTrue(EgressBudget.KEEP_ALIVE_MAX_WAIT_NANOS < TimeUnit.SECONDS.toNanos(60));
  }

  @Test
  void theFastPathNeverJumpsAQueuedRequest() {
    AtomicLong clock = new AtomicLong(0);
    EgressBudget b = new EgressBudget(plain(false), clock::get);
    assertNull(b.queueForTest(b.register(EgressRule.fixed(EgressTier.REST)), 3, 1000));
    Object first = b.queueForTest(b.register(EgressRule.fixed(EgressTier.REST)), 3, 500);
    assertNotNull(first);
    clock.addAndGet(600 * MS); // the bytes for first are there; first has not asked yet
    Object newcomer = b.queueForTest(b.register(EgressRule.fixed(EgressTier.REST)), 3, 500);
    assertNotNull(newcomer, "a newcomer queues behind a waiter even with the tokens there");
    assertTrue(b.attemptForTest(first));
    assertFalse(b.attemptForTest(newcomer));
  }

  @Test
  void withoutExpressALocalRootQueuesAtTheHeadAsUpstream() {
    AtomicLong clock = new AtomicLong(0);
    EgressBudget b = new EgressBudget(plain(false), clock::get);
    EgressBudget.Connection rest = b.register(EgressRule.fixed(EgressTier.REST));
    assertNull(b.queueForTest(rest, 3, 1000));
    Object restWaiting = b.queueForTest(rest, 3, 100);
    EgressBudget.Connection lr = b.register(EgressRule.fixed(EgressTier.LOCAL_ROOT));
    Object lrWaiting = b.queueForTest(lr, 3, 100);
    assertNotNull(lrWaiting, "upstream: a local root waits for tokens");
    clock.addAndGet(50 * MS);
    assertFalse(b.attemptForTest(lrWaiting), "50 bytes short: the head waits for its tokens");
    clock.addAndGet(50 * MS);
    assertFalse(b.attemptForTest(restWaiting), "the earlier rest request is behind the local root");
    assertTrue(b.attemptForTest(lrWaiting), "the head is served once its bytes are there");
    assertFalse(b.attemptForTest(restWaiting), "and its bytes are gone");
    clock.addAndGet(100 * MS);
    assertTrue(b.attemptForTest(restWaiting));
    assertEquals(0, b.stats().expressBytes(), "nothing went on express credit");
    // a second local-root request with the bucket refilled takes the fast path, never debt
    clock.addAndGet(1000 * MS);
    assertNull(b.queueForTest(lr, 3, 1000));
    assertEquals(0.0, b.stats().level(), 1e-6);
  }

  @Test
  void theFloorServesACreditedTierTheStrictOrderDoesNotReach() {
    AtomicLong clock = new AtomicLong(0);
    // 10% floor: 100 B/s in its own 1000 B bucket, full at start
    EgressBudget b =
        new EgressBudget(new EgressBudget.Config(1000, 1000, 0, 10, 0, false, 7L), clock::get);
    EgressBudget.Connection lr = b.register(EgressRule.fixed(EgressTier.LOCAL_ROOT));
    assertNull(b.queueForTest(lr, 3, 1000)); // saturate
    Object lrWaiting = b.queueForTest(lr, 3, 1000); // the head, waiting a whole second
    Object stranger = b.queueForTest(b.register(EgressRule.fixed(EgressTier.STRANGER)), 3, 50);
    Object rest = b.queueForTest(b.register(EgressRule.fixed(EgressTier.REST)), 3, 50);
    // the stranger has credit and is the floor's pick: served now, ahead of the waiting head
    assertTrue(b.attemptForTest(stranger));
    // the rest has no class at the floor: it waits for what the cascade leaves
    assertFalse(b.attemptForTest(rest));
    EgressBudget.Stats s = b.stats();
    assertEquals(50, s.tierFloorBytes()[EgressTier.STRANGER.number()]);
    // the floor redistributes the budget: its grant was charged to the budget on credit
    assertTrue(s.level() < 0, "the floor grant is charged to the budget: " + s.level());
    assertFalse(b.attemptForTest(lrWaiting));
  }

  @Test
  void theFloorSharesBytesAcrossClasses() {
    EgressBudget.FloorState st = new EgressBudget.FloorState();
    // a class sending large batches does not take the floor from one sending small ones
    st.granted(0, 10_000); // a partner's big batch
    assertTrue(st.startTag(2) < st.startTag(0), "the stranger class starts first next");
    st.granted(2, 100);
    assertTrue(st.startTag(2) < st.startTag(0));
    // an idle class returns at the present, banking nothing
    assertEquals(st.virtual, st.startTag(1));
  }

  @Test
  void theSliceServesTxBodiesFromItsOwnShare() {
    AtomicLong clock = new AtomicLong(0);
    // 15% slice: 150 B/s in its own full 1000 B bucket
    EgressBudget b =
        new EgressBudget(new EgressBudget.Config(1000, 1000, 15, 0, 0, false, 7L), clock::get);
    EgressBudget.Connection c = b.register(EgressRule.fixed(EgressTier.REST));
    assertNull(b.queueForTest(c, 3, 1000)); // the budget is saturated
    assertNotNull(b.queueForTest(c, 3, 100)); // and a scheduled request queued
    // tx bodies a peer pulls still go, from the slice
    assertEquals(0L, c.awaitSlice(4, 800));
    EgressBudget.Stats s = b.stats();
    assertEquals(800, s.sliceBytes());
    assertEquals(0, s.sliceBorrowedBytes(), "the budget is not idle: nothing borrowed");
  }

  @Test
  void theDirectLaneIsTakenOnCredit() {
    AtomicLong clock = new AtomicLong(0);
    EgressBudget b = new EgressBudget(plain(false), clock::get);
    EgressBudget.Connection c = b.register(EgressRule.fixed(EgressTier.REST));
    c.chargeDirect(3000); // our own requests: never waiting, the budget repays
    EgressBudget.Stats s = b.stats();
    assertEquals(3000, s.directBytes());
    assertTrue(s.level() < -1000);
    assertNotNull(b.queueForTest(c, 3, 100), "what we serve now waits for that debt");
  }

  @Test
  void aSpentCreditMovesTheRequestBeforeItIsServed() {
    AtomicLong clock = new AtomicLong(0);
    EgressBudget b = new EgressBudget(plain(false), clock::get);
    assertNull(b.queueForTest(b.register(EgressRule.fixed(EgressTier.REST)), 3, 1000));
    Object rest = b.queueForTest(b.register(EgressRule.fixed(EgressTier.REST)), 3, 100);
    AtomicReference<EgressTier> tier = new AtomicReference<>(EgressTier.STRANGER);
    Object stranger = b.queueForTest(b.register(mutable(tier)), 3, 100);
    // the stranger's credit runs out while it waits: at the grant it is asked again, finds rest,
    // and queues behind the rest peer that was there first
    tier.set(EgressTier.REST);
    clock.addAndGet(100 * MS);
    assertFalse(b.attemptForTest(stranger));
    assertEquals(EgressTier.REST.number(), b.queuedTierForTest(stranger));
    assertTrue(b.attemptForTest(rest));
  }

  @Test
  void aWaitingRequestIsReRankedAtTheRefresh() {
    AtomicLong clock = new AtomicLong(0);
    EgressBudget b = new EgressBudget(plain(false), clock::get);
    assertNull(b.queueForTest(b.register(EgressRule.fixed(EgressTier.REST)), 3, 1000));
    AtomicReference<EgressTier> tier = new AtomicReference<>(EgressTier.REST);
    Object w = b.queueForTest(b.register(mutable(tier)), 3, 100_000);
    tier.set(EgressTier.STRANGER); // e.g. its stranger lock expired and the bucket filled
    clock.addAndGet(EgressBudget.TIER_REFRESH_NANOS);
    b.attemptForTest(w);
    assertEquals(EgressTier.STRANGER.number(), b.queuedTierForTest(w));
  }

  @Test
  void rotationDealsPlacesWithinTiersOnly() {
    long period = EgressBudget.DEFAULT_ROTATION_PERIOD_NANOS;
    for (long bearer = 0; bearer < 50; bearer++) {
      for (EgressTier t : EgressTier.values()) {
        long r = EgressBudget.queueRank(t.number(), bearer, 5 * period, 42L, period);
        assertEquals(t.number(), r >>> 24, "the tier stays in the top byte");
        if (t == EgressTier.LOCAL_ROOT || t == EgressTier.REST) {
          assertEquals(t.number() << 24, r, "local roots and the rest take turns");
        }
      }
    }
    // a new period re-deals
    boolean moved = false;
    for (long bearer = 0; bearer < 50 && !moved; bearer++) {
      moved =
          EgressBudget.queueRank(2, bearer, 0, 42L, period)
              != EgressBudget.queueRank(2, bearer, period, 42L, period);
    }
    assertTrue(moved);
    // no rotation: FIFO within a tier
    assertEquals(2L << 24, EgressBudget.queueRank(2, 9, 123, 42L, 0));
  }

  @Test
  @Timeout(10)
  void aQueuedWriterFailsFastWhenItsConnectionCloses() throws Exception {
    AtomicLong clock = new AtomicLong(0); // never advances: the request can never be granted
    EgressBudget b = new EgressBudget(plain(false), clock::get);
    EgressBudget.Connection c = b.register(EgressRule.fixed(EgressTier.REST));
    assertNull(b.queueForTest(c, 3, 1000));
    AtomicReference<Throwable> failed = new AtomicReference<>();
    Thread t =
        new Thread(
            () -> {
              try {
                c.awaitScheduled(3, 500);
              } catch (Throwable e) {
                failed.set(e);
              }
            });
    t.start();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (b.queuedForTest() == 0 && System.nanoTime() < deadline) {
      Thread.sleep(5);
    }
    assertEquals(1, b.queuedForTest());
    c.close();
    t.join(5_000);
    assertFalse(t.isAlive());
    assertTrue(failed.get() instanceof MuxException, String.valueOf(failed.get()));
    assertEquals(0, b.queuedForTest(), "the closed request left the queue");
    assertThrows(MuxException.class, () -> c.awaitScheduled(3, 1));
  }

  @Test
  void tokenBucketArithmetic() {
    EgressBudget.TokenBucket t = new EgressBudget.TokenBucket(1000, 1000, 0);
    assertEquals(1000.0, t.level(0), 1e-9);
    assertTrue(t.tryTake(0, 600));
    assertEquals(400.0, t.level(0), 1e-6);
    assertFalse(t.tryTake(0, 600));
    assertEquals(200 * MS, t.readyAt(0, 600)); // 200 bytes short at 1000 B/s
    // a request over the capacity waits for a full bucket, then goes into debt
    assertEquals(600 * MS, t.readyAt(0, 5000));
    assertTrue(t.tryTake(600 * MS, 5000));
    assertTrue(t.level(600 * MS) < -3999);
  }
}
