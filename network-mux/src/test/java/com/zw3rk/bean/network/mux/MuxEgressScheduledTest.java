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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Scheduled egress through the real {@link Mux#writeSdu} path: our own blocks and EBs to a local
 * root are not delayed behind a saturating flood (bean's express, and upstream's strict order
 * without it), the lanes, and how darwin-2's connections classify.
 */
final class MuxEgressScheduledTest {

  /** Counts the SDUs written; never blocks. */
  private static final class CountingBearer implements MuxBearer {
    final AtomicInteger writes = new AtomicInteger();

    @Override
    public void readFully(byte[] dst, int off, int len) {
      throw new MuxException("egress-only test");
    }

    @Override
    public void writeFully(byte[] src, int off, int len) {
      writes.incrementAndGet();
    }

    @Override
    public void close() {}
  }

  private static final int CHUNK = Mux.MAX_SDU_PAYLOAD;

  /** 200 kB/s, a 16 KiB bucket, no slice, floor or rotation. */
  private static EgressBudget budget(boolean express) {
    return new EgressBudget(new EgressBudget.Config(200_000, 16_384, 0, 0, 0, express, 1L));
  }

  /**
   * A rest peer floods BlockFetch replies (30 × 12 KiB, about 1.9 s at the budget); while it is
   * queued, our forged block (3 SDUs) goes to a local root. Returns how long the block took, and
   * asserts the flood was still running when it was done.
   */
  private static long ownBlockLatencyNanos(EgressBudget b) throws Exception {
    Mux stranger = new Mux(new CountingBearer());
    stranger.egressConnection(b.register(EgressRule.fixed(EgressTier.REST)));
    Mux relay = new Mux(new CountingBearer());
    relay.egressConnection(b.register(EgressRule.fixed(EgressTier.LOCAL_ROOT)));
    byte[] reply = new byte[CHUNK];
    Thread flood =
        new Thread(
            () -> {
              for (int i = 0; i < 30; i++) {
                stranger.writeSdu(MiniProtocolId.BLOCK_FETCH.number(), true, reply, 0, CHUNK);
              }
            },
            "rest-flood");
    flood.start();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (b.queuedForTest() == 0 && System.nanoTime() < deadline) {
      Thread.sleep(1);
    }
    assertEquals(1, b.queuedForTest(), "the flood saturates the budget and queues");
    byte[] block = new byte[3 * CHUNK - 100];
    long t0 = System.nanoTime();
    relay.writeSdu(MiniProtocolId.BLOCK_FETCH.number(), true, block, 0, block.length);
    long took = System.nanoTime() - t0;
    assertTrue(flood.isAlive(), "our block did not wait behind the flood");
    flood.join(TimeUnit.SECONDS.toMillis(15));
    stranger.close();
    relay.close();
    return took;
  }

  @Test
  @Timeout(30)
  void ourOwnBlockToALocalRootIsNotDelayedByTheBudget() throws Exception {
    EgressBudget b = budget(true);
    long took = ownBlockLatencyNanos(b);
    assertTrue(took < TimeUnit.MILLISECONDS.toNanos(150), "express block took " + took + " ns");
    assertTrue(b.stats().expressBytes() >= 3 * CHUNK - 100);
  }

  @Test
  @Timeout(30)
  void withoutExpressALocalRootStillJumpsTheWholeFlood() throws Exception {
    // upstream's semantics: the local root heads the cascade, so it waits only for its own bytes
    // (about 37 kB at 200 kB/s), never for the queued 369 kB of the rest peer
    long took = ownBlockLatencyNanos(budget(false));
    assertTrue(took < TimeUnit.MILLISECONDS.toNanos(1200), "head-of-cascade block took " + took);
  }

  @Test
  @Timeout(30)
  void ourOwnRequestsAndTheHandshakeAreNeverQueued() throws Exception {
    EgressBudget b = budget(false);
    Mux m = new Mux(new CountingBearer());
    m.egressConnection(b.register(EgressRule.fixed(EgressTier.REST)));
    byte[] big = new byte[10 * CHUNK];
    // the direct lane: our ChainSync/BlockFetch requests and our pushed blocks go at once
    long t0 = System.nanoTime();
    for (int i = 0; i < 5; i++) {
      m.writeSdu(MiniProtocolId.BLOCK_FETCH.number(), false, big, 0, big.length);
    }
    m.writeSdu(MiniProtocolId.HANDSHAKE.number(), true, new byte[20], 0, 20);
    assertTrue(System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(1), "the direct lane waited");
    EgressBudget.Stats s = b.stats();
    assertEquals(5L * (big.length + 10 * SduHeader.SIZE), s.directBytes(), "taken on credit");
    assertEquals(0, s.scheduledBytes(), "the handshake never meets the scheduler");
    m.close();
  }

  @Test
  @Timeout(30)
  void unscheduledEgressIsTodaysBehaviour() throws Exception {
    // a policy without a budget (EgressBudgetMbps <= 0, or the override "off") leaves every mux
    // unscheduled: the same 2 MB of responder writes go straight to the bearer
    EgressPolicy off =
        new EgressPolicy(
            null, Set.of(), Set.of(), EgressPolicy.DEFAULT_TENURE_NANOS, System::nanoTime);
    EgressPolicy prev = EgressPolicy.install(off);
    try {
      CountingBearer bearer = new CountingBearer();
      Mux m = new Mux(bearer).attachEgress(InetAddress.getByName("198.51.100.7"), null);
      byte[] big = new byte[160 * CHUNK];
      long t0 = System.nanoTime();
      m.writeSdu(MiniProtocolId.BLOCK_FETCH.number(), true, big, 0, big.length);
      assertTrue(System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(2));
      assertEquals(160, bearer.writes.get());
      m.close();
    } finally {
      EgressPolicy.install(prev);
    }
  }

  @Test
  void darwin2sLinksClassifyAsLocalRootsAndTunnelPeersDoNot() throws Exception {
    // darwin-2 (USAGE.md, darwin2-leios profile): --target leios-node.play.dev.cardano.org:3001,
    // --relay <fly>.zw3rkpool.com:<port> (RelayUpstreamClient dials them), and the public reach
    // arrives through the reverse-SSH tunnel on 127.0.0.1.
    AtomicLong fresh = new AtomicLong();
    EgressCredit credit =
        new EgressCredit(fresh::get, () -> 1000, EgressCredit.DEFAULT_STRANGER_LOCK_NANOS);
    EgressBudget b = budget(true);
    EgressPolicy p =
        new EgressPolicy(
            null,
            b,
            credit,
            EgressPolicy.UNCHARGED_DEMO_WIRE,
            Set.of(),
            Set.of("leios-node.play.dev.cardano.org", "a.zw3rkpool.com"),
            EgressPolicy.DEFAULT_TENURE_NANOS,
            System::nanoTime);
    EgressPolicy prev = EgressPolicy.install(p);
    try {
      InetAddress iog = InetAddress.getByName("203.0.113.30");
      InetAddress fly = InetAddress.getByName("203.0.113.31");
      InetAddress loop = InetAddress.getByName("127.0.0.1");
      Mux upstream =
          new Mux(new CountingBearer()).attachEgress(iog, "leios-node.play.dev.cardano.org");
      Mux relay = new Mux(new CountingBearer()).attachEgress(fly, "A.ZW3RKPOOL.COM");
      Mux tunnelled = new Mux(new CountingBearer()).attachEgress(loop, null);
      long now = System.nanoTime();
      assertEquals(
          EgressCredit.Standing.LOCAL_ROOT,
          p.standing(upstream, iog, "leios-node.play.dev.cardano.org", now));
      assertEquals(
          EgressCredit.Standing.LOCAL_ROOT, p.standing(relay, fly, "a.zw3rkpool.com", now));
      assertEquals(EgressCredit.Standing.OTHER, p.standing(tunnelled, loop, null, now));
      // our EB served to the upstream relay: express, never queued
      upstream.writeSdu(19, true, new byte[3 * CHUNK], 0, 3 * CHUNK);
      relay.writeSdu(MiniProtocolId.BLOCK_FETCH.number(), true, new byte[CHUNK], 0, CHUNK);
      EgressBudget.Stats s = b.stats();
      assertEquals(4L * CHUNK + 4 * SduHeader.SIZE, s.expressBytes());
      assertEquals(4L * CHUNK + 4 * SduHeader.SIZE, s.tierBytes()[EgressTier.LOCAL_ROOT.number()]);
      // a tunnelled peer with no credit ranks rest: it queues and is served once the bytes are
      // there, after the express debt is repaid
      tunnelled.writeSdu(MiniProtocolId.BLOCK_FETCH.number(), true, new byte[100], 0, 100);
      assertEquals(108, b.stats().tierBytes()[EgressTier.REST.number()]);
      upstream.close();
      relay.close();
      tunnelled.close();
    } finally {
      EgressPolicy.install(prev);
    }
  }

  @Test
  void aDuplexPeerHotBothWaysForTheTenureIsAPartner() throws Exception {
    AtomicLong fresh = new AtomicLong();
    EgressCredit credit =
        new EgressCredit(fresh::get, () -> 1000, EgressCredit.DEFAULT_STRANGER_LOCK_NANOS);
    EgressPolicy p =
        new EgressPolicy(
            null,
            budget(true),
            credit,
            EgressPolicy.UNCHARGED_DEMO_WIRE,
            Set.of(),
            Set.of(),
            EgressPolicy.DEFAULT_TENURE_NANOS,
            System::nanoTime);
    InetAddress peer = InetAddress.getByName("198.51.100.40");
    Mux m = new Mux(new CountingBearer());
    long now = System.nanoTime();
    assertEquals(EgressCredit.Standing.OTHER, p.standing(m, peer, null, now));
    long tenure = EgressPolicy.DEFAULT_TENURE_NANOS;
    assertEquals(8100, TimeUnit.NANOSECONDS.toSeconds(tenure), "2·(3300+600)+300 s");
    m.hotHistoryForTest(now - tenure + TimeUnit.SECONDS.toNanos(60), now, now);
    assertEquals(EgressCredit.Standing.OTHER, p.standing(m, peer, null, now), "a minute short");
    m.hotHistoryForTest(now - tenure, now, now);
    assertEquals(EgressCredit.Standing.PARTNER, p.standing(m, peer, null, now));
    // the rule: a partner with own credit ranks partner
    EgressRule r = credit.rule(peer, t -> p.standing(m, peer, null, t), now - tenure, Set.of());
    r.tierAt(now); // the own bucket opened long ago (lock < tenure)
    fresh.addAndGet(100);
    assertEquals(EgressTier.PARTNER, r.tierAt(now));
    m.close();
  }
}
