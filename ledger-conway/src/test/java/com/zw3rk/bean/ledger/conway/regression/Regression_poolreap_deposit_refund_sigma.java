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
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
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
 * Regression — a retiring stake pool's registration deposit is refunded to its reward account at
 * the epoch boundary (POOLREAP), raising that credential's σ in the <em>next</em> frozen mark. This
 * is the σ reward half — invisible to a UTxO-only check — and the same class as the #158
 * gov-deposit return; bean's {@code reapRetiredPools} previously dropped a retiring pool but never
 * refunded its deposit, systematically under-counting the operator's reward credential's σ after a
 * retirement.
 *
 * <p>Verified against cardano-ledger source:
 *
 * <ul>
 *   <li>{@code eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/PoolReap.hs:145-178} — the
 *       retired pool's deposit is refunded to its registered reward-account credential ({@code
 *       ppRewardAcnt}) if still registered, else it is unclaimed and goes to the treasury.
 *   <li>{@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:257-269} — EPOCH runs SNAP
 *       (freeze mark) <em>before</em> POOLREAP, so the refund lands in the <em>next</em> mark,
 *       never the one frozen at the same boundary.
 * </ul>
 *
 * <p>Synthetic ground truth (no oracle): every credential's UTxO/reward/delegation and the pool
 * deposit are defined, so the per-pool σ is known by construction.
 */
final class Regression_poolreap_deposit_refund_sigma {

  private static final long POOL_DEPOSIT = 500_000_000L; // 500 ADA — the Cardano poolDeposit pparam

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

  /** Pool params whose reward-account credential is {@code key(rewardAcctByte)}. */
  private static PoolParameters pp(int rewardAcctByte) {
    return new PoolParameters(
        1_000L, 340L, Ratio.of(1, 50), key(rewardAcctByte), List.of(key(0x77)));
  }

  private static final byte[] RETIRING = filled(28, 0xD0); // the pool that retires
  private static final byte[] KEEPER = filled(28, 0xD1); // a pool that stays, to read σ off of

  private static long sigmaAtEpoch(LedgerState s, long epoch, byte[] poolId) {
    return s.poolDistributionForEpoch(epoch).orElseThrow().pools().stream()
        .filter(p -> Arrays.equals(p.poolId(), poolId))
        .mapToLong(PoolDistribution.PoolStake::stakeNumerator)
        .findFirst()
        .orElse(0L);
  }

  /**
   * Base scenario: RETIRING pool (reward account = key 0x96), KEEPER pool, and the reward-account
   * credential 0x96 registered + delegating to KEEPER with a 100-lovelace UTxO. Seeded at epoch
   * 300.
   */
  private static LedgerState scenario() {
    LedgerState s = new LedgerState();
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(key(0x96)), // register the pool's reward-account credential
            List.of(),
            List.of(
                new PoolRegistration(RETIRING, filled(32, 0xDA), pp(0x96)),
                new PoolRegistration(KEEPER, filled(32, 0xDB), pp(0x95))),
            List.of()));
    // 0x96 delegates to KEEPER, so the refund credited to 0x96 shows up in KEEPER's σ.
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(key(0x96), KEEPER)),
            List.of(),
            List.of(),
            List.of(),
            List.of()));
    s.applyTransaction(produce(0x11, 0x96, 100L));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, 300L);
    return s;
  }

  /** POSITIVE: the retired pool's deposit is refunded to its (registered) reward account's σ. */
  @Test
  void retiredPoolDepositIsRefundedToItsRewardAccountSigma() {
    LedgerState s = scenario();
    s.seedPoolDeposit(POOL_DEPOSIT);
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRetirement(RETIRING, 301L)))); // retires entering epoch 301
    // 300->301: SNAP freezes the mark (0x96 = 100), then POOLREAP refunds 500 ADA to 0x96.
    s.tickEpoch();
    s.tickEpoch(); // 301->302: the next mark now carries the refunded deposit
    assertEquals(
        100L + POOL_DEPOSIT,
        sigmaAtEpoch(s, 303L, KEEPER),
        "retired pool's deposit refunded to its reward account raises that credential's σ");
  }

  /**
   * NEGATIVE (timing): the refund is NOT in the mark frozen at the SAME boundary as the reap — SNAP
   * precedes POOLREAP, so it only appears one boundary later.
   */
  @Test
  void refundIsNotInTheMarkFrozenAtTheReapBoundary() {
    LedgerState s = scenario();
    s.seedPoolDeposit(POOL_DEPOSIT);
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRetirement(RETIRING, 301L))));
    s.tickEpoch(); // 300->301: mark frozen BEFORE the reap refund
    assertEquals(
        100L,
        sigmaAtEpoch(s, 302L, KEEPER),
        "the mark frozen at the reap boundary predates the refund (SNAP before POOLREAP)");
  }

  /**
   * NEGATIVE: when the reward-account credential has DE-REGISTERED, the deposit is unclaimed and
   * goes to the treasury, NOT to any pool's σ (cardano-ledger PoolReap.hs:145-152/173-174).
   */
  @Test
  void deregisteredRewardAccountSendsDepositToTreasuryNotSigma() {
    LedgerState s = scenario();
    s.seedPoolDeposit(POOL_DEPOSIT);
    s.seedPots(new Pots(1_000L, 0L, 0L)); // treasury = 1000
    // 0x96 de-registers (its delegation to KEEPER also drops) before the pool retires.
    s.applyStakeCerts(
        new TxStakeCerts(List.of(), List.of(), List.of(key(0x96)), List.of(), List.of()));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRetirement(RETIRING, 301L))));
    s.tickEpoch(); // 300->301: reap RETIRING; reward account gone → deposit to treasury
    s.tickEpoch(); // 301->302
    assertEquals(
        0L,
        sigmaAtEpoch(s, 303L, KEEPER),
        "de-registered reward account gets no σ credit (0x96 no longer delegates)");
    assertEquals(
        1_000L + POOL_DEPOSIT,
        s.pots().orElseThrow().treasury(),
        "unclaimed deposit goes to the treasury");
  }

  /** EDGE: an unseeded {@code poolDeposit} refunds nothing (and must not throw). */
  @Test
  void unseededPoolDepositRefundsNothing() {
    LedgerState s = scenario(); // no seedPoolDeposit
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRetirement(RETIRING, 301L))));
    s.tickEpoch();
    s.tickEpoch();
    assertEquals(
        100L,
        sigmaAtEpoch(s, 303L, KEEPER),
        "no poolDeposit seeded ⇒ no refund (σ unchanged), no crash");
  }
}
