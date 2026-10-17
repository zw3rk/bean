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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRetirement;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Finding 1, test 1 — under {@code prototype-2026w36} the POOLREAP deposit refund is in the mark
 * frozen at the SAME boundary, one epoch earlier than Conway puts it.
 *
 * <p>cardano-ledger {@code 1587f21a7d1306dc590c2749a5c66232ef66aad0} gives Dijkstra its own EPOCH
 * rule ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Era.hs:213-215}) whose {@code
 * epochTransition} runs POOLREAP at {@code Rules/Epoch.hs:169} and SNAP only at {@code :234}, with
 * SNAP handed {@code epochState2} — the state AFTER the reap. Conway's rule (which Dijkstra reused
 * at bean's older pin {@code 9edd1c664}, {@code Era.hs:204}) is the other way round: {@code
 * Conway/Rules/Epoch.hs:289} hands SNAP {@code ledgerState0}, the untouched pre-boundary state.
 *
 * <p>So the very same retirement moves the refunded 500 ADA one mark earlier under w36. A mark
 * frozen entering epoch E governs leader election throughout E+1 ({@code
 * Conway/Rules/NewEpoch.hs:178,187}), so this is a one-epoch shift in the σ of whichever pool the
 * operator's reward credential delegates to — and in the σ denominator every other pool divides by.
 *
 * <p>The Conway-order pin for the identical scenario is {@code
 * Regression_poolreap_deposit_refund_sigma}; it runs under the default (W35) generation and must
 * stay green untouched. This file is its w36 twin.
 */
final class Regression_w36_poolreap_before_snap_deposit_refund {

  private static final long POOL_DEPOSIT = 500_000_000L; // 500 ADA — the Cardano poolDeposit pparam
  private static final long BASE_STAKE = 100L;
  private static final long SEED_EPOCH = 300L;
  private static final long RETIRE_EPOCH = 301L; // the epoch the boundary under test enters

  private static final byte[] RETIRING = filled(28, 0xD0);
  private static final byte[] KEEPER = filled(28, 0xD1);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  /** A CIP-19 base address whose staking credential is {@code key(stakeByte)}. */
  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    a[0] = 0x00;
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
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

  /**
   * RETIRING (reward account = credential 0x96) and KEEPER; 0x96 is registered, delegates to KEEPER
   * and holds {@link #BASE_STAKE} of UTxO. Seeded at {@link #SEED_EPOCH} with empty snapshots, so
   * every distribution read below comes from a mark this state froze itself. The retirement is
   * already pending when the boundary runs.
   */
  private static LedgerState scenario(LeiosPrototype prototype) {
    LedgerState s = new LedgerState();
    s.setLeiosPrototype(prototype);
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(key(0x96)),
            List.of(),
            List.of(
                new PoolRegistration(RETIRING, filled(32, 0xDA), pp(0x96)),
                new PoolRegistration(KEEPER, filled(32, 0xDB), pp(0x95))),
            List.of()));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(key(0x96), KEEPER)),
            List.of(),
            List.of(),
            List.of(),
            List.of()));
    s.applyTransaction(produce(0x11, 0x96, BASE_STAKE));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, SEED_EPOCH);
    s.seedPoolDeposit(POOL_DEPOSIT);
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRetirement(RETIRING, RETIRE_EPOCH))));
    return s;
  }

  private static long sigmaAtEpoch(LedgerState s, long epoch, byte[] poolId) {
    return s.poolDistributionForEpoch(epoch).orElseThrow().pools().stream()
        .filter(p -> Arrays.equals(p.poolId(), poolId))
        .mapToLong(PoolDistribution.PoolStake::stakeNumerator)
        .findFirst()
        .orElse(0L);
  }

  /**
   * (+) w36: POOLREAP precedes SNAP, so the mark frozen at the reap boundary already carries the
   * refund. That mark governs epoch {@code RETIRE_EPOCH + 1}.
   */
  @Test
  void aW36ReapRefundIsInTheMarkFrozenAtTheSameBoundary() {
    LedgerState s = scenario(LeiosPrototype.W36);

    s.tickEpoch(); // 300 -> 301: POOLREAP (refund), THEN SNAP

    assertEquals(RETIRE_EPOCH, s.currentEpoch(), "one boundary crossed");
    assertEquals(
        BASE_STAKE + POOL_DEPOSIT,
        sigmaAtEpoch(s, RETIRE_EPOCH + 1, KEEPER),
        "Dijkstra EPOCH (Rules/Epoch.hs:169 POOLREAP, :234 SNAP): the refunded pool deposit is in"
            + " the mark frozen at the reap boundary, not the next one");
    assertEquals(
        BASE_STAKE + POOL_DEPOSIT,
        s.poolDistributionForEpoch(RETIRE_EPOCH + 1).orElseThrow().totalActiveStake(),
        "and it raises the σ denominator every pool divides by at the same boundary");
  }

  /**
   * (−) w35 companion: the identical scenario under the deployed generation keeps Conway's timing —
   * the refund is one mark later. This is the pairing that proves the reorder is gated and not
   * global.
   */
  @Test
  void aW35ReapRefundStillWaitsForTheNextMark() {
    LedgerState s = scenario(LeiosPrototype.NONE);

    s.tickEpoch(); // 300 -> 301: SNAP, THEN POOLREAP

    assertEquals(
        BASE_STAKE,
        sigmaAtEpoch(s, RETIRE_EPOCH + 1, KEEPER),
        "Conway EPOCH (Rules/Epoch.hs:289 SNAP first): the mark frozen at the reap boundary"
            + " predates the refund");

    s.tickEpoch(); // 301 -> 302: the next mark carries it
    assertEquals(
        BASE_STAKE + POOL_DEPOSIT,
        sigmaAtEpoch(s, RETIRE_EPOCH + 2, KEEPER),
        "under w35 the refund arrives exactly one mark later than under w36");
  }
}
