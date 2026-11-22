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
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Round 4 (owner, 2026-11-22), "per seat, first valid wins", through the real tally: the demo relay
 * holds a seat for the first vote it relayed; when the producer's tally proves that vote's
 * signature invalid ({@link LeiosVoteTally.Judgement#INVALID_SIGNATURE}) it tells the store, which
 * then relays ONE more vote for the seat. Wired as production wires it: the store's observer is
 * {@link LeiosProducerService#onDemoVotes}, the store is the producer's own demo store.
 */
final class Regression_w47_r4_tally_frees_a_disproven_seat {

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

  /** A vote for seat {@code seat} signed by {@code signer}'s derived demo key. */
  private static DemoLeiosNotify.Vote signedBy(byte[] signer, byte[] rbHash, int seat) {
    return new DemoLeiosNotify.Vote(
        rbHash,
        seat,
        BlsVote.signDemoVote(LeiosTestStake.secretFor(signer), LeiosVoteTally.preimage(rbHash)));
  }

  private record Harness(LeiosProducerService svc, LeiosRelayStore store) {}

  /** p0 local (stake 100), p1 remote at seat 0 (stake 300); the store relays as production. */
  private static Harness harness(byte[] p0, byte[] p1) {
    List<PoolStake> dist = List.of(new PoolStake(p0, 100), new PoolStake(p1, 300));
    LeiosProducerService svc =
        LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                LeiosTestStake.keyed(dist),
                LeiosTestStake.operators(List.of(p0)),
                List.of(p0),
                PARAMS,
                new Mempool(new HashMap<>(), null, -1, 1 << 20),
                new LeiosProducerStore())
            .orElseThrow();
    LeiosRelayStore store = svc.enableDemoWire();
    store.setVotable(rbHash -> true, BlsVote::isSignaturePoint);
    store.setVoteObserver(svc::onDemoVotes);
    return new Harness(svc, store);
  }

  private static void announce(LeiosProducerService svc, byte[] rbHash, long slot) {
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90), 48)));
    svc.onRbAnnouncement(rbHash, slot, eb.id());
    svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(slot, eb.id(), 0));
  }

  private static List<DemoLeiosNotify.Vote> drain(
      LeiosRelayStore store, DemoLeiosNotifyServer.Source sub, DemoLeiosNotify.Vote end)
      throws InterruptedException {
    store.putVotes(List.of(end));
    List<DemoLeiosNotify.Vote> served = new ArrayList<>();
    while (!served.contains(end)) {
      if (sub.next() instanceof DemoLeiosNotify.Votes vs) {
        served.addAll(vs.votes());
      }
    }
    return served;
  }

  @Test
  @Timeout(60)
  void aSeatWhoseRelayedVoteTheTallyDisprovesRelaysTheNextValidOne() throws Exception {
    byte[] p0 = pool(0);
    byte[] p1 = pool(40);
    Harness h = harness(p0, p1);
    byte[] rbHash = rb(1);
    announce(h.svc(), rbHash, 1000);
    DemoLeiosNotifyServer.Source sub = h.store().notificationSource();

    // Seat 0 is p1's. A pool outside the committee forges a vote for it first: a valid G1 point,
    // so the relay takes it; the tally finds no committee key that verifies it.
    DemoLeiosNotify.Vote forged = signedBy(pool(99), rbHash, 0);
    h.store().putVotes(List.of(forged));
    DemoLeiosNotify.Vote honest = signedBy(p1, rbHash, 0);
    h.store().putVotes(List.of(honest));
    // The seat now holds a vote the tally accepted: a further signature is not relayed.
    h.store().putVotes(List.of(signedBy(pool(98), rbHash, 0)));

    DemoLeiosNotify.Vote end = signedBy(p0, rbHash, 1);
    assertEquals(List.of(forged, honest, end), drain(h.store(), sub, end));
    assertEquals(1, h.store().votesRelayReopened());
    assertEquals(1, h.store().votesRelaySeatTaken());
  }

  @Test
  @Timeout(60)
  void withoutATallyVerdictTheFirstVoteKeepsTheSeat() throws Exception {
    byte[] p0 = pool(0);
    byte[] p1 = pool(40);
    Harness h = harness(p0, p1);
    byte[] rbHash = rb(2); // never announced: no context, so the tally judges nothing
    DemoLeiosNotifyServer.Source sub = h.store().notificationSource();
    DemoLeiosNotify.Vote forged = signedBy(pool(99), rbHash, 0);
    h.store().putVotes(List.of(forged));
    h.store().putVotes(List.of(signedBy(p1, rbHash, 0)));

    DemoLeiosNotify.Vote end = signedBy(p0, rbHash, 1);
    assertEquals(List.of(forged, end), drain(h.store(), sub, end));
    assertEquals(0, h.store().votesRelayReopened());
  }

  @Test
  @Timeout(60)
  void twoForgeriesTakeTheSeatThenTheHonestVoteIsRelayedOnceTheTallyAcceptsIt() throws Exception {
    // Owner 2026-11-22, "relay tally-accepted votes too": two forged votes spend the seat's two
    // relays (the first, and the one after its disproof); the honest vote is then refused by the
    // relay, but the tally verifies and counts it, and the relay publishes it after all.
    byte[] p0 = pool(0);
    byte[] p1 = pool(40);
    Harness h = harness(p0, p1);
    byte[] rbHash = rb(3);
    announce(h.svc(), rbHash, 1000);
    DemoLeiosNotifyServer.Source sub = h.store().notificationSource();

    DemoLeiosNotify.Vote forged1 = signedBy(pool(99), rbHash, 0);
    DemoLeiosNotify.Vote forged2 = signedBy(pool(98), rbHash, 0);
    DemoLeiosNotify.Vote honest = signedBy(p1, rbHash, 0);
    h.store().putVotes(List.of(forged1));
    h.store().putVotes(List.of(forged2));
    h.store().putVotes(List.of(honest));
    // Junk keeps coming, and so do copies of the honest vote: nothing more goes out for seat 0.
    h.store().putVotes(List.of(signedBy(pool(97), rbHash, 0)));
    h.store().putVotes(List.of(honest));

    DemoLeiosNotify.Vote end = signedBy(p0, rbHash, 1);
    assertEquals(List.of(forged1, forged2, honest, end), drain(h.store(), sub, end));
    assertEquals(1, h.store().votesRelayReopened());
    assertEquals(1, h.store().votesRelayAccepted());
  }
}
