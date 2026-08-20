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
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/**
 * WP8 — the <b>epoch-rotation</b> gate: vote casting froze exactly at the live epoch-14 boundary
 * (committee refreshed 38→44 seats, bean's local pools 11→17; every post-boundary window was
 * classified {@code tip-not-announcer} while the node was provably at tip). This crosses a
 * committee refresh mid-stream — changed membership AND weights (so seat numbering shifts) — and
 * pins that (a) casting continues for announcements observed after the refresh, (b) casting uses
 * the CURRENT committee's seats (the upstream rule: the committee is recomputed from the current
 * ledger state at vote time — a boundary-straddling context must not sign with stale seats), (c)
 * received votes verify against the CURRENT committee, and (d) the skip classifier names the real
 * gate (a no-local-seat context is not mislabeled tip-not-announcer).
 */
final class LeiosProducerServiceEpochRotationTest {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4);

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n * 5 + i + 1);
    }
    return b;
  }

  private static byte[] rb(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 13 + i);
    }
    return b;
  }

  private static Mempool emptyMempool() {
    return new Mempool(new HashMap<>(), null, -1, 1 << 20);
  }

  /** Announce {@code rbHash} at {@code slot} with a held closure (the sink retention path). */
  private static void announceWithClosure(LeiosProducerService svc, byte[] rbHash, long slot) {
    EndorserBlock eb =
        new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90 + (int) (slot % 50)), 48)));
    svc.onRbAnnouncement(rbHash, slot, eb.id());
    svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(slot, eb.id(), 0));
    svc.sink().ebFetched(eb, List.of(new byte[48]));
  }

  @Test
  void castingContinuesAcrossACommitteeRotation() {
    // Epoch N: pools {P1:100, P2:300}; bean's locals {P1}. Epoch N+1: {P1:100, P2:250, P3:50,
    // P4:400}; locals {P1, P3} — membership AND weights change, so every seat renumbers.
    byte[] p1 = pool(1);
    byte[] p2 = pool(2);
    byte[] p3 = pool(3);
    byte[] p4 = pool(4);
    LeiosProducerService svc =
        LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(List.of(new PoolStake(p1, 100), new PoolStake(p2, 300))),
                  LeiosTestStake.operators(List.of(p1, p3)),
                  List.of(p1, p3),
                  PARAMS,
                  emptyMempool(),
                  new LeiosProducerStore())
            .orElseThrow();
    List<DemoLeiosNotify.Vote> diffused = new CopyOnWriteArrayList<>();
    svc.enableDemoWire().setVoteObserver(diffused::addAll);

    // Pre-rotation: announce + vote (baseline — one local seat P1).
    byte[] rbA = rb(1);
    announceWithClosure(svc, rbA, 1000);
    java.util.concurrent.atomic.AtomicReference<byte[]> tip =
        new java.util.concurrent.atomic.AtomicReference<>(rbA);
    svc.setSelectedTipSupplier(() -> Optional.ofNullable(tip.get()));
    svc.onVoteTick(1003);
    assertEquals(1, diffused.size(), "pre-rotation: P1's vote casts");

    // THE ROTATION (the live epoch-14 shape): new members join, weights shift, seats renumber,
    // and one of bean's OWN pools (P3) activates.
    assertTrue(
        svc.refreshCommittee(0, LeiosTestStake.keyed(List.of(
                new PoolStake(p1, 100),
                new PoolStake(p2, 250),
                new PoolStake(p3, 50),
                new PoolStake(p4, 400)))),
        "the changed distribution swaps the committee");

    // Post-rotation announcement: casting must CONTINUE — under the NEW committee's seats, for
    // ALL current local pools (P1 and the newly-activated P3).
    byte[] rbB = rb(2);
    announceWithClosure(svc, rbB, 2000);
    tip.set(rbB);
    svc.onVoteTick(2003);
    assertEquals(3, diffused.size(), "post-rotation: P1 + P3 both cast (casting did NOT freeze)");
    // The seats are the NEW committee's DESCENDING-σ order, and each holds the pool's REGISTERED
    // key. The committee is derived from the same function production uses, so the test cannot
    // drift from the real seat numbering.
    List<PoolStake> rotated =
        List.of(
            new PoolStake(p1, 100),
            new PoolStake(p2, 250),
            new PoolStake(p3, 50),
            new PoolStake(p4, 400));
    LeiosProducerService.CommitteeState after =
        LeiosProducerService.buildCommitteeState(
                0,
                LeiosTestStake.keyed(rotated),
                LeiosTestStake.operators(List.of(p1, p3)),
                List.of(p1, p3))
            .orElseThrow();
    com.zw3rk.bean.consensus.leios.LeiosCommittee newCommittee = after.committee();
    for (DemoLeiosNotify.Vote vote : diffused.subList(1, 3)) {
      assertTrue(
          BlsVote.verifyDemoVote(
              after.committeeKeys().get(vote.voterId()),
              LeiosVoteTally.preimage(rbB),
              vote.signature()),
          "the cast vote verifies under the NEW committee's seat key (no stale seat numbering)");
    }

    // Received votes verify against the CURRENT committee too: P4's (remote) seat-3 vote lands in
    // the tally — P4(400) + P1(100) + P3(50) = 550/800 < 3/4; add P2 (250) ⇒ 800/800 ⇒ the cert
    // assembles, proving verification did not silently drop the remote votes.
    byte[] sigP4 =
        BlsVote.signDemoVote(
            LeiosTestStake.secretFor(p4), LeiosVoteTally.preimage(rbB));
    byte[] sigP2 =
        BlsVote.signDemoVote(
            LeiosTestStake.secretFor(p2), LeiosVoteTally.preimage(rbB));
    svc.onDemoVotes(
        List.of(
            new DemoLeiosNotify.Vote(rbB, newCommittee.voterId(p4).orElseThrow(), sigP4),
            new DemoLeiosNotify.Vote(rbB, newCommittee.voterId(p2).orElseThrow(), sigP2)));
    assertTrue(
        svc.certifyFor(2011, rbB, 2000).isPresent(),
        "received votes verified under the refreshed committee — the quorum cert assembled");
  }

  @Test
  void boundaryStraddlingContextReSeatsToTheCurrentCommittee() {
    // An RB announced JUST before the rotation but voted after it: the upstream rule verifies and
    // casts with the committee from the CURRENT ledger state — bean must not sign with the stale
    // pre-rotation seat numbering (peers would reject it), nor drop peers' post-rotation votes.
    byte[] p1 = pool(1);
    byte[] p2 = pool(2);
    byte[] p5 = pool(5);
    LeiosProducerService svc =
        LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(List.of(new PoolStake(p1, 100), new PoolStake(p2, 300))),
                  LeiosTestStake.operators(List.of(p1)),
                  List.of(p1),
                  PARAMS,
                  emptyMempool(),
                  new LeiosProducerStore())
            .orElseThrow();
    List<DemoLeiosNotify.Vote> diffused = new CopyOnWriteArrayList<>();
    svc.enableDemoWire().setVoteObserver(diffused::addAll);

    byte[] rbX = rb(7);
    announceWithClosure(svc, rbX, 3000); // observed under the OLD committee
    svc.setSelectedTipSupplier(() -> Optional.of(rbX));

    // The boundary hits INSIDE rbX's window: P5 joins with weight that renumbers every seat.
    assertTrue(
        svc.refreshCommittee(0, LeiosTestStake.keyed(List.of(new PoolStake(p1, 100), new PoolStake(p2, 300), new PoolStake(p5, 10)))));

    svc.onVoteTick(3004); // still inside [3003, 3007]
    assertEquals(1, diffused.size(), "the straddling context still casts after the rotation");
    com.zw3rk.bean.consensus.leios.LeiosCommittee current =
        com.zw3rk.bean.consensus.leios.LeiosCommittee.select(
            List.of(new PoolStake(p1, 100), new PoolStake(p2, 300), new PoolStake(p5, 10)), 1, 1);
    assertEquals(
        current.voterId(p1).orElseThrow(),
        diffused.get(0).voterId(),
        "the cast vote carries the CURRENT committee's seat for P1 (upstream: committee is"
            + " recomputed from the current ledger state at vote time)");
  }

  @Test
  void skipClassifierNamesTheRealGate() {
    // A context whose tip+window+closure all pass but where bean holds NO local seat must be
    // classified 'no-local-seat' — not mislabeled tip-not-announcer (the live epoch-14 read).
    byte[] p1 = pool(1);
    byte[] p2 = pool(2);
    LeiosProducerService svc =
        LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(List.of(new PoolStake(p1, 100), new PoolStake(p2, 300))),
                  LeiosTestStake.operators(List.of(pool(9))),
                  List.of(pool(9)),
                  // bean's pool is NOT in the distribution — no seat anywhere
                PARAMS,
                  emptyMempool(),
                  new LeiosProducerStore())
            .orElseThrow();
    svc.enableDemoWire();
    byte[] rbY = rb(8);
    announceWithClosure(svc, rbY, 4000);
    svc.setSelectedTipSupplier(() -> Optional.of(rbY));
    svc.onVoteTick(4003); // tip matches, in-window, closure held — but no local seat
    svc.onVoteTick(4008); // past the deadline — classify
    assertEquals(0, svc.voteSkipTipNotAnnouncer(), "not a tip miss — the tip WAS the announcer");
    assertEquals(1, svc.voteSkipNoLocalSeat(), "the truthful class: no local seat on the committee");
    assertTrue(svc.status().contains("no-local-seat=1"), svc.status());
  }
}
