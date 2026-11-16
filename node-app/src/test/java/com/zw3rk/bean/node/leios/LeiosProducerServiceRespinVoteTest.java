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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/**
 * The {@link LeiosProducerService} <b>respin vote trigger</b> ({@code LeiosVoting.hs} semantics):
 * a committee vote is cast on the producer tick <em>only</em> when (a) bean's currently selected
 * tip IS the announcing RB, (b) the tick lies inside the vote window {@code [announce+3,
 * announce+7]}, (c) the announced EB's closure is held, and (d) this pool has not voted for that
 * RB yet. Plus the {@link LeiosProducerService#certifyFor} one-shot decision: parent-not-announcer
 * ⇒ no cert, gap ≤ 10 ⇒ no cert, closure/quorum missing ⇒ no cert.
 */
final class LeiosProducerServiceRespinVoteTest {

  /** The respin params the live magic-164 path uses: window [announce+3, announce+7], τ=3/4. */
  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n + i);
    }
    return b;
  }

  private static byte[] rb(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 3 + i);
    }
    return b;
  }

  private static Mempool emptyMempool() {
    return new Mempool(new HashMap<>(), null, -1, 1 << 20);
  }

  /** A harness: one local pool p0 (stake 100) + a remote p1 (stake 300); votes collected. */
  private static final class Harness {
    final byte[] p0 = pool(0);
    final byte[] p1 = pool(40);
    final LeiosProducerService svc;
    final List<DemoLeiosNotify.Vote> diffused = new CopyOnWriteArrayList<>();
    Optional<byte[]> tip = Optional.empty();

    Harness() {
      List<PoolStake> dist = List.of(new PoolStake(p0, 100), new PoolStake(p1, 300));
      svc =
          LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(dist),
                  LeiosTestStake.operators(List.of(p0)),
                  List.of(p0),
                  PARAMS,
                  emptyMempool(),
                  new LeiosProducerStore())
              .orElseThrow();
      svc.setSelectedTipSupplier(() -> tip);
      svc.enableDemoWire().setVoteObserver(diffused::addAll);
    }

    /** Announce {@code rbHash} at {@code slot} and hold its EB closure (the sink retention). */
    void announceWithClosure(byte[] rbHash, long slot) {
      EndorserBlock eb =
          new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90), 48)));
      svc.onRbAnnouncement(rbHash, slot, eb.id());
      svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(slot, eb.id(), 0));
      svc.sink().ebFetched(eb, List.of(new byte[48]));
    }

    /** The remote pool p1's valid vote for {@code rbHash} (signed with its derived key). */
    DemoLeiosNotify.Vote remoteVote(byte[] rbHash, int voterId) {
      byte[] sig =
          BlsVote.signDemoVote(
              LeiosTestStake.secretFor(p1), LeiosVoteTally.preimage(rbHash));
      return new DemoLeiosNotify.Vote(rbHash, voterId, sig);
    }

    /**
     * A vote claiming {@code voterId} but signed by a pool that is NOT on this committee at all —
     * the shape a live producer sees when the NETWORK seats a pool bean's own seat table does not
     * hold. No committee key verifies it, so it resolves INVALID.
     */
    DemoLeiosNotify.Vote foreignVote(byte[] rbHash, int voterId) {
      byte[] sig =
          BlsVote.signDemoVote(
              LeiosTestStake.secretFor(pool(99)), LeiosVoteTally.preimage(rbHash));
      return new DemoLeiosNotify.Vote(rbHash, voterId, sig);
    }
  }

  @Test
  void votesOnlyWhenTheSelectedTipIsTheAnnouncingRb() {
    Harness h = new Harness();
    byte[] rbHash = rb(1);
    h.announceWithClosure(rbHash, 1000);

    // Tip unknown ⇒ no vote; tip elsewhere ⇒ no vote; tip == the announcer ⇒ the vote is cast.
    h.svc.onForgeTick(1003);
    assertEquals(0, h.diffused.size(), "tip unknown — no vote");
    h.tip = Optional.of(rb(2));
    h.svc.onForgeTick(1003);
    assertEquals(0, h.diffused.size(), "tip is not the announcing RB — no vote");
    h.tip = Optional.of(rbHash);
    h.svc.onForgeTick(1003);
    assertEquals(1, h.diffused.size(), "tip IS the announcer — the vote is cast + diffused");
    assertArrayEquals(rbHash, h.diffused.get(0).rbHash(), "the vote binds the announcing RB hash");
  }

  @Test
  void votesOnlyInsideTheWindowAnnouncePlus3ToPlus7() {
    Harness h = new Harness();
    byte[] rbHash = rb(3);
    h.announceWithClosure(rbHash, 1000);
    h.tip = Optional.of(rbHash);

    h.svc.onForgeTick(1002);
    assertEquals(0, h.diffused.size(), "announce+2 is before the window");
    h.svc.onForgeTick(1008);
    assertEquals(0, h.diffused.size(), "announce+8 is TooLate");
    h.svc.onForgeTick(1007);
    assertEquals(1, h.diffused.size(), "announce+7 (the deadline) still votes");
  }

  @Test
  void votesOnlyOnceTheEbClosureIsHeld() {
    Harness h = new Harness();
    byte[] rbHash = rb(4);
    // Announce WITHOUT fetching the closure: no vote even at tip+window.
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(91), 48)));
    h.svc.onRbAnnouncement(rbHash, 1000, eb.id());
    h.tip = Optional.of(rbHash);
    h.svc.onForgeTick(1003);
    assertEquals(0, h.diffused.size(), "closure not held (AcquiredEbTxs pending) — no vote");
    // The closure arrives (the sink retention path) — the next tick votes.
    h.svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(1000, eb.id(), 0));
    h.svc.sink().ebFetched(eb, List.of(new byte[48]));
    h.svc.onForgeTick(1004);
    assertEquals(1, h.diffused.size(), "closure held — the vote is cast");
  }

  @Test
  void atMostOneVotePerAnnouncingRbPerPool() {
    Harness h = new Harness();
    byte[] rbHash = rb(5);
    h.announceWithClosure(rbHash, 1000);
    h.tip = Optional.of(rbHash);
    h.svc.onForgeTick(1003);
    h.svc.onForgeTick(1004);
    h.svc.onForgeTick(1005);
    assertEquals(1, h.diffused.size(), "re-ticks inside the window never re-cast");
  }

  @Test
  void demoWireClosureSatisfiesTheVoteGateWithoutCipRetention() {
    // WP5: the LIVE closure path is the WP4 demo-wire pull (LeiosRelayStore.putEb/putTxs on the
    // dedicated fetch connection) — sink().ebFetched (the CIP retention) never fires there. The
    // vote gate must accept a closure that exists ONLY in the demo relay store.
    Harness h = new Harness();
    byte[] rbHash = rb(10);
    byte[] body = new byte[] {1, 2, 3};
    // On the demo wire the ANNOUNCED hash in the RB header IS the demo EB hash (Blake2b256 over
    // the fixed-word32 EB-body bytes), so announce exactly what the pull will deposit.
    var demoEb =
        new com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch.Block(
            List.of(
                new com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch.TxRef(
                    com.zw3rk.bean.crypto.Blake2b.hash256(body), body.length)));
    byte[] announcedHash = demoEb.computeEbHash();
    h.svc.onRbAnnouncement(rbHash, 2000, announcedHash);
    h.tip = Optional.of(rbHash);
    h.svc.onVoteTick(2003);
    assertEquals(0, h.diffused.size(), "no closure anywhere yet — no vote");

    // The WP4 pull deposits the EB + its txs into the demo store at the ANNOUNCE slot.
    com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore ds =
        h.svc.enableDemoWire(); // idempotent — the same store the harness wired
    var otherEb =
        new com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch.Block(
            List.of(
                new com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch.TxRef(
                    rb(93), 3)));
    var otherPoint =
        new com.zw3rk.bean.network.protocols.leios.demo.DemoPoint(
            2000, otherEb.computeEbHash());
    ds.putEb(otherPoint, otherEb);
    ds.putTxs(otherPoint, List.of(new byte[] {9}));
    h.svc.onVoteTick(2004);
    assertEquals(
        0,
        h.diffused.size(),
        "P1: a DIFFERENT EB's closure at the same announce slot must NOT satisfy the vote gate");

    var point =
        new com.zw3rk.bean.network.protocols.leios.demo.DemoPoint(2000, announcedHash);
    ds.putEb(point, demoEb);
    ds.putTxs(point, List.of(body));

    h.svc.onVoteTick(2005);
    assertEquals(1, h.diffused.size(), "the demo-pull populate point satisfies the vote gate");
    assertArrayEquals(rbHash, h.diffused.get(0).rbHash());
  }

  @Test
  void votePulseCastsWithoutAnyForgeTick() throws Exception {
    // WP5 root cause: onForgeTick (the only pulse) fires only when BEAN forges — on a net where
    // bean forges a small minority, the 4-slot window never coincides. The dedicated vote pulse
    // must cast with NO forge involved.
    Harness h = new Harness();
    byte[] rbHash = rb(11);
    h.announceWithClosure(rbHash, 3000);
    h.tip = Optional.of(rbHash);
    java.util.concurrent.atomic.AtomicLong slot = new java.util.concurrent.atomic.AtomicLong(3000);
    java.util.concurrent.atomic.AtomicBoolean running =
        new java.util.concurrent.atomic.AtomicBoolean(true);
    try {
      h.svc.startVotePulse(slot::get, running::get);
      slot.set(3003); // the window opens — the pulse alone must cast
      long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
      while (h.diffused.isEmpty() && System.nanoTime() < deadline) {
        Thread.sleep(20);
      }
      assertEquals(1, h.diffused.size(), "the per-slot vote pulse casts with no forge involved");
    } finally {
      running.set(false);
    }
  }

  @Test
  void skipCountersClassifyMissedWindowsOncePerAnnouncement() {
    Harness h = new Harness();

    // (a) tip never the announcer during the window → tip-not-announcer, counted ONCE.
    byte[] a = rb(12);
    h.announceWithClosure(a, 4000);
    h.tip = Optional.of(rb(13)); // somewhere else
    h.svc.onVoteTick(4003);
    h.svc.onVoteTick(4008); // the window [4003,4007] has passed
    assertEquals(1, h.svc.voteSkipTipNotAnnouncer());
    h.svc.onVoteTick(4009);
    assertEquals(1, h.svc.voteSkipTipNotAnnouncer(), "classified once, never re-counted");

    // (b) tip matched in-window but the closure never arrived → announced-but-no-closure.
    byte[] b = rb(14);
    EndorserBlock ebB = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(94), 48)));
    h.svc.onRbAnnouncement(b, 4100, ebB.id());
    h.tip = Optional.of(b);
    h.svc.onVoteTick(4103);
    h.svc.onVoteTick(4108);
    assertEquals(1, h.svc.voteSkipNoClosure());

    // (c) tip matched in-window, the closure landed only AFTER the deadline → window-missed.
    byte[] c = rb(16);
    EndorserBlock ebC = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(95), 48)));
    h.svc.onRbAnnouncement(c, 4200, ebC.id());
    h.tip = Optional.of(c);
    h.svc.onVoteTick(4203); // in-window, closure missing
    h.svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(4200, ebC.id(), 0));
    h.svc.sink().ebFetched(ebC, List.of(new byte[48])); // closure arrives late
    h.svc.onVoteTick(4208); // past the deadline
    assertEquals(1, h.svc.voteSkipWindowMissed());

    // The observed announcements + counters ride the 🌿 status line for live verification.
    assertEquals(3, h.svc.rbAnnouncementsObserved());
    String status = h.svc.status();
    assertTrue(status.contains("tip-not-announcer=1"), status);
    assertTrue(status.contains("no-closure=1"), status);
    assertTrue(status.contains("window-missed=1"), status);
  }

  @Test
  void certifyForFollowsTheOneShotRule() {
    Harness h = new Harness();
    byte[] rbHash = rb(6);
    h.announceWithClosure(rbHash, 1000);
    h.tip = Optional.of(rbHash);
    h.svc.onForgeTick(1003); // our own vote: 100/400 < 3/4 — no cert yet.

    assertTrue(
        h.svc.certifyFor(1011, rbHash, 1000).isEmpty(),
        "no quorum yet (100/400 < 3/4) — no cert");

    // The remote 300-stake seat's vote completes the quorum (400/400). Its voter_id is its seat in
    // the committee, which w32 orders by DESCENDING σ: p1 (300) → 0, p0 (100) → 1. (Under the
    // deleted pre-respin rule this was the other way round — that re-seating is exactly the change,
    // and getting it wrong against a w32 network is what made every vote unverifiable.)
    h.svc.onDemoVotes(List.of(h.remoteVote(rbHash, 0)));

    assertTrue(
        h.svc.certifyFor(1010, rbHash, 1000).isEmpty(),
        "gap 10 ≤ minCertificationGap — must NOT certify (the gap must EXCEED 10)");
    assertTrue(
        h.svc.certifyFor(1011, rb(7), 1000).isEmpty(),
        "a parent that announced nothing must NOT certify");
    Optional<byte[]> cert = h.svc.certifyFor(1011, rbHash, 1000);
    assertTrue(cert.isPresent(), "announcer parent + gap 11 + closure + quorum ⇒ the cert");

    // The embedded bytes are the real [signers_bitfield, aggregate] cert and verify.
    com.zw3rk.bean.network.protocols.leios.LeiosCert onChain =
        com.zw3rk.bean.network.protocols.leios.LeiosCert.decode(cert.get());
    List<PoolStake> dist = List.of(new PoolStake(h.p0, 100), new PoolStake(h.p1, 300));
    LeiosProducerService.CommitteeState cs =
        LeiosProducerService.buildCommitteeState(
                0,
                LeiosTestStake.keyed(dist),
                LeiosTestStake.operators(List.of(h.p0)),
                List.of(h.p0))
            .orElseThrow();
    assertEquals(List.of(0, 1), onChain.voterIds(2), "both seats signed");
    assertTrue(
        LeiosVoteTally.verify(cs.committee(), cs.committeeKeys(), rbHash, onChain, 3, 4));
  }

  /**
   * Votes bean cannot attribute must be visible on the periodic 🌿 status line, with a denominator.
   *
   * <p>A vote no committee key verifies is a pool the NETWORK holds and bean does not — the set
   * difference behind "bean's seat table disagrees with the network's". It was counted inside the
   * tally and never surfaced, so an operator had to grep for its absence. It now rides the same
   * live-tallies group as {@code dropped-unrecoverable=}, beside {@code resolved=}: bare counts
   * with no denominator read the same at 4 votes and at 4000. (HC64 removed the always-zero {@code
   * recovered=} field from that group.)
   */
  @Test
  void unattributableVotesRideTheStatusLineWithADenominator() {
    Harness h = new Harness();
    byte[] rbHash = rb(21);
    h.announceWithClosure(rbHash, 1000);

    assertTrue(h.svc.status().contains("invalid=0"), h.svc.status());

    h.svc.onDemoVotes(List.of(h.foreignVote(rbHash, 1)));
    String status = h.svc.status();
    assertTrue(status.contains("invalid=1"), "the unattributable vote is counted: " + status);
    assertTrue(status.contains("resolved=1"), "with its denominator beside it: " + status);
    assertTrue(
        status.contains("live-tallies: resolved=1 dropped-unrecoverable=0 invalid=1"),
        "HC64: the group carries no dead recovered count: " + status);
    assertTrue(
        status.contains("dropped-unrecoverable=0"),
        "nor a distant-weight drop — no committee key verified it at all: " + status);

    // An honest vote raises the denominator only — the rate is 1-in-2, and readable as such.
    h.svc.onDemoVotes(List.of(h.remoteVote(rbHash, 0)));
    status = h.svc.status();
    assertTrue(status.contains("resolved=2"), status);
    assertTrue(status.contains("invalid=1"), status);
  }
}
