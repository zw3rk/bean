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
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import org.junit.jupiter.api.Test;

/**
 * Regression (rc-2026w50) — consensus#2584 (a vote claiming a non-existent committee seat is
 * rejected on arrival) and consensus#2558 (an EB is certified only if its closure is held AND
 * applies; otherwise an ordinary RB is forged and the leader slot is not dropped).
 *
 * <p>Committee (the wp17 harness): local p0 (stake 100) + remote p1 (stake 300); descending-σ
 * seating puts p1 at seat 0 and p0 at seat 1, so {@code committeeSize == 2}. p1 alone is
 * 300/400 = 3/4 ⇒ quorum.
 */
final class Regression_w50_leios_hardening {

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

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private final byte[] p0 = pool(0);
  private final byte[] p1 = pool(40);

  private LeiosProducerService service() {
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
    svc.enableDemoWire();
    return svc;
  }

  private static void announceWithClosure(LeiosProducerService svc, byte[] rbHash, long slot) {
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90), 48)));
    svc.onRbAnnouncement(rbHash, slot, eb.id());
    svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(slot, eb.id(), 0));
    svc.sink().ebFetched(eb, List.of(new byte[48]));
  }

  /** p1's validly signed vote, claiming {@code seat} (p1 really sits at seat 0). */
  private DemoLeiosNotify.Vote p1VoteClaiming(byte[] rbHash, int seat) {
    byte[] sig =
        BlsVote.signDemoVote(LeiosTestStake.secretFor(p1), LeiosVoteTally.preimage(rbHash));
    return new DemoLeiosNotify.Vote(rbHash, seat, sig);
  }

  private static LeiosVoteClosureCheck fixedCheck(LeiosVoteClosureCheck.Outcome outcome) {
    return new LeiosVoteClosureCheck() {
      @Override
      public Mode mode() {
        return Mode.MONITOR;
      }

      @Override
      public Outcome check(long announceSlot, byte[] ebHash, List<byte[]> closure) {
        return outcome;
      }
    };
  }

  // ---- consensus#2584: out-of-range seat rejected on arrival --------------------------------

  @Test
  void voteClaimingANonExistentSeatIsRejectedOnArrival() {
    LeiosProducerService svc = service();
    byte[] rbHash = rb(1);
    long announceSlot = 1000;
    announceWithClosure(svc, rbHash, announceSlot);
    assertEquals(2, svc.committeeSize(), "fixture: the committee seats exactly two pools");

    // A validly signed vote (p1's key) claiming seat 2 (== committeeSize) and seat -1: neither
    // seat exists, so both are rejected on arrival (#2584) — no tally, no quorum.
    svc.onDemoVotes(List.of(p1VoteClaiming(rbHash, 2), p1VoteClaiming(rbHash, -1)));
    assertEquals(2, svc.votesOutOfRangeSeat(), "both non-existent seats rejected on arrival");
    assertFalse(
        svc.certifyFor(announceSlot + 15, rbHash, announceSlot).isPresent(),
        "no certificate was assembled from rejected votes");

    // Control: p1's vote at its real seat (0) is still admitted and reaches quorum.
    svc.onDemoVotes(List.of(p1VoteClaiming(rbHash, 0)));
    assertEquals(2, svc.votesOutOfRangeSeat(), "the in-range vote is not an arrival rejection");
    assertTrue(
        svc.certifyFor(announceSlot + 15, rbHash, announceSlot).isPresent(),
        "p1 at seat 0 reaches quorum and certifies (control)");
  }

  // ---- consensus#2558: certify only if the held closure applies ------------------------------

  @Test
  void certifySkipsAnEbWhoseClosureDoesNotApplyButKeepsTheSlot() {
    LeiosProducerService svc = service();
    svc.setDeclinePlainRb(true); // the open-EB veto policy must not drop this slot (#2558)
    byte[] rbHash = rb(2);
    long announceSlot = 2000;
    announceWithClosure(svc, rbHash, announceSlot);
    svc.onDemoVotes(List.of(p1VoteClaiming(rbHash, 0))); // quorum cert assembled

    // (-) the held closure does not apply: no embed, an ordinary RB — and no slot veto.
    svc.setVoteClosureCheck(
        fixedCheck(LeiosVoteClosureCheck.Outcome.invalid("closure entry 0 fails phase-1")));
    assertFalse(
        svc.certifyFor(announceSlot + 15, rbHash, announceSlot).isPresent(),
        "a closure that does not apply must not be certified (#2558)");
    assertEquals(
        "closure-invalid",
        svc.certifyAheadReason(announceSlot + 15, rbHash, announceSlot),
        "the ahead decision agrees with certifyFor");
    assertFalse(
        svc.declineKillingPlainRb(announceSlot + 15, rbHash, announceSlot),
        "the plain-RB fallback forges the slot: declinePlainRb must not drop it");

    // (+) the same closure judged applicable: the cert embeds.
    svc.setVoteClosureCheck(fixedCheck(LeiosVoteClosureCheck.Outcome.VALID_OUTCOME));
    assertTrue(
        svc.certifyFor(announceSlot + 15, rbHash, announceSlot).isPresent(),
        "a closure that applies certifies (control)");
  }
}
