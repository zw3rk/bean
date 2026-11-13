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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRetirement;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Finding 1, test 11 — the production-shape gate, in the {@code SyntheticEnforceSoakIT} pattern the
 * "prefer synthetic soaks" directive asks for: replay a synthetic span through the SAME boundary
 * driver the from-genesis replay uses ({@link GenesisStakingReplay#advanceEpochTo}), cross two
 * boundaries with a pool retirement and an expiring gov action due at the second, and diff the
 * resulting leader-check distribution against a hand oracle for BOTH epoch rules.
 *
 * <p><b>The two arms.</b> {@link LeiosPrototype#W42} takes Dijkstra's own EPOCH order (POOLREAP and
 * the deposit returns before SNAP); {@link LeiosPrototype#NONE} keeps Conway's (SNAP first). The
 * Dijkstra order was introduced with the retired {@code prototype-2026w36} generation, which this
 * suite was first written for; {@code d3c53d17d} (clean4, W42-only world) dropped that generation
 * and moved every {@code atLeast(W36)} gate to {@code atLeast(W42)}, so W42 is now the only arm
 * that runs the Dijkstra order ({@code LedgerState#tickEpoch}). The hand oracle below is the
 * arithmetic of that order, not of a generation, so it carries over unchanged.
 *
 * <p>This is the offline layer-1 acceptance test for the Dijkstra EPOCH reorder. Layer 2 — the
 * settled magic-164 from-genesis replay, diffed per pool per boundary with {@code
 * -Dcardano.bean.freeze.perpool} — needs chain evidence this repository does not carry and runs
 * outside the test suite before the change goes anywhere near the producer.
 *
 * <h2>The span</h2>
 *
 * <pre>
 *   epoch 0   LIVE(A1=700) + DYING(A2=300) + LIVE(R96=100) registered and delegating;
 *             DYING scheduled to retire entering epoch 2;
 *             one tabled gov action, deposit 1000 returning to A1, expiresAfter = 0.
 *   boundary into 1   QUIET — nothing is due. Both generations must agree exactly.
 *   boundary into 2   BOTH effects fire: DYING is reaped (delegation cleared, 500 deposit
 *                     refunded to R96) and the gov deposit is returned to A1
 *                     (completed epoch 1 &gt; expiresAfter 0).
 * </pre>
 *
 * <p>Hand oracle for the mark frozen entering epoch 2, which governs leader election in epoch 3:
 * {@code 1100 − 300 + 500 + 1000 = 2300} under the Dijkstra order (W42; Dijkstra {@code
 * Rules/Epoch.hs:169-236}) and the untouched {@code 1100} under the Conway order (NONE; Conway
 * {@code Rules/Epoch.hs:289-359}).
 */
final class SyntheticDijkstraEpochOrderIT {

  private static final long POOL_DEPOSIT = 500L;
  private static final long GOV_DEPOSIT = 1_000L;

  private static final byte[] LIVE = filled(28, 0xC1);
  private static final byte[] DYING = filled(28, 0xC2);
  private static final String DYING_HEX = HexFormat.of().formatHex(DYING);
  private static final Governance.GovActionId ID = new Governance.GovActionId(filled(32, 0x01), 0);

  /** base 1100, − the reaped pool's 300, + the 500 refund, + the 1000 returned deposit. */
  private static final long DIJKSTRA_ORDER_EPOCH3_TOTAL = 2_300L;

  /** Conway freezes before all three, so epoch 3 is governed by the untouched base. */
  private static final long CONWAY_ORDER_EPOCH3_TOTAL = 1_100L;

  /** The quiet boundary's mark — identical under both epoch rules. */
  private static final long EPOCH2_TOTAL = 1_100L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    a[0] = 0x00;
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  private static byte[] rewardAccount(int stakeByte) {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    Arrays.fill(a, 1, 29, (byte) stakeByte);
    return a;
  }

  private static Transaction produce(int txByte, int stakeByte, long coin) {
    return new Transaction(
        filled(32, txByte),
        List.of(),
        List.of(new Transaction.Output(baseAddress(stakeByte), Transaction.Value.ada(coin))),
        0L);
  }

  private static PoolParameters pp(int rewardAcctByte) {
    return new PoolParameters(
        1_000L, 340L, Ratio.of(1, 50), key(rewardAcctByte), List.of(key(0x77)));
  }

  private record Span(GenesisStakingReplay replay, LedgerState ledger, EpochSchedule epochs) {}

  /** The identical synthetic span, folded by a state armed for {@code prototype}. */
  private static Span span(LeiosPrototype prototype) {
    LedgerState ls = new LedgerState();
    ls.setLeiosPrototype(prototype);
    EpochSchedule epochs = EpochSchedule.forNetwork("preview");
    GenesisStakingReplay replay = new GenesisStakingReplay(ls, new GovernanceTracker(), epochs);
    replay.seedGenesis(); // empty mark/set/go at epoch 0

    ls.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(key(0xA1), key(0xA2), key(0x96)),
            List.of(),
            List.of(
                new PoolRegistration(LIVE, filled(32, 0xCA), pp(0x95)),
                new PoolRegistration(DYING, filled(32, 0xCB), pp(0x96))),
            List.of()));
    ls.applyStakeCerts(
        new TxStakeCerts(
            List.of(
                new PoolDelegation(key(0xA1), LIVE),
                new PoolDelegation(key(0xA2), DYING),
                new PoolDelegation(key(0x96), LIVE)),
            List.of(),
            List.of(),
            List.of(),
            List.of()));
    ls.applyTransaction(produce(0x21, 0xA1, 700L));
    ls.applyTransaction(produce(0x22, 0xA2, 300L));
    ls.applyTransaction(produce(0x23, 0x96, 100L));
    ls.seedPots(new Pots(5_000L, 9_000L, 0L));
    ls.seedPoolDeposit(POOL_DEPOSIT);
    ls.seedProposalDeposits(
        Map.of(
            ID,
            new Governance.ProposalProcedure(
                GOV_DEPOSIT, rewardAccount(0xA1), new Governance.GovAction.InfoAction())),
        Map.of(ID, 0L)); // returns at the boundary into epoch 2 (completed 1 > 0)
    ls.applyStakeCerts(
        new TxStakeCerts(
            List.of(), List.of(), List.of(), List.of(), List.of(new PoolRetirement(DYING, 2L))));
    return new Span(replay, ls, epochs);
  }

  private static long sigmaNumerator(PoolDistribution pd, byte[] poolId) {
    return pd.pools().stream()
        .filter(p -> Arrays.equals(p.poolId(), poolId))
        .mapToLong(PoolDistribution.PoolStake::stakeNumerator)
        .findFirst()
        .orElse(0L);
  }

  @Test
  void aW42ReplaySpanMatchesTheDijkstraOrderHandOracle() {
    Span s = span(LeiosPrototype.W42);

    s.replay().advanceEpochTo(s.epochs().firstSlotOf(1)); // quiet boundary
    assertEquals(1L, s.ledger().currentEpoch());
    assertEquals(
        EPOCH2_TOTAL,
        s.ledger().poolDistributionForEpoch(2L).orElseThrow().totalActiveStake(),
        "a quiet boundary is untouched by the reorder");

    s.replay().advanceEpochTo(s.epochs().firstSlotOf(2)); // reap + deposit return
    assertEquals(2L, s.ledger().currentEpoch());

    PoolDistribution epoch3 = s.ledger().poolDistributionForEpoch(3L).orElseThrow();
    assertEquals(
        DIJKSTRA_ORDER_EPOCH3_TOTAL,
        epoch3.totalActiveStake(),
        "the production boundary driver freezes the hand-computed Dijkstra-order total: base 1100,"
            + " minus the reaped pool's 300, plus the 500 refund and the 1000 returned deposit");
    assertEquals(
        DIJKSTRA_ORDER_EPOCH3_TOTAL, sigmaNumerator(epoch3, LIVE), "all of it sits on LIVE");
    assertEquals(0L, sigmaNumerator(epoch3, DYING), "the reaped pool has no leader-check entry");
    assertFalse(s.ledger().isPoolRegistered(DYING_HEX), "and is gone from the live registration");
    assertFalse(s.ledger().proposalDeposits().containsKey(ID), "the deposit is untracked");
  }

  @Test
  void theIdenticalSpanWithoutLeiosReproducesTheConwayOrder() {
    Span s = span(LeiosPrototype.NONE);

    s.replay().advanceEpochTo(s.epochs().firstSlotOf(1));
    assertEquals(
        EPOCH2_TOTAL,
        s.ledger().poolDistributionForEpoch(2L).orElseThrow().totalActiveStake(),
        "the quiet boundary agrees with the W42 run");

    s.replay().advanceEpochTo(s.epochs().firstSlotOf(2));

    PoolDistribution epoch3 = s.ledger().poolDistributionForEpoch(3L).orElseThrow();
    assertEquals(
        CONWAY_ORDER_EPOCH3_TOTAL,
        epoch3.totalActiveStake(),
        "Conway's order freezes before all three effects, the values a node without --leios"
            + " (generation NONE) must keep");
    assertEquals(800L, sigmaNumerator(epoch3, LIVE), "A1 700 + R96 100");
    assertEquals(300L, sigmaNumerator(epoch3, DYING), "the retiring pool still holds its entry");

    s.replay().advanceEpochTo(s.epochs().firstSlotOf(3));
    assertEquals(
        DIJKSTRA_ORDER_EPOCH3_TOTAL,
        s.ledger().poolDistributionForEpoch(4L).orElseThrow().totalActiveStake(),
        "under the Conway order the Dijkstra-order total arrives exactly one mark later — the"
            + " one-epoch lag this finding is about");
  }

  @Test
  void bothEpochRulesAgreeOnEveryQuietBoundaryOfTheSpan() {
    Span conway = span(LeiosPrototype.NONE);
    Span w42 = span(LeiosPrototype.W42);

    conway.replay().advanceEpochTo(conway.epochs().firstSlotOf(1));
    w42.replay().advanceEpochTo(w42.epochs().firstSlotOf(1));

    assertEquals(
        conway.ledger().poolDistributionForEpoch(1L).orElseThrow().totalActiveStake(),
        w42.ledger().poolDistributionForEpoch(1L).orElseThrow().totalActiveStake());
    assertEquals(
        conway.ledger().poolDistributionForEpoch(2L).orElseThrow().totalActiveStake(),
        w42.ledger().poolDistributionForEpoch(2L).orElseThrow().totalActiveStake());
    assertEquals(
        conway.ledger().rewardBalanceOf(key(0x96)), w42.ledger().rewardBalanceOf(key(0x96)));
    assertTrue(
        conway.ledger().isPoolRegistered(DYING_HEX) && w42.ledger().isPoolRegistered(DYING_HEX),
        "nothing retired at the quiet boundary under either epoch rule");
  }
}
