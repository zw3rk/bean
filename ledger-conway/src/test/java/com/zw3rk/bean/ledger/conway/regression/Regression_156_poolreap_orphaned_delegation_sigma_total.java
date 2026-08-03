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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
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
 * Regression for <b>#156</b> — POOLREAP must <b>clear the delegations pointing at a reaped
 * pool</b>, or every <em>other</em> pool's σ is diluted by stake the ledger no longer counts as
 * active.
 *
 * <p><b>The defect.</b> {@code LedgerState.reapRetiredPools} dropped a retired pool from {@code
 * registeredPools} / {@code poolParams} / {@code pendingRetirements} and refunded its deposit, but
 * left its delegators in the live {@code delegations} map. Every subsequent {@code
 * freezeLiveSnapshot} therefore froze those orphaned credentials into the {@code mark}, and {@code
 * StakeSnapshots.distributionOf} sums <em>every</em> bucket of {@code stakeByPool()} into {@code
 * totalActiveStake} — deliberately, so a pool that is merely absent from the frozen pool set still
 * contributes to the denominator (WP12). A reaped pool's delegators are a different case: upstream
 * has already removed their delegation, so they are not active stake at all.
 *
 * <p><b>Verified against cardano-ledger source</b> ({@code cardano-ledger-core-1.20.0.0}):
 *
 * <ul>
 *   <li>{@code eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/PoolReap.hs} —
 *       {@code poolReapTransition} ends with {@code certDStateL . accountsL %~
 *       removeStakePoolDelegations (delegsToClear cs retired) . addToBalanceAccounts refunds},
 *       where {@code delegsToClear cState pools = foldMap spsDelegators $ Map.restrictKeys
 *       (psStakePools) pools}. Every delegator of a retiring pool loses its stake-pool delegation.
 *   <li>{@code libs/cardano-ledger-core/src/Cardano/Ledger/State/Account.hs:255-265} —
 *       {@code removeStakePoolDelegations} sets {@code stakePoolDelegation := Nothing} and nothing
 *       else; the account, its balance and its deposit survive (the rule even asserts "PoolReap may
 *       not create or remove account addresses").
 *   <li>{@code libs/cardano-ledger-core/src/Cardano/Ledger/State/Stake.hs:141-156} — {@code
 *       ActiveStake} holds "only credentials that are registered, <b>delegated</b>, and have
 *       non-zero stake", and {@code ssTotalActiveStake = sumAllActiveStake ssActiveStake}. A
 *       credential with no delegation is therefore absent from the leader-election denominator.
 *   <li>{@code libs/cardano-ledger-core/src/Cardano/Ledger/State/SnapShots.hs:195-212,446-462} —
 *       {@code spssStakeRatio = poolStake / ssTotalActiveStake} is the σ the Praos threshold uses.
 * </ul>
 *
 * <p><b>Why it is consensus-critical.</b> The error is in the <em>denominator</em>, so it lowers σ
 * for <b>every</b> pool at once: {@code 1 − (1 − f)^σ} comes out too small and a canonical block
 * whose leader value lands in the resulting band is rejected as {@code HEADER_CRYPTO}. That is the
 * #156 wedge the {@code -Dcardano.bean.peer.leadership.off} kill-switch masks. The inflation is
 * monotone — every reap adds to it and nothing removes it — and it only becomes load-bearing at an
 * epoch boundary, when the inflated self-frozen {@code mark} rotates into the {@code set}.
 *
 * <p><b>Timing.</b> The EPOCH rule runs SNAP <em>before</em> POOLREAP, so the mark frozen at the
 * very boundary that reaps the pool still carries the orphaned stake; only the <em>next</em> mark
 * drops it. Both directions are pinned below so a fix cannot clear the delegations too early.
 *
 * <p>Synthetic ground truth (no oracle, per CLAUDE.md): every credential's UTxO stake and
 * delegation is defined here, so the frozen per-pool σ and the total are known by construction.
 */
final class Regression_156_poolreap_orphaned_delegation_sigma_total {

  /** The pool that survives — the one whose σ the false-reject would hit. */
  private static final byte[] LIVE = filled(28, 0xE0);

  /** The pool that retires entering epoch 301. */
  private static final byte[] DYING = filled(28, 0xE1);

  private static final long LIVE_STAKE = 700L;
  private static final long DYING_STAKE = 300L;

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

  private static LedgerPoint pt(long slot) {
    return new LedgerPoint(slot, filled(32, (int) slot));
  }

  /**
   * Two registered pools at epoch 300: LIVE with delegator {@code 0xA1} (700 lovelace) and DYING
   * with delegator {@code 0xA2} (300 lovelace). All three frozen snapshots start empty, so every
   * distribution read below comes from a mark bean froze itself.
   */
  private static LedgerState scenario() {
    LedgerState s = new LedgerState();
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(key(0xA1), key(0xA2)),
            List.of(),
            List.of(
                new PoolRegistration(LIVE, filled(32, 0xEA), pp(0x95)),
                new PoolRegistration(DYING, filled(32, 0xEB), pp(0x96))),
            List.of()));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(key(0xA1), LIVE), new PoolDelegation(key(0xA2), DYING)),
            List.of(),
            List.of(),
            List.of(),
            List.of()));
    s.applyTransaction(produce(0x21, 0xA1, LIVE_STAKE));
    s.applyTransaction(produce(0x22, 0xA2, DYING_STAKE));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, 300L);
    return s;
  }

  private static void retireDyingAt(LedgerState s, long epoch) {
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(), List.of(), List.of(), List.of(), List.of(new PoolRetirement(DYING, epoch))));
  }

  private static PoolDistribution pdAt(LedgerState s, long epoch) {
    return s.poolDistributionForEpoch(epoch).orElseThrow();
  }

  private static long sigmaNumerator(PoolDistribution pd, byte[] poolId) {
    return pd.pools().stream()
        .filter(p -> Arrays.equals(p.poolId(), poolId))
        .mapToLong(PoolDistribution.PoolStake::stakeNumerator)
        .findFirst()
        .orElse(0L);
  }

  /**
   * NEGATIVE (the bug): once the pool is reaped its delegator is no longer active stake, so the
   * next frozen mark's {@code totalActiveStake} — the σ denominator every pool divides by — must be
   * 700, not 1000. With the orphaned delegation retained, LIVE's σ reads 700/1000 instead of the
   * correct 700/700: a 30 % dilution of the leader threshold for a pool that did nothing.
   */
  @Test
  void aReapedPoolsDelegatorMustLeaveTheSigmaDenominator() {
    LedgerState s = scenario();
    retireDyingAt(s, 301L);
    s.tickEpoch(); // 300→301: SNAP freezes the mark, then POOLREAP reaps DYING
    s.tickEpoch(); // 301→302: the first mark frozen AFTER the reap — it governs epoch 303

    PoolDistribution governingEpoch303 = pdAt(s, 303L);
    assertEquals(
        LIVE_STAKE,
        governingEpoch303.totalActiveStake(),
        "a reaped pool's delegator is no longer delegated, so it must not inflate the σ"
            + " denominator (cardano-ledger PoolReap removeStakePoolDelegations)");
    assertEquals(
        LIVE_STAKE,
        sigmaNumerator(governingEpoch303, LIVE),
        "the surviving pool keeps its own stake");
    assertEquals(
        0L,
        sigmaNumerator(governingEpoch303, DYING),
        "the reaped pool has no nesPd entry once a post-reap snapshot governs");
  }

  /**
   * NEGATIVE (timing): the EPOCH rule runs SNAP <em>before</em> POOLREAP, so the mark frozen at the
   * same boundary that reaps DYING still carries its delegator. A fix must not clear the
   * delegations ahead of the freeze — that would drop stake the network still counts for one more
   * epoch and produce the opposite error.
   */
  @Test
  void theMarkFrozenAtTheReapBoundaryStillCountsTheDelegator() {
    LedgerState s = scenario();
    retireDyingAt(s, 301L);
    s.tickEpoch(); // 300→301: mark frozen BEFORE the reap; it governs epoch 302

    assertEquals(
        LIVE_STAKE + DYING_STAKE,
        pdAt(s, 302L).totalActiveStake(),
        "SNAP precedes POOLREAP: the mark frozen at the reap boundary still has both delegators");
  }

  /**
   * POSITIVE (account survival): {@code removeStakePoolDelegations} nulls only the stake-pool
   * delegation. The orphaned credential stays a registered staker with its reward balance intact,
   * so a later re-delegation resurrects exactly the stake it had — and the POOLREAP assertion
   * "PoolReap may not create or remove account addresses" holds.
   */
  @Test
  void theOrphanedCredentialStaysRegisteredWithItsRewardBalance() {
    LedgerState s = scenario();
    retireDyingAt(s, 301L);
    s.tickEpoch();

    assertTrue(
        s.isRegistered(key(0xA2)), "POOLREAP clears the delegation, never the account itself");
    assertEquals(
        DYING_STAKE,
        s.utxoStakeOf(key(0xA2)),
        "its UTxO stake is untouched — only its delegation is gone");
    assertFalse(s.isPoolRegistered(hexOf(DYING)), "the pool itself is reaped");
  }

  /**
   * POSITIVE (reversibility): a reorg across the boundary that reaped the pool must restore both
   * the pool <em>and</em> its delegators, so the re-applied chain re-freezes an identical mark.
   * This is the guard on the fix: a delegation clear that forgets its inverse would make the σ
   * denominator a function of the node's reorg history rather than of the chain — literally the
   * "wrong, <em>non-deterministic</em> stake total" the #156 kill-switch comment names.
   */
  @Test
  void aReorgAcrossTheReapBoundaryRestoresTheDelegation() {
    LedgerState s = scenario();
    s.enableJournal(10);

    s.beginBlock(pt(100));
    retireDyingAt(s, 301L);
    s.tickEpoch(); // 300→301 inside the block's undo frame: freeze, reap, clear the delegation
    s.commitBlock();
    assertFalse(s.isPoolRegistered(hexOf(DYING)), "the boundary reaped the pool");

    s.rollbackTo(pt(0)); // the reorg undoes the whole boundary
    assertTrue(s.isPoolRegistered(hexOf(DYING)), "rollback restores the reaped pool");
    assertEquals(300L, s.currentEpoch(), "rollback restores the pre-tick epoch");

    // Re-freeze from the restored state: with no retirement pending, both delegators are active.
    s.tickEpoch(); // 300→301
    s.tickEpoch(); // 301→302 → this mark governs epoch 303
    assertEquals(
        LIVE_STAKE + DYING_STAKE,
        pdAt(s, 303L).totalActiveStake(),
        "with the retirement rolled back the delegator is active again — the denominator is a"
            + " function of the chain, not of the reorg history");
  }

  private static String hexOf(byte[] poolId) {
    return java.util.HexFormat.of().formatHex(poolId);
  }
}
