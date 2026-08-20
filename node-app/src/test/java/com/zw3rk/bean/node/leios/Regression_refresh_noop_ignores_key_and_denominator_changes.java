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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosBlsStake;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A committee refresh must swap whenever anything a vote depends on changed — not only when the
 * seat/stake tuple changed.
 *
 * <p>{@code refreshCommittee} decided "identical committee, nothing to swap" by comparing
 * {@code committee().members()} alone, and a {@link
 * com.zw3rk.bean.consensus.leios.LeiosCommittee.Member} is only {@code (poolId, stake,
 * voterId)}. Three consensus-critical parts of the state are therefore invisible to that test: each
 * seat's verification key, this bean's own signing keys, and the quorum denominator
 * {@code totalActiveStake} that {@link com.zw3rk.bean.consensus.leios.LeiosVoteTally} divides
 * by for the exact τ comparison.
 *
 * <p><b>This is not hypothetical.</b> The first case below is what happened on the live network:
 * BEAN1/2/4/5 were re-registered with a metadata-only update that silently dropped their {@code
 * leios_key} — same pledge, same stake, same seat. Every {@code Member} compared equal, so a refresh
 * would have declined to swap and the node would have kept voting with a key that was no longer
 * registered on chain, emitting votes nothing could verify.
 */
final class Regression_refresh_noop_ignores_key_and_denominator_changes {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n * 7 + i + 1);
    }
    return b;
  }

  private static Mempool emptyMempool() {
    return new Mempool(new HashMap<>(), null, -1, 1 << 20);
  }

  private static final byte[] P0 = pool(0);
  private static final byte[] P1 = pool(1);

  /** A producer seated from {@code dist}, running pool {@code P0}. */
  private static LeiosProducerService serviceFrom(List<LeiosBlsStake> dist) {
    return LeiosProducerService.build(
            dist,
            LeiosTestStake.operators(List.of(P0)),
            List.of(P0),
            PARAMS,
            emptyMempool(),
            new LeiosProducerStore())
        .orElseThrow();
  }

  /** σ against a total that may exceed Σ(listed stake) — the ledger's real shape. */
  private static LeiosBlsStake keyed(byte[] poolId, long stake, long total) {
    return LeiosTestStake.keyed(poolId, stake, total);
  }

  private static LeiosBlsStake keyless(byte[] poolId, long stake, long total) {
    return LeiosTestStake.keyless(poolId, stake, total);
  }

  /**
   * (-) THE LIVE CASE. A local pool keeps its stake and its seat but re-registers WITHOUT a {@code
   * leios_key}. The seat is now keyless and this bean must stop voting for it — but every {@code
   * Member} is unchanged, so a members-only comparison declines the swap and the node keeps signing
   * with a withdrawn key.
   */
  @Test
  @DisplayName("(-) a local pool losing its leios_key must still swap the committee")
  void aLocalPoolLosingItsKeyMustSwap() {
    List<LeiosBlsStake> before = List.of(keyed(P0, 100, 400), keyed(P1, 300, 400));
    LeiosProducerService svc = serviceFrom(before);
    assertEquals(1, svc.localCommitteeCount(), "precondition: P0 is a keyed local voter");

    // Same stake, same seat, key withdrawn on chain.
    List<LeiosBlsStake> after = List.of(keyless(P0, 100, 400), keyed(P1, 300, 400));
    assertTrue(
        svc.refreshCommittee(after),
        "the seat is now KEYLESS — a members-only comparison misses it and keeps a withdrawn key");
    assertEquals(
        0, svc.localCommitteeCount(), "and this bean must no longer hold a votable local seat");
  }

  /**
   * (-) A REMOTE pool rotates its registered key without touching its stake. The seat table is
   * identical, but every verification key for that seat changed: keeping the old one rejects the
   * valid votes peers now cast.
   */
  @Test
  @DisplayName("(-) a remote key rotation must still swap the committee")
  void aRemoteKeyRotationMustSwap() {
    List<LeiosBlsStake> before = List.of(keyed(P0, 100, 400), keyed(P1, 300, 400));
    LeiosProducerService svc = serviceFrom(before);

    // P1 re-registers a DIFFERENT leios_key; stake and seat unchanged.
    java.math.BigInteger rotated = LeiosTestStake.secretFor(pool(99));
    LeiosBlsStake p1Rotated =
        new LeiosBlsStake(
            P1, 300, 300, 400, BlsVote.publicKey(rotated), BlsVote.possessionProof(rotated));
    assertNotEquals(
        java.util.List.of(),
        java.util.List.of(p1Rotated),
        "sanity: the rotated entry is a distinct value");

    assertTrue(
        svc.refreshCommittee(List.of(keyed(P0, 100, 400), p1Rotated)),
        "the seat's verification key changed — the committee must be swapped");
  }

  /**
   * (-) The QUORUM DENOMINATOR moves while the seats do not. τ is an exact comparison against {@code
   * totalActiveStake}, so a stale denominator can certify what the network rejects: signer stake 300
   * of 400 clears τ=3/4 exactly, but 300 of 401 does not.
   */
  @Test
  @DisplayName("(-) a change in total active stake alone must still swap the committee")
  void aTotalActiveStakeChangeMustSwap() {
    // A third pool small enough to be TRUNCATED out of the committee at σ_c = 99/100: its stake
    // counts toward totalActiveStake but it holds no seat, so its movement is invisible to any
    // Member. P1 .750 + P0 .2475 = .9975 ≥ .99 ⇒ the committee is P1, P0 and stops there.
    List<LeiosBlsStake> before =
        List.of(keyed(P0, 99, 400), keyed(P1, 300, 400), keyed(pool(2), 1, 400));
    LeiosProducerService svc = serviceFrom(before);
    assertEquals(2, svc.committeeSize(), "precondition: the tail pool is truncated, not seated");

    // The unseated tail grows by 1. Seats, their absolute stakes and their keys are all identical;
    // only the τ denominator moved, 400 → 401. Member(poolId, stake, voterId) cannot see it.
    List<LeiosBlsStake> after =
        List.of(keyed(P0, 99, 401), keyed(P1, 300, 401), keyed(pool(2), 2, 401));
    assertTrue(
        svc.refreshCommittee(after),
        "the τ denominator changed — a stale one can certify what the network rejects");
    assertEquals(2, svc.committeeSize(), "and the seat table itself is unchanged");
  }

  /** (+) The genuine no-op is still a no-op: re-observing the same distribution must not churn. */
  @Test
  @DisplayName("(+) an identical distribution is still a no-op")
  void anIdenticalDistributionIsStillANoOp() {
    List<LeiosBlsStake> dist = List.of(keyed(P0, 100, 400), keyed(P1, 300, 400));
    LeiosProducerService svc = serviceFrom(dist);
    assertEquals(
        false,
        svc.refreshCommittee(List.of(keyed(P0, 100, 400), keyed(P1, 300, 400))),
        "an equal distribution must not swap — a per-epoch re-poll must not churn the committee");
  }

  /**
   * (-) THE PRODUCTION SHAPE: stake moves OUTSIDE the listed pools.
   *
   * <p>{@code StakeSnapshots.distributionOf} sums {@code totalActiveStake} over every pool and only
   * then drops those with no VRF key at the freeze, stamping the true total into every entry's σ
   * denominator. So Σ(listed stake) is strictly less than the denominator whenever a pool was
   * dropped. Re-deriving the quorum denominator by summing the listed pools makes it too SMALL,
   * which inflates bean's signed fraction: it judges quorum reached where the network does not,
   * assembles a certificate on that basis, and peers reject the block carrying it.
   *
   * <p>Here the listed pools are unchanged and sum to 399 in both states; only the ledger total
   * moves, 400 → 401. Signed stake 300 is exactly 3/4 of 400 and short of 3/4 of 401.
   */
  @Test
  @DisplayName("(-) the quorum denominator is the ledger total, not the sum of listed pools")
  void theQuorumDenominatorIsTheLedgerTotal() {
    List<LeiosBlsStake> before = List.of(keyed(P0, 99, 400), keyed(P1, 300, 400));
    LeiosProducerService svc = serviceFrom(before);
    assertEquals(
        400,
        svc.committeeTotalActiveStake(),
        "the denominator must be the ledger's published total (400), not Σ(listed) = 399");

    List<LeiosBlsStake> after = List.of(keyed(P0, 99, 401), keyed(P1, 300, 401));
    assertTrue(
        svc.refreshCommittee(after),
        "only the ledger total moved — a summed denominator cannot see it, and τ turns on it");
    assertEquals(401, svc.committeeTotalActiveStake(), "and the new total is in force");
  }
}
