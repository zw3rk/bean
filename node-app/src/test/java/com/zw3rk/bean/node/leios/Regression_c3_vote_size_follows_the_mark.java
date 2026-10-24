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

import com.zw3rk.bean.consensus.leios.LeiosBlsStakeDistribution;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import java.util.HashMap;
import java.util.List;
import java.util.function.LongFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * C3-VOTE. Upstream seats the committee of epoch {@code E} with the {@code leiosCommitteeSize}
 * captured on the mark (the size in force in {@code E-1}) and reads τ from epoch {@code E}. The
 * certificate path already does that. The vote path must seat the same top-N, at boot and on
 * refresh, and must keep epoch {@code E}'s τ.
 *
 * <p>Pools are stake-ordered {@code A > B > C > D}. A size of 2 seats A,B. A size of 4 seats all
 * four. W35 does not read the size.
 */
final class Regression_c3_vote_size_follows_the_mark {

  private static final EpochSchedule EPOCHS = EpochSchedule.fromGenesis(86_400);

  /** The epoch a size change is enacted into. Its committee still uses the previous size. */
  private static final long E = 5;

  private static final long SLOT_IN_E = E * 86_400L + 100;

  /** In force before {@code E}: committee size 2, τ = 3/4. */
  private static final LeiosParams MARK =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4, 2, 10);

  /** Enacted at the boundary into {@code E}: committee size 4, τ = 4/5. */
  private static final LeiosParams ENACTED =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 4, 5, 4, 10);

  /** No size change from {@code MARK}, but a different τ, so a stable size cannot hide a τ slip. */
  private static final LeiosParams SAME_SIZE_NEW_TAU =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 1, 2, 2, 10);

  private static final byte[] A = pool(1);
  private static final byte[] B = pool(2);
  private static final byte[] C = pool(3);
  private static final byte[] D = pool(4);

  private static byte[] pool(int n) {
    byte[] id = new byte[28];
    for (int i = 0; i < id.length; i++) {
      id[i] = (byte) (n * 17 + i + 3);
    }
    return id;
  }

  @AfterEach
  void resetPrototype() {
    LeiosPrototype.resetForTesting();
  }

  /**
   * (−) A size enacted at the boundary into {@code E} must not reseat the vote committee during
   * {@code E}. Upstream and the cert committee still seat the top 2. τ is already the new one.
   */
  @Test
  void aSizeChangeIsSeatedOneEpochLaterAndTauIsCurrent() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    LongFunction<LeiosParams> paramsFor = epoch -> epoch >= E ? ENACTED : MARK;
    LeiosBlsStakeDistribution dist = stakes();
    LeiosProducerService vote = refreshed(E, dist, paramsFor);
    LeiosCommittee cert = certCommittee(E, dist, paramsFor);

    assertEquals(
        cert.size(),
        vote.committeeSize(),
        "epoch E seats the mark's size 2, not the size 4 enacted entering E");
    assertSeated(vote, cert);
    assertFalse(vote.committeeContains(C), "C is outside the mark's top 2");
    assertFalse(vote.committeeContains(D), "D is outside the mark's top 2");
    assertEquals(ENACTED.tauNum(), vote.paramsAt(SLOT_IN_E).tauNum(), "τ numerator stays epoch E");
    assertEquals(
        ENACTED.tauDen(), vote.paramsAt(SLOT_IN_E).tauDen(), "τ denominator stays epoch E");
    assertEquals(ENACTED.tauNum(), certTauNum(E, dist, paramsFor));
    assertEquals(ENACTED.tauDen(), certTauDen(E, dist, paramsFor));
  }

  /**
   * (+) Boot builds the same committee the refresher will. The wiring passes {@link
   * LeiosProducerService#seatingParamsFor}, not epoch {@code E}'s whole parameter set.
   */
  @Test
  void bootSeatsTheMarkSizeAndKeepsEpochTau() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    LongFunction<LeiosParams> paramsFor = epoch -> epoch >= E ? ENACTED : MARK;
    LeiosBlsStakeDistribution dist = stakes();
    LeiosParams seating = LeiosProducerService.seatingParamsFor(paramsFor, E);
    assertEquals(MARK.committeeSize(), seating.committeeSize(), "boot size is the mark's");
    assertEquals(ENACTED.tauNum(), seating.tauNum(), "boot τ is epoch E's");
    assertEquals(
        ENACTED.sizeEbTx(), seating.sizeEbTx(), "only the size moves; the rest stay epoch E");
    LeiosProducerService vote = booted(E, dist, seating, paramsFor);
    LeiosCommittee cert = certCommittee(E, dist, paramsFor);
    assertEquals(cert.size(), vote.committeeSize());
    assertSeated(vote, cert);
    assertEquals(ENACTED.tauNum(), vote.paramsAt(SLOT_IN_E).tauNum());
    assertEquals(ENACTED.tauDen(), vote.paramsAt(SLOT_IN_E).tauDen());
  }

  /** (+) No size change: the seated top-N is unchanged, and τ still moves with epoch E. */
  @Test
  void aStableSizeDoesNotMoveTheCommittee() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    LongFunction<LeiosParams> paramsFor = epoch -> epoch >= E ? SAME_SIZE_NEW_TAU : MARK;
    LeiosBlsStakeDistribution dist = stakes();
    LeiosProducerService vote = refreshed(E, dist, paramsFor);
    LeiosCommittee cert = certCommittee(E, dist, paramsFor);
    assertEquals(2, vote.committeeSize());
    assertEquals(cert.size(), vote.committeeSize());
    assertSeated(vote, cert);
    assertFalse(vote.committeeContains(C));
    assertEquals(SAME_SIZE_NEW_TAU.tauNum(), vote.paramsAt(SLOT_IN_E).tauNum());
    assertEquals(SAME_SIZE_NEW_TAU.tauDen(), vote.paramsAt(SLOT_IN_E).tauDen());
    assertEquals(1, certTauNum(E, dist, paramsFor));
    assertEquals(2, certTauDen(E, dist, paramsFor));
  }

  /** (+) W35 ignores {@code committeeSize}. A governed size change does not move a seat. */
  @Test
  void w35IgnoresCommitteeSize() {
    LongFunction<LeiosParams> paramsFor = epoch -> epoch >= E ? ENACTED : MARK;
    LeiosBlsStakeDistribution dist = stakes();
    LeiosProducerService vote = refreshed(E, dist, paramsFor);
    LeiosCommittee cert = certCommittee(E, dist, paramsFor, LeiosPrototype.NONE);
    assertEquals(
        4, vote.committeeSize(), "coverage seats every pool; the enacted size is not read");
    assertEquals(cert.size(), vote.committeeSize());
    assertSeated(vote, cert);
  }

  private static void assertSeated(LeiosProducerService vote, LeiosCommittee cert) {
    for (LeiosCommittee.Member member : cert.members()) {
      assertTrue(
          vote.committeeContains(member.poolId()),
          "vote committee dropped a pool the cert committee seated at " + member.voterId());
    }
  }

  private static LeiosBlsStakeDistribution stakes() {
    return LeiosTestStake.keyed(
        List.of(
            new PoolStake(A, 400),
            new PoolStake(B, 300),
            new PoolStake(C, 200),
            new PoolStake(D, 100)));
  }

  /** The production refresh: boot under the mark, then refresh into {@code epoch}. */
  private static LeiosProducerService refreshed(
      long epoch, LeiosBlsStakeDistribution dist, LongFunction<LeiosParams> paramsFor) {
    LeiosProducerService svc = booted(epoch - 1, dist, paramsFor.apply(epoch - 1), paramsFor);
    svc.refreshCommittee(epoch, dist);
    return svc;
  }

  private static LeiosProducerService booted(
      long epoch,
      LeiosBlsStakeDistribution dist,
      LeiosParams seating,
      LongFunction<LeiosParams> paramsFor) {
    LeiosProducerService svc =
        LeiosProducerService.build(
                epoch,
                EPOCHS::epochOf,
                dist,
                LeiosTestStake.operators(List.of(A)),
                List.of(A),
                seating,
                new Mempool(new HashMap<>(), null, -1, 1 << 20),
                new LeiosProducerStore())
            .orElseThrow();
    svc.setParamsSource(paramsFor);
    return svc;
  }

  private static LeiosCommittee certCommittee(
      long epoch, LeiosBlsStakeDistribution dist, LongFunction<LeiosParams> paramsFor) {
    return certCommittee(epoch, dist, paramsFor, LeiosPrototype.W42);
  }

  private static LeiosCommittee certCommittee(
      long epoch,
      LeiosBlsStakeDistribution dist,
      LongFunction<LeiosParams> paramsFor,
      LeiosPrototype prototype) {
    return LeiosLedgerCertVerifier.fromLedger(
            () -> epoch, e -> OptionalOf(e, epoch, dist), paramsFor, prototype)
        .apply(epoch)
        .orElseThrow()
        .committee();
  }

  private static long certTauNum(
      long epoch, LeiosBlsStakeDistribution dist, LongFunction<LeiosParams> paramsFor) {
    return certEpoch(epoch, dist, paramsFor).tauNum();
  }

  private static long certTauDen(
      long epoch, LeiosBlsStakeDistribution dist, LongFunction<LeiosParams> paramsFor) {
    return certEpoch(epoch, dist, paramsFor).tauDen();
  }

  private static LeiosLedgerCertVerifier.EpochCommittee certEpoch(
      long epoch, LeiosBlsStakeDistribution dist, LongFunction<LeiosParams> paramsFor) {
    return LeiosLedgerCertVerifier.fromLedger(
            () -> epoch, e -> OptionalOf(e, epoch, dist), paramsFor, LeiosPrototype.W42)
        .apply(epoch)
        .orElseThrow();
  }

  private static java.util.Optional<LeiosBlsStakeDistribution> OptionalOf(
      long asked, long epoch, LeiosBlsStakeDistribution dist) {
    return asked == epoch ? java.util.Optional.of(dist) : java.util.Optional.empty();
  }
}
