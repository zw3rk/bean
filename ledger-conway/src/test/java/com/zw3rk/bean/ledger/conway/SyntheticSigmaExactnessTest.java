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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #159 — a fully <b>synthetic</b> σ-exactness check: a controlled scenario where we define every
 * credential's UTxO stake, reward balance, and delegation, so the per-pool stake distribution σ is
 * <em>known by construction</em> (sum, per pool, of its delegators' {@code utxoStake + reward}). We
 * drive bean's real σ pipeline — {@code applyTransaction} (UTxO stake), {@code applyStakeCerts}
 * (register / delegate / de-register / retire), {@code seedRewards}, then {@code tickEpoch} to
 * freeze the mark — and assert {@link LedgerState#poolDistributionForEpoch} equals the
 * hand-computed truth.
 *
 * <p>This is the project's "synthesize, don't wall-clock" principle applied to σ: it pins exactness
 * with <b>no external oracle</b> (no stock cardano-node), deterministically, in CI, and exercises
 * the exact cert/tx mechanisms (spend, de-register, re-delegate, retire, invalid-tx collateral)
 * that a real-chain drift would come from — so a per-delegator σ bug shows up as a divergence here.
 */
final class SyntheticSigmaExactnessTest {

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
    Arrays.fill(a, 1, 29, (byte) 0x11); // payment (irrelevant to stake)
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

  /** Spend the (txByte,0) output and send {@code coin} on to {@code toStakeByte}. */
  private static Transaction spend(int spendTxByte, int srcTxByte, int toStakeByte, long coin) {
    return new Transaction(
        filled(32, spendTxByte),
        List.of(new Transaction.Input(filled(32, srcTxByte), 0)),
        List.of(new Transaction.Output(baseAddress(toStakeByte), Transaction.Value.ada(coin))),
        0L);
  }

  private static PoolParameters pp(int rewardAcctByte) {
    return new PoolParameters(
        1_000L, 340L, Ratio.of(1, 50), key(rewardAcctByte), List.of(key(0x77)));
  }

  private static TxStakeCerts certs(
      List<PoolDelegation> dels, List<Credential> regs, List<Credential> deregs) {
    return new TxStakeCerts(dels, regs, deregs, List.of(), List.of());
  }

  /** The σ (absolute frozen stake) bean assigns to {@code poolId} in the frozen mark. */
  private static long sigmaOf(LedgerState s, byte[] poolId) {
    return s.poolDistributionForEpoch(s.currentEpoch() + 1).orElseThrow().pools().stream()
        .filter(p -> Arrays.equals(p.poolId(), poolId))
        .mapToLong(PoolDistribution.PoolStake::stakeNumerator)
        .findFirst()
        .orElse(0L);
  }

  /** A tx whose only effect is withdrawing {@code coin} from {@code rewardAccount}. */
  private static Transaction withdraw(int txByte, byte[] rewardAccount, long coin) {
    return new Transaction(
        filled(32, txByte),
        List.of(),
        List.of(),
        0L,
        coin,
        0L,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        0L,
        List.of(),
        List.of(new Transaction.Withdrawal(rewardAccount, coin)));
  }

  /** The testnet stake-key reward account (CIP-19 type 14) of {@code key(stakeByte)}. */
  private static byte[] rewardAccount(int stakeByte) {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0; // type 14 (stake key), network 0 (testnet)
    Arrays.fill(a, 1, 29, (byte) stakeByte);
    return a;
  }

  private static final byte[] POOL_A = filled(28, 0xAA);
  private static final byte[] POOL_B = filled(28, 0xBB);

  /** Register A + B, register stake keys D1..D4, delegate D1,D2→A, D3→B (D4 stays undelegated). */
  private static LedgerState scenario() {
    LedgerState s = new LedgerState();
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(key(0x11), key(0x22), key(0x33), key(0x44)),
            List.of(),
            List.of(
                new PoolRegistration(POOL_A, filled(32, 0xBA), pp(0x91)),
                new PoolRegistration(POOL_B, filled(32, 0xBC), pp(0x92))),
            List.of()));
    s.applyStakeCerts(
        certs(
            List.of(
                new PoolDelegation(key(0x11), POOL_A),
                new PoolDelegation(key(0x22), POOL_A),
                new PoolDelegation(key(0x33), POOL_B)),
            List.of(),
            List.of()));
    // UTxO stake: D1=100, D2=200, D3=50, D4=999 (D4 undelegated → must not count).
    s.applyTransaction(produce(0xA1, 0x11, 100L));
    s.applyTransaction(produce(0xA2, 0x22, 200L));
    s.applyTransaction(produce(0xA3, 0x33, 50L));
    s.applyTransaction(produce(0xA4, 0x44, 999L));
    // Reward balances: D1=5, D3=10.
    s.seedRewards(Map.of(key(0x11), 5L, key(0x33), 10L));
    return s;
  }

  private static void freeze(LedgerState s) {
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, 300L);
    s.tickEpoch(); // freeze the live state into the new mark
  }

  @Test
  void perPoolSigmaIsExactlyTheSumOfDelegatorUtxoStakePlusRewards() {
    LedgerState s = scenario();
    freeze(s);
    // A = D1(100+5) + D2(200+0) = 305; B = D3(50+10) = 60; D4 (undelegated 999) excluded.
    assertEquals(305L, sigmaOf(s, POOL_A), "pool A σ = Σ delegators (utxo + reward)");
    assertEquals(60L, sigmaOf(s, POOL_B), "pool B σ");
    assertEquals(
        365L,
        s.poolDistributionForEpoch(s.currentEpoch() + 1).orElseThrow().totalActiveStake(),
        "total active stake excludes the undelegated whale");
  }

  @Test
  void spendingADelegatorsUtxoLowersItsPoolSigma() {
    LedgerState s = scenario();
    s.applyTransaction(
        spend(0xC1, 0xA1, 0x55, 70L)); // D1 spends its 100, 70 to an undelegated addr
    freeze(s);
    // D1's UTxO stake is now 0 (its only output spent) ⇒ A = D1(0+5) + D2(200) = 205.
    assertEquals(205L, sigmaOf(s, POOL_A), "spent UTxO leaves the pool's σ");
  }

  @Test
  void deRegisteringADelegatorDropsItFromSigma() {
    LedgerState s = scenario();
    s.applyStakeCerts(certs(List.of(), List.of(), List.of(key(0x22)))); // D2 de-registers
    freeze(s);
    // D2 no longer delegates ⇒ A = D1(105) only = 105.
    assertEquals(105L, sigmaOf(s, POOL_A), "de-registered delegator drops out");
    assertEquals(60L, sigmaOf(s, POOL_B), "B unaffected");
  }

  @Test
  void reDelegatingMovesStakeBetweenPools() {
    LedgerState s = scenario();
    s.applyStakeCerts(
        certs(List.of(new PoolDelegation(key(0x33), POOL_A)), List.of(), List.of())); // D3 B→A
    freeze(s);
    assertEquals(365L, sigmaOf(s, POOL_A), "A gains D3: 305 + 60");
    assertEquals(0L, sigmaOf(s, POOL_B), "B loses D3");
  }

  @Test
  void invalidTxCollateralReturnCreditsADelegatorsSigma() {
    LedgerState s = scenario();
    // A phase-2-invalid tx whose collateral return lands at delegator D1's base address (+25 ADA).
    Transaction.Output ret = new Transaction.Output(baseAddress(0x11), Transaction.Value.ada(25L));
    Transaction.Collateral col =
        new Transaction.Collateral(List.of(new Transaction.Input(filled(32, 0xA4), 0)), ret, 30L);
    Transaction invalid =
        new Transaction(filled(32, 0xD1), List.of(), List.of(), 0L, 0L, 0L, Certificates.NONE, col);
    s.applyInvalidTransactionCollateral(invalid);
    freeze(s);
    // D1 now has 100 + 25 = 125 UTxO + 5 reward ⇒ A = 130 + D2(200) = 330 (#159 collateral fix).
    assertEquals(
        330L, sigmaOf(s, POOL_A), "invalid-tx collateral return credits the delegator's σ");
  }

  @Test
  void withdrawingADelegatorsRewardEmptiesItFromSigma() {
    LedgerState s = scenario();
    // D1 (key 0x11) withdraws its full reward (5) — a withdrawal must empty the whole account.
    s.applyTransaction(withdraw(0xC2, rewardAccount(0x11), 5L));
    freeze(s);
    // D1's reward 5 → 0 ⇒ A = D1(100 + 0) + D2(200) = 300 (#160: was 305 with the stale reward).
    assertEquals(300L, sigmaOf(s, POOL_A), "withdrawn reward leaves the pool's σ");
    assertEquals(60L, sigmaOf(s, POOL_B), "B (D3 did not withdraw) unaffected");
  }

  /** A non-existent pool id resolves to σ 0 (and never throws). */
  @Test
  void unknownPoolHasZeroSigma() {
    LedgerState s = scenario();
    freeze(s);
    assertEquals(0L, sigmaOf(s, filled(28, 0xEE)));
    assertEquals("aaaa", HexFormat.of().formatHex(POOL_A).substring(0, 4)); // sanity on the helper
  }

  // ---- #165: script stake-credential attribution + boundary-activation timing ----------------

  /**
   * A CIP-19 base address whose <em>staking</em> credential is a SCRIPT hash (header bit 5 set).
   */
  private static byte[] scriptBaseAddress(int stakeByte) {
    byte[] a = new byte[57];
    a[0] = 0x20; // stakeCredIsScript (header bit 5) — payment stays a key (bit 4 clear)
    Arrays.fill(a, 1, 29, (byte) 0x11); // payment credential (irrelevant to stake)
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  private static Transaction scriptProduce(int txByte, int stakeByte, long coin) {
    return new Transaction(
        filled(32, txByte),
        List.of(),
        List.of(new Transaction.Output(scriptBaseAddress(stakeByte), Transaction.Value.ada(coin))),
        0L);
  }

  private static Credential scriptCred(int b) {
    return Credential.scriptHash(filled(28, b));
  }

  /** σ for {@code poolId} read from a specific {@code epoch}'s leadership snapshot (set/mark). */
  private static long sigmaAtEpoch(LedgerState s, long epoch, byte[] poolId) {
    return s.poolDistributionForEpoch(epoch).orElseThrow().pools().stream()
        .filter(p -> Arrays.equals(p.poolId(), poolId))
        .mapToLong(PoolDistribution.PoolStake::stakeNumerator)
        .findFirst()
        .orElse(0L);
  }

  /**
   * #165 — a SCRIPT stake credential's active stake (UTxO + reward) must count in σ exactly like a
   * key credential. The #158 pool pool1397kpa7 is <b>script-dominated</b> (its largest delegator,
   * 6.7M ADA, stakes via a script credential), so a script-cred attribution gap would under-count
   * its σ and false-reject its marginal blocks. This pins that {@link Addresses#stakeCredentialOf}
   * on a script base address (header bit 5) yields the SAME {@link Credential} the script
   * delegation cert registers, so the script delegator's UTxO attributes to the delegated pool.
   * Hand-computed: σ = 300 (UTxO) + 7 (reward) = 307.
   */
  @Test
  void scriptStakeCredentialCountedInSigmaLikeKeyCredential() {
    LedgerState s = new LedgerState();
    byte[] pool = filled(28, 0xCC);
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(scriptCred(0x55)), // register the SCRIPT stake credential
            List.of(),
            List.of(new PoolRegistration(pool, filled(32, 0xCD), pp(0x95))),
            List.of()));
    s.applyStakeCerts(
        certs(List.of(new PoolDelegation(scriptCred(0x55), pool)), List.of(), List.of()));
    s.applyTransaction(scriptProduce(0xB1, 0x55, 300L)); // UTxO to the script base address
    s.seedRewards(Map.of(scriptCred(0x55), 7L)); // the reward half
    freeze(s);
    assertEquals(307L, sigmaOf(s, pool), "script-cred delegator (utxo 300 + reward 7) counts in σ");
  }

  /**
   * #165 — boundary-activation timing: a delegation + UTxO applied in one epoch must propagate
   * through the mark→set→go pipeline so it governs leadership at the right epoch (the #158 ~104k
   * stake that activates at the 1336→1337 boundary, which bean drops). After the freeze the stake
   * is in the {@code mark} (next epoch's leadership); after the following tick it has rotated into
   * the {@code set} (that epoch's leadership) — never lost in the rotation.
   */
  @Test
  void delegationPropagatesThroughMarkSetGoPipeline() {
    LedgerState s = new LedgerState();
    byte[] pool = filled(28, 0xDD);
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(key(0x66)),
            List.of(),
            List.of(new PoolRegistration(pool, filled(32, 0xDE), pp(0x96))),
            List.of()));
    s.applyStakeCerts(certs(List.of(new PoolDelegation(key(0x66), pool)), List.of(), List.of()));
    s.applyTransaction(produce(0xB2, 0x66, 500L));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, 300L); // currentEpoch 300, all snapshots empty
    assertEquals(0L, sigmaAtEpoch(s, 301L, pool), "pre-freeze: live stake not yet in any snapshot");
    s.tickEpoch(); // freeze live → new mark; currentEpoch now 301
    assertEquals(500L, sigmaAtEpoch(s, 302L, pool), "after tick: stake in mark (epoch 302 leads)");
    assertEquals(0L, sigmaAtEpoch(s, 301L, pool), "set (epoch 301 leadership) still empty");
    s.tickEpoch(); // mark → set; currentEpoch now 302
    assertEquals(500L, sigmaAtEpoch(s, 302L, pool), "after 2nd tick: stake rotated into set");
  }

  // ---- boundary-activation timing (+/-): a delegation is captured by the mark for the epoch it
  // was
  // live in, and NOT one boundary earlier. cardano-ledger mark ← incrementalStakeDistr(live
  // DState/PState) (Snap.hs:91-93) captures every within-epoch delegation; the mark→set rotation is
  // the only delay. This pins that bean's freeze does NOT drop a boundary-activating delegation.

  /** A pool registration with a known VRF key so the pool appears in the distribution. */
  private static PoolRegistration poolReg(byte[] poolId, int vrfByte, int rewardAcctByte) {
    return new PoolRegistration(poolId, filled(32, vrfByte), pp(rewardAcctByte));
  }

  private static final byte[] POOL_C = filled(28, 0xAF);

  /**
   * A delegation applied <em>after</em> the boundary tick (i.e. in the new epoch — the live path
   * folds the first block of an epoch after {@code advanceEpochTo} has already ticked) must NOT be
   * in the mark frozen at that boundary; it is captured only by the next boundary's mark.
   */
  @Test
  void delegationAppliedAfterBoundaryIsNotInThatMark() {
    LedgerState s = new LedgerState();
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(), List.of(), List.of(), List.of(poolReg(POOL_C, 0xB0, 0x9A)), List.of()));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, 300L);
    s.tickEpoch(); // 300 -> 301: mark1 frozen with NO delegation
    assertEquals(0L, sigmaAtEpoch(s, 302L, POOL_C), "mark1 (pd 302) has no delegation yet");
    // In epoch 301, register + delegate + fund — the first-block-of-epoch order (post-tick).
    s.applyStakeCerts(
        certs(List.of(new PoolDelegation(key(0x67), POOL_C)), List.of(key(0x67)), List.of()));
    s.applyTransaction(produce(0xB3, 0x67, 400L));
    assertEquals(
        0L, sigmaAtEpoch(s, 302L, POOL_C), "mark1 still excludes the post-boundary delegation");
    s.tickEpoch(); // 301 -> 302: mark2 frozen WITH the delegation
    assertEquals(400L, sigmaAtEpoch(s, 303L, POOL_C), "mark2 (pd 303) captures it — never dropped");
  }

  /**
   * A de-registration in the new epoch drops the credential from the next mark (not the prior one).
   */
  @Test
  void deregistrationAfterBoundaryDropsFromNextMark() {
    LedgerState s = new LedgerState();
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(key(0x67), POOL_C)),
            List.of(key(0x67)),
            List.of(),
            List.of(poolReg(POOL_C, 0xB0, 0x9A)),
            List.of()));
    s.applyTransaction(produce(0xB4, 0x67, 400L));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, 300L);
    s.tickEpoch(); // 300 -> 301: mark1 has the 400 delegation
    assertEquals(400L, sigmaAtEpoch(s, 302L, POOL_C), "mark1 (pd 302) has the delegation");
    s.applyStakeCerts(certs(List.of(), List.of(), List.of(key(0x67)))); // de-register in epoch 301
    s.tickEpoch(); // 301 -> 302: mark2 without it
    assertEquals(
        0L, sigmaAtEpoch(s, 303L, POOL_C), "de-registered credential drops from mark2 (pd 303)");
  }
}
