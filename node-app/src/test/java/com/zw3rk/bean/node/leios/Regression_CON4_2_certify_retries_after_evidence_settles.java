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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosBlsStakeDistribution;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosSeatEvidence;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * CON4-2: {@code LeiosProducerService.RbContext} only called {@code finalizeIfQuorum(true)} when a
 * new vote arrived. If quorum votes using a persistent seat index arrived while the evidence {@code
 * CertRB} was still volatile, {@code tally.certificate(evidence)} returned empty; when the
 * immutable tip later advanced past that slot without any new vote arriving, {@code certifyFor}
 * returned empty without retrying — the certificate for that EB was missed for good.
 *
 * <p>Rule: when no certificate is assembled yet the tally has quorum, {@code certificateFor}
 * retries {@code finalizeIfQuorum(true)} before reporting, so newly settled immutable seat evidence
 * completes assembly on demand at forge time.
 */
final class Regression_CON4_2_certify_retries_after_evidence_settles {

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n * 11 + i + 1);
    }
    return b;
  }

  private static byte[] bytes(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 17 + i);
    }
    return b;
  }

  private static final byte[] P0 = pool(0); // bean's own pool

  private static final byte[] P1 = pool(1); // 300 of 400 — quorum on its own (τ = 3/4)

  /** Committee: bean (100) + P1 (300). */
  private static LeiosProducerService.CommitteeState committee() {
    LeiosBlsStakeDistribution dist =
        LeiosTestStake.keyed(List.of(new PoolStake(P0, 100), new PoolStake(P1, 300)));
    return LeiosProducerService.buildCommitteeState(
            0, dist, LeiosTestStake.operators(List.of(P0)), List.of(P0))
        .orElseThrow();
  }

  /** {@code pool}'s vote for {@code rbHash}, stamped with its seat on {@code committee}. */
  private static DemoLeiosNotify.Vote voteOf(
      byte[] poolId, byte[] rbHash, LeiosCommittee committee) {
    byte[] sig =
        BlsVote.signDemoVote(LeiosTestStake.secretFor(poolId), LeiosVoteTally.preimage(rbHash));
    return new DemoLeiosNotify.Vote(rbHash, committee.voterId(poolId).orElseThrow(), sig);
  }

  private static LeiosProducerService.RbContext context(
      byte[] rbHash,
      LeiosProducerService.CommitteeState state,
      AtomicReference<LeiosSeatEvidence> evidence) {
    return new LeiosProducerService.RbContext(
        1_000L, rbHash, bytes(9), state, 3, 4, (epoch, keys) -> Optional.of(evidence.get()));
  }

  /**
   * Quorum votes arrive while the evidence {@code CertRB} is still volatile (no evidence yet), so
   * the vote path cannot assemble; once the immutable tip advances and the evidence covers the
   * quorum seat, the forge-time read assembles the certificate without any further vote.
   */
  @Test
  void certifyForRetriesAssemblyAfterEvidenceSettles() {
    LeiosProducerService.CommitteeState state = committee();
    byte[] rb = bytes(7);
    AtomicReference<LeiosSeatEvidence> evidence =
        new AtomicReference<>(LeiosSeatEvidence.none(state.committeeKeys()));
    LeiosProducerService.RbContext ctx = context(rb, state, evidence);

    ctx.offer(voteOf(P1, rb, state.committee()), state);
    assertTrue(
        ctx.certificateFor(state.generation()).isEmpty(),
        "quorum but no evidence yet: nothing assembled");

    // The immutable tip advances past the evidence CertRB: the evidence now covers P1's seat.
    int seat = state.committee().voterId(P1).orElseThrow();
    evidence.set(LeiosSeatEvidence.none(state.committeeKeys()).with(List.of(seat)));

    assertTrue(
        ctx.certificateFor(state.generation()).isPresent(),
        "newly settled evidence completes assembly on the forge-time read");
    assertTrue(
        Arrays.equals(
            ctx.certificateFor(state.generation()).orElseThrow(),
            ctx.certificateFor(state.generation()).orElseThrow()),
        "the assembled certificate is stable across reads");
  }

  /** Positive control: evidence settled from the start assembles on the vote path alone. */
  @Test
  void quorumWithSettledEvidenceAssemblesImmediately() {
    LeiosProducerService.CommitteeState state = committee();
    byte[] rb = bytes(8);
    int seat = state.committee().voterId(P1).orElseThrow();
    AtomicReference<LeiosSeatEvidence> evidence =
        new AtomicReference<>(LeiosSeatEvidence.none(state.committeeKeys()).with(List.of(seat)));
    LeiosProducerService.RbContext ctx = context(rb, state, evidence);

    ctx.offer(voteOf(P1, rb, state.committee()), state);

    assertTrue(
        ctx.certificateFor(state.generation()).isPresent(),
        "quorum with settled evidence assembles without a retry");
  }
}
