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
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.node.perf.MetricsSections;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Count first (no behaviour change), wired as production wires it: the producer's tally proves a
 * relayed vote invalid and the store counts it ({@code bean_leios_vote_relay_disproven_total}); the
 * producer's announcement intake hands the store the rc-2026w49 receive window of the RB, so a vote
 * relayed more than 2 s before {@code onset + 3·L_hdr} is counted ({@code
 * bean_leios_vote_relay_too_early_total}) and one inside it is not. Every counter is on {@code
 * /metrics}.
 */
final class Regression_w49_relay_disconnect_counts_through_tally {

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

  private static DemoLeiosNotify.Vote signedBy(byte[] signer, byte[] rbHash, int seat) {
    return new DemoLeiosNotify.Vote(
        rbHash,
        seat,
        BlsVote.signDemoVote(LeiosTestStake.secretFor(signer), LeiosVoteTally.preimage(rbHash)));
  }

  private record Harness(LeiosProducerService svc, LeiosRelayStore store) {}

  /** p0 local, p1 remote at seat 0; slots 1000 and 2000 have the given wall-clock onsets. */
  private static Harness harness(byte[] p0, byte[] p1, long onset1000, long onset2000) {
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
    svc.setSlotStartMillis(slot -> slot == 1000 ? onset1000 : slot == 2000 ? onset2000 : 0L);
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

  @Test
  @Timeout(60)
  void theTallyDisprovingARelayedVoteCountsItAndAnAcceptedVoteIsNotCounted() {
    byte[] p0 = pool(0);
    byte[] p1 = pool(40);
    long now = System.currentTimeMillis();
    // The window is open now: voteFrom = onset + 3 s is a second in the past.
    Harness h = harness(p0, p1, now - 4_000, 0L);
    byte[] rbHash = rb(1);
    announce(h.svc(), rbHash, 1000);

    DemoLeiosNotify.Vote forged = signedBy(pool(99), rbHash, 0); // a point, no committee key
    h.store().putVotes(List.of(forged));
    assertEquals(1, h.store().votesRelayDisproven(), "relayed, then disproven by the tally");
    h.store().putVotes(List.of(signedBy(p1, rbHash, 0))); // the reopened seat: accepted
    assertEquals(1, h.store().votesRelayReopened());
    assertEquals(1, h.store().votesRelayDisproven(), "the accepted vote is not counted");
    assertEquals(0, h.store().votesRelayTooEarly(), "both relayed inside the window");
    assertEquals(0, h.store().votesRelayTimingUnknown());
  }

  @Test
  @Timeout(60)
  void aVoteRelayedBeforeTheReceiveWindowIsCountedTooEarlyAndOneInsideItIsNot() {
    byte[] p0 = pool(0);
    byte[] p1 = pool(40);
    long now = System.currentTimeMillis();
    // RB at 1000: onset ten minutes ahead, so voteFrom is far past the 2 s skew.
    // RB at 2000: onset 2.5 s ago, so voteFrom is 0.5 s ahead, inside the skew.
    Harness h = harness(p0, p1, now + 600_000, now - 2_500);
    byte[] early = rb(2);
    byte[] inSkew = rb(3);
    announce(h.svc(), early, 1000);
    announce(h.svc(), inSkew, 2000);

    h.store().putVotes(List.of(signedBy(p1, early, 0)));
    assertEquals(1, h.store().votesRelayTooEarly());
    h.store().putVotes(List.of(signedBy(p1, inSkew, 0)));
    assertEquals(1, h.store().votesRelayTooEarly(), "within the 2 s skew is taken by w49");
    h.store().putVotes(List.of(signedBy(p1, rb(4), 0))); // never announced: no window known
    assertEquals(1, h.store().votesRelayTimingUnknown());
    assertEquals(0, h.store().votesRelayTooLate());
  }

  @Test
  void theCountersAreOnMetrics() {
    LeiosRelayStore store = new LeiosRelayStore();
    store.setVotable(rbHash -> true);
    String text = LeiosVoteRelayMetrics.prometheus(store);
    for (String name :
        List.of(
            "bean_leios_vote_relay_disproven_total",
            "bean_leios_vote_relay_too_early_total",
            "bean_leios_vote_relay_too_late_total",
            "bean_leios_vote_relay_timing_unknown_total",
            "bean_leios_vote_relay_seat_taken_total",
            "bean_leios_vote_relay_reopened_total",
            "bean_leios_vote_relay_malformed_in_window_total",
            "bean_leios_vote_relay_accepted_total")) {
      assertTrue(text.contains("# HELP " + name + " "), name);
      assertTrue(text.contains("# TYPE " + name + " counter\n"), name);
      assertTrue(text.contains("\n" + name + " 0\n"), name);
    }
    LeiosVoteRelayMetrics.register(store);
    assertTrue(
        MetricsSections.shared().render().contains("bean_leios_vote_relay_too_early_total 0\n"));
  }
}
