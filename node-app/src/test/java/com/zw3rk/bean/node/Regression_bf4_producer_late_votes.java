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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotifyServer;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosLateVoteGate;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosVoteLateException;
import com.zw3rk.bean.node.leios.LeiosChainVoteDeadlines;
import com.zw3rk.bean.node.leios.LeiosProducerService;
import com.zw3rk.bean.node.leios.LeiosTestStake;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * BF-4 as ProductionStage wires it, through the real producer and real BLS: the store's late-vote
 * gate places a peer vote by the producer's announcing-RB context (upstream's {@code voteUntil} =
 * onset + {@code 3·key40 + key41 + key42}) and checks a late vote's signature under the claimed
 * seat's committee key. Before the fix a late vote went straight to {@link
 * LeiosProducerService#onDemoVotes}: the tally paid a pairing for it and counted it when valid, and
 * a forged one cost its sender nothing (node-gym LEIOS-W51 N1: 24 vote-flood probes accepted).
 *
 * <p>Committee (the w50 harness): local p0 (stake 100), remote p1 (stake 300) at seat 0, p0 at seat
 * 1; p1 alone is 3/4 ⇒ quorum.
 */
final class Regression_bf4_producer_late_votes {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  /** Slot 0's onset; one slot per second. */
  private static final long BASE = 1_700_000_000_000L;

  private static final long ANNOUNCE_SLOT = 1000;
  private static final long GRACE = LeiosLateVoteGate.VOTE_LATE_GRACE_MILLIS;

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

  private static final byte[] P0 = pool(0);
  private static final byte[] P1 = pool(40);

  /** {@code signer}'s demo-key vote on {@code rbHash}, claiming {@code seat}. */
  private static DemoLeiosNotify.Vote signedBy(byte[] signer, byte[] rbHash, int seat) {
    return new DemoLeiosNotify.Vote(
        rbHash,
        seat,
        BlsVote.signDemoVote(
            LeiosTestStake.secretFor(signer), LeiosVoteTally.signableMessage(rbHash)));
  }

  private static final class Harness {
    final AtomicLong now = new AtomicLong();
    final List<DemoLeiosNotify.Vote> tallied = new CopyOnWriteArrayList<>();
    final LeiosProducerService svc;
    final LeiosRelayStore store;
    final LeiosLateVoteGate gate;
    final byte[] rbHash = rb(1);
    final long voteUntil;

    Harness() {
      svc =
          LeiosProducerService.build(
                  0,
                  LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(List.of(new PoolStake(P0, 100), new PoolStake(P1, 300))),
                  LeiosTestStake.operators(List.of(P0)),
                  List.of(P0),
                  PARAMS,
                  new Mempool(new HashMap<>(), null, -1, 1 << 20),
                  new LeiosProducerStore())
              .orElseThrow();
      svc.setSlotStartMillis(slot -> BASE + slot * 1000L);
      svc.setVoteWallClock(now::get);
      store = svc.enableDemoWire();
      store.setVotable(r -> true, BlsVote::isSignaturePoint);
      // The tally, observed: every vote that reaches onDemoVotes is recorded first.
      store.setVoteObserver(
          votes -> {
            tallied.addAll(votes);
            svc.onDemoVotes(votes);
          });
      EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90), 48)));
      svc.onRbAnnouncement(rbHash, ANNOUNCE_SLOT, eb.id());
      svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(ANNOUNCE_SLOT, eb.id(), 0));
      svc.sink().ebFetched(eb, List.of(new byte[48]));
      gate = ProductionStage.installLateVoteGate(store, null, svc, null, now::get);
      voteUntil = BASE + ANNOUNCE_SLOT * 1000L + PARAMS.voteUntilOffsetMs();
    }

    boolean certified() {
      return svc.certifyFor(ANNOUNCE_SLOT + 15, rbHash, ANNOUNCE_SLOT).isPresent();
    }
  }

  @Test
  @Timeout(60)
  void theDeadlineIsUpstreamsVoteUntil() {
    Harness h = new Harness();
    assertNotNull(h.gate, "default ON: the gate is installed");
    assertEquals(h.voteUntil, h.svc.peerVoteDeadlineMillis(h.rbHash));
    assertEquals(
        LeiosLateVoteGate.UNKNOWN_DEADLINE,
        h.svc.peerVoteDeadlineMillis(rb(2)),
        "an RB without a context is not placed: its votes take the pre-BF-4 path");
  }

  // ---- (+) an honest on-time vote is counted exactly as before -------------------------------

  @Test
  @Timeout(60)
  void anOnTimeValidVoteIsCountedWithNoGateWork() {
    Harness h = new Harness();
    h.now.set(h.voteUntil); // the last on-time instant
    DemoLeiosNotify.Vote honest = signedBy(P1, h.rbHash, 0);
    h.store.putVotes(List.of(honest));
    assertEquals(List.of(honest), h.tallied);
    assertTrue(h.certified(), "p1's on-time vote reaches quorum");
    assertEquals(0, h.gate.signatureChecks(), "the gate ran no pairing for it");
  }

  // ---- (-) late: never counted; penalized when forged or past the grace ----------------------

  @Test
  @Timeout(60)
  void aLateValidVoteIsNotCountedAndTheHonestPeerIsKept() {
    Harness h = new Harness();
    h.now.set(h.voteUntil + 1);
    h.store.putVotes(List.of(signedBy(P1, h.rbHash, 0))); // no throw
    assertTrue(h.tallied.isEmpty(), "no tally work for a late vote");
    assertFalse(h.certified(), "a late vote is ArrivedTooLate: not counted");
    assertEquals(1, h.gate.lateDroppedValid());
    assertEquals(1, h.gate.signatureChecks());
  }

  @Test
  @Timeout(60)
  void aLateForgedVoteEndsTheSessionAndIsNotVerifiedAgainOnTheNextConnection() {
    Harness h = new Harness();
    h.now.set(h.voteUntil + 10_000);
    // A valid G1 point claiming p1's seat, signed by a pool outside the committee.
    DemoLeiosNotify.Vote forged = signedBy(pool(99), h.rbHash, 0);
    LeiosVoteLateException first =
        assertThrows(LeiosVoteLateException.class, () -> h.store.putVotes(List.of(forged)));
    assertEquals(LeiosLateVoteGate.Reason.LATE_INVALID_SIGNATURE, first.reason());
    assertTrue(
        NodeFollower.isLeiosNotifyViolation(first),
        "the follow loops close the connection on it, as on a malformed vote");
    assertEquals(1, h.gate.signatureChecks());

    // The peer reconnects (or another peer relays it): same store, same shared cache.
    LeiosVoteLateException replay =
        assertThrows(LeiosVoteLateException.class, () -> h.store.putVotes(List.of(forged)));
    assertEquals(LeiosLateVoteGate.Reason.REPLAYED_INVALID, replay.reason());
    assertEquals(1, h.gate.signatureChecks(), "the cached verdict costs no pairing");
    assertTrue(h.tallied.isEmpty());
  }

  @Test
  @Timeout(60)
  void aVotePastTheGraceEndsTheSessionWithNoSignatureOrTallyWork() {
    Harness h = new Harness();
    h.now.set(h.voteUntil + GRACE + 1);
    LeiosVoteLateException e =
        assertThrows(
            LeiosVoteLateException.class,
            () -> h.store.putVotes(List.of(signedBy(P1, h.rbHash, 0))));
    assertEquals(LeiosLateVoteGate.Reason.PAST_GRACE, e.reason());
    assertEquals(0, h.gate.signatureChecks());
    assertTrue(h.tallied.isEmpty());
  }

  @Test
  @Timeout(60)
  void aLateVoteThisNodeCannotJudgeIsDroppedNeverPenalized() {
    Harness h = new Harness();
    h.now.set(h.voteUntil + 1);
    h.store.putVotes(List.of(signedBy(P1, h.rbHash, 7))); // seat 7 does not exist here
    assertEquals(1, h.gate.lateDroppedUnverifiable());
    assertEquals(0, h.gate.signatureChecks());
    assertTrue(h.tallied.isEmpty());
  }

  // ---- the switch -----------------------------------------------------------------------------

  @Test
  @Timeout(60)
  void switchedOffNothingIsInstalledAndALateVoteIsTakenAsBefore() {
    Harness h = new Harness();
    h.store.setLateVoteGate(null);
    LeiosRelayStore store = h.store;
    assertNull(ProductionStage.installLateVoteGate(store, null, h.svc, "off", h.now::get));
    assertNull(store.lateVoteGate());
    h.now.set(h.voteUntil + 1);
    DemoLeiosNotify.Vote late = signedBy(P1, h.rbHash, 0);
    store.putVotes(List.of(late));
    assertEquals(List.of(late), h.tallied, "pre-BF-4: the late vote reaches the tally");
    assertTrue(h.certified());
  }

  // ---- a relay: chain-window deadlines, no committee ------------------------------------------

  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[0] = 0x4B;
    h[31] = (byte) n;
    return h;
  }

  private static ChainDb.Block block(int n) {
    return new ChainDb.Block(
        n,
        20L * n,
        hash(n),
        n == 0 ? new byte[0] : hash(n - 1),
        new byte[] {(byte) n},
        new byte[] {(byte) n});
  }

  @Test
  @Timeout(60)
  void aRelayStopsRelayingAVotableVoteOnceItIsLate(@TempDir Path dir) throws Exception {
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      for (int i = 0; i <= 3; i++) {
        chainDb.addBlock(block(i)); // slots 0, 20, 40, 60
      }
      LeiosRelayStore store = new LeiosRelayStore();
      ProductionStage.relayVotesInWindow(store, chainDb);
      AtomicLong now = new AtomicLong();
      LeiosLateVoteGate gate =
          ProductionStage.installLateVoteGate(
              store,
              LeiosChainVoteDeadlines.of(chainDb, slot -> BASE + slot * 1000L, slot -> PARAMS),
              null,
              null,
              now::get);
      assertNotNull(gate);
      DemoLeiosNotifyServer.Source sub = store.notificationSource();

      long tipVoteUntil = BASE + 60_000L + PARAMS.voteUntilOffsetMs();
      long oldVoteUntil = BASE + 20_000L + PARAMS.voteUntilOffsetMs();
      now.set(tipVoteUntil); // the tip's votes are on time; block 1's are late (in the grace)
      assertTrue(now.get() - oldVoteUntil <= GRACE, "fixture: block 1 is in the grace band");
      DemoLeiosNotify.Vote onTime = signedBy(P1, hash(3), 0);
      DemoLeiosNotify.Vote late = signedBy(P1, hash(1), 0);
      store.putVotes(List.of(late, onTime)); // no throw: a relay checks no signature

      DemoLeiosNotify.Vote end = signedBy(P1, hash(3), 1);
      store.putVotes(List.of(end));
      List<DemoLeiosNotify.Vote> served = new ArrayList<>();
      while (!served.contains(end)) {
        if (sub.next() instanceof DemoLeiosNotify.Votes vs) {
          served.addAll(vs.votes());
        }
      }
      assertEquals(List.of(onTime, end), served, "the late vote is not forwarded downstream");
      assertEquals(1, gate.lateDroppedUnverifiable());
      assertEquals(0, gate.signatureChecks());
    }
  }
}
