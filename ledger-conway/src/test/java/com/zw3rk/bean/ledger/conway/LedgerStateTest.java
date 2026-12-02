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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRetirement;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Plan 1b ({@code lode/plan/block-producer-readiness.md}): the live cert/stake/pool state folds a
 * transaction's stake-side certificates into the delegation map, the registered-stake set, and the
 * registered-pool set. The stake-weighted per-epoch {@link PoolDistribution} is a later increment
 * (incremental stake from the UTxO + snapshot rotation), so {@link
 * LedgerState#poolDistributionForEpoch} is asserted empty here on purpose.
 */
final class LedgerStateTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  /** A CIP-19 base address (testnet): header 0x00 ‖ 28 payment ‖ 28 stake. */
  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  private static Transaction tx(
      byte[] txId, List<Transaction.Input> inputs, byte[] addr, long coin) {
    return new Transaction(
        txId, inputs, List.of(new Transaction.Output(addr, Transaction.Value.ada(coin))), 0L);
  }

  private static PoolParameters poolParams(int rewardAcctByte) {
    return new PoolParameters(
        1_000L, 340L, Ratio.of(1, 50), key(rewardAcctByte), List.of(key(0x77)));
  }

  @Test
  void registersDelegatesAndRegistersPool() {
    Credential staker = key(0x11);
    byte[] poolId = filled(28, 0xAA);
    byte[] vrf = filled(32, 0xBB);
    PoolParameters pp = poolParams(0x99);

    LedgerState s = new LedgerState();
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(staker, poolId)),
            List.of(staker),
            List.of(),
            List.of(new PoolRegistration(poolId, vrf, pp)),
            List.of()));

    assertTrue(s.isRegistered(staker));
    assertEquals(Optional.of(hex(poolId)), s.delegatedPool(staker));
    assertEquals(1, s.delegationCount());
    assertTrue(s.isPoolRegistered(hex(poolId)));
    assertEquals(1, s.registeredPoolCount());
    assertEquals(Optional.of(pp), s.poolParametersOf(hex(poolId))); // params tracked too
    assertEquals(1, s.poolParameterCount());
  }

  @Test
  void deregistrationRemovesRegistrationAndDelegation() {
    Credential staker = key(0x11);
    byte[] poolId = filled(28, 0xAA);

    LedgerState s = new LedgerState();
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(staker, poolId)),
            List.of(staker),
            List.of(),
            List.of(),
            List.of()));
    // a later transaction deregisters the credential
    s.applyStakeCerts(
        new TxStakeCerts(List.of(), List.of(), List.of(staker), List.of(), List.of()));

    assertFalse(s.isRegistered(staker));
    assertEquals(Optional.empty(), s.delegatedPool(staker));
    assertEquals(0, s.delegationCount());
  }

  @Test
  void retainsExplicitRegistrationDepositAndRemovesOnDeregistration() {
    // A Conway reg cert paid an explicit deposit; LedgerState retains it (the byte-exact source for
    // GetStakeDelegDeposits). De-registration refunds it → the recorded deposit is dropped.
    Credential staker = key(0x11);
    long paid = 400_000L;
    LedgerState s = new LedgerState();
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(), List.of(staker), List.of(), List.of(), List.of(), Map.of(staker, paid)));
    assertEquals(Optional.of(paid), s.stakeDepositOf(staker), "explicit deposit retained");

    s.applyStakeCerts(
        new TxStakeCerts(List.of(), List.of(), List.of(staker), List.of(), List.of()));
    assertEquals(Optional.empty(), s.stakeDepositOf(staker), "deposit dropped on de-registration");
  }

  @Test
  void tag0RegistrationRecordsNoExplicitDeposit() {
    // The deprecated stake_registration (tag 0) carries no deposit field; LedgerState records none,
    // so the query falls back to the keyDeposit pparam.
    Credential staker = key(0x22);
    LedgerState s = new LedgerState();
    s.applyStakeCerts(
        new TxStakeCerts(List.of(), List.of(staker), List.of(), List.of(), List.of()));
    assertTrue(s.isRegistered(staker));
    assertEquals(Optional.empty(), s.stakeDepositOf(staker), "no explicit deposit for tag-0 reg");
  }

  @Test
  void seededBootstrapDepositServedForPreSnapshotCredential() {
    // A credential registered BEFORE the snapshot point: bean never folded its reg cert, so the
    // only
    // record of its actual deposit is the snapshot's DState. Seed it as a bootstrap deposit and
    // serve
    // it byte-exact — NOT the current keyDeposit pparam (which is stale after a governance change).
    Credential staker = key(0x44);
    long bootstrapDeposit = 1_700_000L; // a historical deposit, != the current keyDeposit
    LedgerState s = new LedgerState();
    s.seedStakeDeposits(Map.of(staker, bootstrapDeposit));
    s.seedDelegations(Map.of(staker, filled(28, 0x99))); // also marks it a registered staker
    assertTrue(s.isRegistered(staker));
    assertEquals(
        Optional.of(bootstrapDeposit),
        s.stakeDepositOf(staker),
        "the snapshot's recorded deposit, not the keyDeposit fallback");
  }

  @Test
  void foldedDepositTakesPrecedenceOverBootstrapDeposit() {
    // A pre-snapshot credential is seeded, then re-registers via a followed cert with a different
    // explicit deposit. The folded (newer) deposit must win.
    Credential staker = key(0x55);
    LedgerState s = new LedgerState();
    s.seedStakeDeposits(Map.of(staker, 1_000_000L));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(staker),
            List.of(),
            List.of(),
            List.of(),
            Map.of(staker, 2_000_000L)));
    assertEquals(
        Optional.of(2_000_000L),
        s.stakeDepositOf(staker),
        "the folded deposit overrides bootstrap");
  }

  @Test
  void deregistrationDropsBootstrapDeposit() {
    // A pre-snapshot credential de-registers post-snapshot: its bootstrap deposit was refunded, so
    // it is no longer owed — stakeDepositOf must report none (the cred is also no longer
    // registered).
    Credential staker = key(0x66);
    LedgerState s = new LedgerState();
    s.seedStakeDeposits(Map.of(staker, 1_500_000L));
    s.applyStakeCerts(
        new TxStakeCerts(List.of(), List.of(), List.of(staker), List.of(), List.of()));
    assertEquals(
        Optional.empty(), s.stakeDepositOf(staker), "deposit dropped on de-registration of a seed");
    assertFalse(s.isRegistered(staker));
  }

  @Test
  void rollbackRestoresBootstrapDepositAfterDeregistration() {
    // A reorg that drops a de-registration block must restore the seeded bootstrap deposit exactly.
    Credential staker = key(0x77);
    long seeded = 1_234_567L;
    LedgerState s = new LedgerState();
    s.seedStakeDeposits(Map.of(staker, seeded));
    s.enableJournal(10);

    s.beginBlock(pt(200));
    s.applyStakeCerts(
        new TxStakeCerts(List.of(), List.of(), List.of(staker), List.of(), List.of()));
    s.commitBlock();
    assertEquals(Optional.empty(), s.stakeDepositOf(staker), "de-reg drops the seeded deposit");

    s.rollbackTo(pt(0)); // undo the de-registration block
    assertEquals(
        Optional.of(seeded), s.stakeDepositOf(staker), "rollback restores the bootstrap deposit");
  }

  @Test
  void rollbackRestoresAndClearsStakeDeposit() {
    // A reorg must restore the deposit map exactly: a deposit recorded in a rolled-back block is
    // cleared; a deposit removed (de-reg) in a rolled-back block is restored.
    Credential staker = key(0x33);
    long paid = 500_000L;
    LedgerState s = new LedgerState();
    s.enableJournal(10);

    s.beginBlock(pt(100));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(), List.of(staker), List.of(), List.of(), List.of(), Map.of(staker, paid)));
    s.commitBlock();
    assertEquals(Optional.of(paid), s.stakeDepositOf(staker));

    s.rollbackTo(pt(0)); // undo the registration block
    assertEquals(
        Optional.empty(), s.stakeDepositOf(staker), "rollback clears the recorded deposit");
  }

  @Test
  void redelegationOverwritesPreviousPool() {
    Credential staker = key(0x11);
    byte[] poolA = filled(28, 0xAA);
    byte[] poolB = filled(28, 0xCC);

    LedgerState s = new LedgerState();
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(staker, poolA)),
            List.of(staker),
            List.of(),
            List.of(),
            List.of()));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(staker, poolB)),
            List.of(),
            List.of(),
            List.of(),
            List.of()));

    assertEquals(Optional.of(hex(poolB)), s.delegatedPool(staker));
    assertEquals(1, s.delegationCount());
  }

  @Test
  void applyTransactionAddsOutputStakeToTheStakingCredential() {
    LedgerState s = new LedgerState();
    s.applyTransaction(tx(filled(32, 0xA0), List.of(), baseAddress(0x55), 100L));
    assertEquals(100L, s.utxoStakeOf(Credential.keyHash(filled(28, 0x55))));
    assertEquals(1, s.stakeCredentialCount());
  }

  @Test
  void applyTransactionConsumesSpentInputStake() {
    LedgerState s = new LedgerState();
    byte[] producingTx = filled(32, 0xA0);
    s.applyTransaction(tx(producingTx, List.of(), baseAddress(0x55), 100L));
    // a later transaction spends that output (txId of the producer, index 0)
    s.applyTransaction(
        tx(
            filled(32, 0xB0),
            List.of(new Transaction.Input(producingTx, 0)),
            baseAddress(0x66),
            40L));
    assertEquals(0L, s.utxoStakeOf(Credential.keyHash(filled(28, 0x55)))); // spent
    assertEquals(40L, s.utxoStakeOf(Credential.keyHash(filled(28, 0x66)))); // new output
  }

  @Test
  void seedUtxoSeedsStake() {
    LedgerState s = new LedgerState();
    s.seedUtxo(new Transaction.Input(filled(32, 0xA0), 0), baseAddress(0x55), 200L);
    assertEquals(200L, s.utxoStakeOf(Credential.keyHash(filled(28, 0x55))));
  }

  private static byte[] vrf(int b) {
    return filled(32, b);
  }

  /** A minimal nesPd carrying only pool→VRF bindings (what {@code seedPoolVrf} reads). */
  private static PoolDistribution vrfSeed(byte[] poolId, byte[] vrfKeyHash) {
    return new PoolDistribution(
        List.of(new PoolDistribution.PoolStake(poolId, vrfKeyHash, 0L, 0L, 0L)), 0L);
  }

  private static final StakeSnapshot EMPTY_SNAPSHOT = new StakeSnapshot(Map.of(), Map.of());

  @Test
  void poolDistributionFromSeededSetSnapshot() {
    byte[] poolA = filled(28, 0xAA);
    LedgerState s = new LedgerState();
    s.seedPoolVrf(vrfSeed(poolA, vrf(0x01)));
    StakeSnapshot set = new StakeSnapshot(Map.of(key(0x11), 100L), Map.of(key(0x11), poolA));
    s.seedSnapshots(EMPTY_SNAPSHOT, set, EMPTY_SNAPSHOT, 300L);

    Optional<PoolDistribution> pd = s.poolDistributionForEpoch(300L);
    assertTrue(pd.isPresent());
    assertEquals(100L, pd.get().totalActiveStake());
    assertEquals(1, pd.get().pools().size());
    assertEquals(100L, pd.get().pools().get(0).stakeNumerator());
  }

  @Test
  void tickEpochRotatesSetFromOldMark() {
    byte[] poolA = filled(28, 0xAA);
    LedgerState s = new LedgerState();
    s.seedPoolVrf(vrfSeed(poolA, vrf(0x01)));
    StakeSnapshot mark = new StakeSnapshot(Map.of(key(0x11), 80L), Map.of(key(0x11), poolA));
    StakeSnapshot set = new StakeSnapshot(Map.of(key(0x11), 60L), Map.of(key(0x11), poolA));
    s.seedSnapshots(mark, set, EMPTY_SNAPSHOT, 300L);

    // before the boundary, epoch 300 is governed by the set snapshot (60)
    assertEquals(60L, s.poolDistributionForEpoch(300L).get().pools().get(0).stakeNumerator());

    s.tickEpoch(); // live delegations empty → fresh mark empty; set ← old mark (80)
    assertEquals(301L, s.currentEpoch());
    assertEquals(80L, s.poolDistributionForEpoch(301L).get().pools().get(0).stakeNumerator());
  }

  @Test
  void nextEpochDistributionIsAvailableBeforeTheBoundaryTickViaMark() {
    // The boundary rotation is `set ← mark`, so the current `mark` already IS next epoch's `set`
    // (its leadership distribution). A header validator that sees epoch E+1's first header BEFORE
    // this tracker applies that epoch's first block (the header-check-before-block-apply order)
    // must still get the right σ — so pd for E+1 queried at E (via mark) must equal the value at
    // E+1 (via set, after the tick). Closes the one-block boundary gap.
    byte[] poolA = filled(28, 0xAA);
    LedgerState s = new LedgerState();
    s.seedPoolVrf(vrfSeed(poolA, vrf(0x01)));
    StakeSnapshot mark = new StakeSnapshot(Map.of(key(0x11), 80L), Map.of(key(0x11), poolA));
    StakeSnapshot set = new StakeSnapshot(Map.of(key(0x11), 60L), Map.of(key(0x11), poolA));
    s.seedSnapshots(mark, set, EMPTY_SNAPSHOT, 300L);

    long before = s.poolDistributionForEpoch(301L).orElseThrow().pools().get(0).stakeNumerator();
    assertEquals(80L, before, "epoch 301 derives from `mark` while we are still in epoch 300");

    s.tickEpoch(); // set ← old mark; now in epoch 301
    long after = s.poolDistributionForEpoch(301L).orElseThrow().pools().get(0).stakeNumerator();
    assertEquals(
        before, after, "pd for epoch 301 is identical before the tick (mark) and after (set)");

    // beyond the +1 window there is no answer (consumer falls back)
    assertTrue(s.poolDistributionForEpoch(303L).isEmpty());
  }

  @Test
  void tickEpochFreezesLiveDelegatedStakeIntoTheFutureDistribution() {
    byte[] poolA = filled(28, 0xAA);
    Credential c = key(0x55); // == Addresses.stakeCredentialOf(baseAddress(0x55))
    LedgerState s = new LedgerState();
    s.seedPoolVrf(vrfSeed(poolA, vrf(0x01)));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(c, poolA)), List.of(c), List.of(), List.of(), List.of()));
    s.seedUtxo(new Transaction.Input(filled(32, 0xA0), 0), baseAddress(0x55), 100L);
    s.seedSnapshots(EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, 300L);

    s.tickEpoch(); // mark ← live {c→poolA, 100}; set still empty
    assertTrue(s.poolDistributionForEpoch(301L).get().pools().isEmpty());

    s.tickEpoch(); // set ← the live-frozen mark
    PoolDistribution pd = s.poolDistributionForEpoch(302L).get();
    assertEquals(1, pd.pools().size());
    assertEquals(100L, pd.pools().get(0).stakeNumerator());
  }

  @Test
  void bootstrapSeededDelegationsSurviveIntoTheSelfFrozenDistribution() {
    // Regression: a delegation present in the BOOTSTRAP snapshot (seeded via seedDelegations from
    // SnapshotLoader.loadAccounts' poolDelegation) — NOT a followed cert — must appear in bean's
    // SELF-FROZEN σ. The snapshot's stored mark/set carry σ for the snapshot epoch + 1, but every
    // later epoch is a mark bean freezes from the live delegation map; without seeding that map the
    // producer leads nothing from epoch+2 on (observed live: BEAN1 forged at e+1 from the seeded
    // snapshot, but BEAN2-10 — active at e+2 — never forged because the self-frozen σ was empty).
    byte[] poolA = filled(28, 0xAA);
    Credential c = key(0x55); // == Addresses.stakeCredentialOf(baseAddress(0x55))
    LedgerState s = new LedgerState();
    s.seedPoolVrf(vrfSeed(poolA, vrf(0x01)));
    s.seedDelegations(Map.of(c, poolA)); // the bootstrap seed (the fix), instead of applyStakeCerts
    s.seedUtxo(new Transaction.Input(filled(32, 0xA0), 0), baseAddress(0x55), 100L);
    s.seedSnapshots(EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, 300L);

    s.tickEpoch(); // mark ← live {c→poolA, 100} (the first self-freeze)
    s.tickEpoch(); // set ← that mark → governs epoch 302
    PoolDistribution pd = s.poolDistributionForEpoch(302L).orElseThrow();
    assertEquals(
        1, pd.pools().size(), "bootstrap-seeded delegation must appear in the self-frozen σ");
    assertEquals(100L, pd.pools().get(0).stakeNumerator());
  }

  @Test
  void poolDistributionEmptyForAnEpochOtherThanCurrent() {
    byte[] poolA = filled(28, 0xAA);
    LedgerState s = new LedgerState();
    s.seedPoolVrf(vrfSeed(poolA, vrf(0x01)));
    s.seedSnapshots(EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, 300L);
    assertTrue(s.poolDistributionForEpoch(305L).isEmpty());
  }

  @Test
  void poolDistributionEmptyWhenUnseeded() {
    // No snapshots seeded → empty, so a consumer falls back to its prior behaviour with no change.
    assertTrue(new LedgerState().poolDistributionForEpoch(300L).isEmpty());
    assertEquals(-1L, new LedgerState().currentEpoch());
  }

  @Test
  void tickEpochBeforeSeedingThrows() {
    assertThrows(IllegalStateException.class, () -> new LedgerState().tickEpoch());
  }

  // ---- item 1c: pots + reward balances ---------------------------------------------------------

  @Test
  void applyRewardUpdateMovesPotsAndCreditsRewards() {
    LedgerState s = new LedgerState();
    s.seedPots(new Pots(100L, 1000L, 50L)); // treasury, reserves, fees
    // The rewarded credential must be a REGISTERED stake account for its reward to be credited —
    // applyRewardUpdate now routes rewards for deregistered accounts to the treasury (LED-6/B7,
    // matching cardano-ledger applyRUpd). Register key(0x11) so the credit path is exercised.
    s.applyStakeCerts(
        new TxStakeCerts(List.of(), List.of(key(0x11)), List.of(), List.of(), List.of()));
    // nesRu convention: ΔTreasury is a positive INFLOW (+10), ΔReserves a positive OUTFLOW (+30).
    // poolRewards (last arg) is inert to applyRewardUpdate — only rewards/pots deltas are applied.
    // sigma-7b: the update consumed the FROZEN fee snapshot (here: the whole pot, 50), and
    // application debits the pot by exactly that amount (upstream deltaF = -feesSS) -- it no
    // longer zeroes it unconditionally.
    s.applyRewardUpdate(
        new RewardsCalculator.Result(Map.of(key(0x11), 7L), 10L, 30L, 50L, Map.of()));
    assertEquals(
        new Pots(110L, 970L, 0L), s.pots().orElseThrow()); // treasury +10, reserves -30, fees -50
    assertEquals(7L, s.rewardBalanceOf(key(0x11)));
  }

  @Test
  void accrueFeesAccumulatesIntoTheFeesPot() {
    LedgerState s = new LedgerState();
    s.seedPots(new Pots(0L, 0L, 0L));
    s.accrueFees(170_000L);
    s.accrueFees(30_000L);
    assertEquals(200_000L, s.pots().orElseThrow().fees());
  }

  @Test
  void potsEmptyUntilSeeded() {
    assertTrue(new LedgerState().pots().isEmpty());
  }

  @Test
  void freezeIncludesRewardBalanceInActiveStake() {
    byte[] poolA = filled(28, 0xAA);
    Credential c = key(0x55); // == Addresses.stakeCredentialOf(baseAddress(0x55))
    LedgerState s = new LedgerState();
    s.seedPoolVrf(vrfSeed(poolA, vrf(0x01)));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(c, poolA)), List.of(c), List.of(), List.of(), List.of()));
    s.seedUtxo(new Transaction.Input(filled(32, 0xA0), 0), baseAddress(0x55), 100L);
    s.seedRewards(Map.of(c, 7L)); // the reward half of the active stake
    s.seedSnapshots(EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, 300L);

    s.tickEpoch(); // mark ← live {c → poolA, 100+7}
    s.tickEpoch(); // set ← that mark
    PoolDistribution pd = s.poolDistributionForEpoch(302L).orElseThrow();
    assertEquals(107L, pd.pools().get(0).stakeNumerator()); // UTxO 100 + reward 7
  }

  @Test
  void computeRewardUpdateEmptyUntilSeeded() {
    // No go-snapshot / pots / reward-params seeded → no computation.
    assertTrue(
        new LedgerState().computeRewardUpdate(20L, 432_000L, 45_000_000_000_000_000L).isEmpty());
  }

  @Test
  void computeAndApplyRewardUpdateAtBoundary() {
    // The math is verified elsewhere (RewardsCalculator + SnapshotLoaderIT bit-exact vs nesRu);
    // this
    // verifies the plumbing — the go snapshot + pots + params flow into the calculator and the
    // result applies (fees consumed, epoch advanced).
    byte[] poolA = filled(28, 0xAA);
    Credential delegator = key(0x11);
    Credential rewardAcct = key(0x99);
    LedgerState s = new LedgerState();
    StakeSnapshot go =
        new StakeSnapshot(Map.of(delegator, 1_000_000_000_000L), Map.of(delegator, poolA));
    s.seedSnapshots(EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, go, 300L);
    s.seedPots(new Pots(0L, 10_000_000_000_000L, 1_000_000L));
    s.seedRewardParams(
        new RewardParams(Ratio.of(3, 1000), Ratio.of(20, 100), Ratio.of(3, 10), 500));
    s.seedPoolParams(
        Map.of(
            HexFormat.of().formatHex(poolA),
            new PoolParameters(0L, 340_000_000L, Ratio.of(0, 1), rewardAcct, List.of())));
    s.seedBlocksPrevEpoch(Map.of(HexFormat.of().formatHex(poolA), 10L)); // nesBprev

    RewardsCalculator.Result update =
        s.computeRewardUpdate(20L, 432_000L, 45_000_000_000_000_000L).orElseThrow();
    s.tickEpoch(update);

    assertEquals(0L, s.pots().orElseThrow().fees()); // fees consumed into the reward pot
    assertEquals(301L, s.currentEpoch());
  }

  @Test
  void recordBlockCountsPerPoolAndRotatesAtBoundary() {
    LedgerState s = new LedgerState();
    s.seedSnapshots(EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, 300L);
    String poolA = hex(filled(28, 0xAA));
    String poolB = hex(filled(28, 0xCC));
    s.recordBlock(poolA);
    s.recordBlock(poolA);
    s.recordBlock(poolB);
    assertEquals(2L, s.blocksThisEpochOf(poolA));
    assertEquals(0L, s.blocksPrevEpochOf(poolA));

    s.tickEpoch(); // nesBcur → nesBprev; nesBcur reset
    assertEquals(0L, s.blocksThisEpochOf(poolA));
    assertEquals(2L, s.blocksPrevEpochOf(poolA));
    assertEquals(1L, s.blocksPrevEpochOf(poolB));
  }

  // ---- pool retirement at the epoch boundary ---------------------------------------------------

  @Test
  void poolRetirementAtBoundaryDropsPoolFromDistribution() {
    // A pool-retirement certificate naming epoch e removes the pool from the LIVE registry when
    // the chain crosses INTO epoch e (cardano-ledger's POOLREAP at the EPOCH rule). But nesPd —
    // the leader-election (and Leios committee) distribution — is computed from a FROZEN snapshot
    // whose own pool set was captured at the freeze, and the EPOCH rule runs SNAP BEFORE POOLREAP:
    // the retired pool therefore keeps its nesPd entry (keeps leading, keeps its committee seat)
    // for the epochs its frozen snapshots still govern, and drops out ~2 boundaries later — the
    // same activation delay new stake has (WP12; cl-leios Rules/NewEpoch.hs + State/SnapShots.hs
    // calculatePoolDistr'). Dropping it immediately was a false-reject class (bean would refuse a
    // canonical block from a just-retired pool the network still elects) and unseated Leios
    // committee members the network still seats.
    byte[] poolA = filled(28, 0xAA);
    Credential c = key(0x55); // == Addresses.stakeCredentialOf(baseAddress(0x55))
    LedgerState s = new LedgerState();
    s.seedPoolVrf(vrfSeed(poolA, vrf(0x01)));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(c, poolA)),
            List.of(c),
            List.of(),
            List.of(new PoolRegistration(poolA, vrf(0x01), poolParams(0x99))),
            List.of()));
    s.seedUtxo(new Transaction.Input(filled(32, 0xA0), 0), baseAddress(0x55), 100L);
    s.seedSnapshots(EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, 300L);

    s.tickEpoch(); // mark ← live {c→A:100}
    s.tickEpoch(); // set ← that mark; epoch 302
    assertEquals(
        100L,
        s.poolDistributionForEpoch(302L).orElseThrow().pools().get(0).stakeNumerator(),
        "pool A leads epoch 302 from the self-frozen set snapshot");

    // a transaction in epoch 302 retires pool A effective epoch 303
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(), List.of(), List.of(), List.of(), List.of(new PoolRetirement(poolA, 303L))));
    assertTrue(s.isPoolRegistered(hex(poolA)), "still registered until the retirement epoch");

    s.tickEpoch(); // cross into epoch 303 → reap pools retiring at ≤ 303 (AFTER the freeze)
    assertFalse(s.isPoolRegistered(hex(poolA)), "pool A retired at the epoch boundary");
    assertEquals(0, s.registeredPoolCount());
    assertEquals(0, s.poolParameterCount());
    assertEquals(
        100L,
        s.poolDistributionForEpoch(303L).orElseThrow().pools().get(0).stakeNumerator(),
        "nesPd keeps the retired pool while its pre-retirement frozen set governs (WP12)");

    // The mark frozen at the 302→303 boundary was captured BEFORE the reap (SNAP precedes
    // POOLREAP), so it too still carries A — it governs epoch 304.
    s.tickEpoch(); // epoch 304
    assertEquals(
        100L,
        s.poolDistributionForEpoch(304L).orElseThrow().pools().get(0).stakeNumerator(),
        "the pre-reap mark governs epoch 304 with A still seated");

    // The first snapshot frozen AFTER the reap (303→304 boundary) governs epoch 305: A is gone.
    s.tickEpoch(); // epoch 305
    assertTrue(
        s.poolDistributionForEpoch(305L).orElseThrow().pools().isEmpty(),
        "a retired pool drops out once a post-retirement frozen set governs (~2 boundaries)");
  }

  @Test
  void reRegistrationCancelsAPendingRetirement() {
    // Re-registering a pool before its retirement epoch cancels the pending retirement (the pool
    // stays). Matches cardano-ledger, where a registration removes the pool from `psRetiring`.
    byte[] poolA = filled(28, 0xAA);
    LedgerState s = new LedgerState();
    s.seedSnapshots(EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, 300L);
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRegistration(poolA, vrf(0x01), poolParams(0x99))),
            List.of()));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(), List.of(), List.of(), List.of(), List.of(new PoolRetirement(poolA, 301L))));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRegistration(poolA, vrf(0x02), poolParams(0x88))),
            List.of()));

    s.tickEpoch(); // cross into 301 — the retirement was cancelled, so A survives
    assertTrue(s.isPoolRegistered(hex(poolA)), "re-registration cancels the pending retirement");
    assertEquals(1, s.registeredPoolCount());
  }

  // ---- item 4: precise rollback (bounded per-block undo log) ------------------------------------

  private static LedgerPoint pt(long slot) {
    return new LedgerPoint(slot, filled(32, (int) slot));
  }

  @Test
  void historicalAccountProjectionRestoresBoundaryCreditWithoutMutatingLiveState() {
    Credential credential = key(0x31);
    LedgerState state = new LedgerState();
    state.seedPots(new Pots(0L, 100L, 0L));
    state.seedDelegations(Map.of(credential, filled(28, 0x44)));
    state.seedRewards(Map.of(credential, 10L));
    state.enableJournal(4);

    state.beginBlock(pt(100));
    state.commitBlock();
    state.beginBlock(pt(200));
    state.applyRewardUpdate(
        new RewardsCalculator.Result(Map.of(credential, 7L), 0L, 7L, 0L, Map.of()));
    state.commitBlock();

    RewardAccountView.Accounts ancestor =
        state.lookupAt(pt(100), List.of(credential)).orElseThrow();
    assertEquals(10L, ancestor.balanceOf(credential), "candidate sees the pre-credit balance");
    assertEquals(17L, state.rewardBalanceOf(credential), "the live post-credit state is untouched");
  }

  @Test
  void historicalAccountProjectionFailsClosedForAnUnretainedPoint() {
    LedgerState state = new LedgerState();
    state.enableJournal(1);
    state.beginBlock(pt(200));
    state.commitBlock();

    assertTrue(state.lookupAt(pt(100), List.of(key(0x31))).isEmpty());
  }

  /**
   * K-KPARAM / WS33 stale-pin review (reward/cert-history class): {@link
   * LedgerState#journalRetains} is the cheap pre-check {@code BlockValidator}'s reward/cert clock
   * uses so a MONITOR pin evicted from the bounded undo journal is skipped as stale instead of
   * letting {@link #lookupAt}/{@link LedgerState#certStateAt} fail and get mis-reported as a
   * divergence. It must track the exact same retained window {@link #lookupAt} uses.
   */
  @Test
  void journalRetainsIsFalseBeforeTheFirstCommitAndOnceEvicted() {
    LedgerState state = new LedgerState();
    assertFalse(state.journalRetains(pt(100)), "nothing committed yet");
    assertFalse(state.journalRetains(null));

    state.enableJournal(1);
    state.beginBlock(pt(100));
    state.commitBlock();
    assertTrue(state.journalRetains(pt(100)), "still the only (and newest) retained frame");
    assertTrue(
        state.lookupAt(pt(100), List.of()).isPresent(), "journalRetains agrees with lookupAt");

    state.beginBlock(pt(200));
    state.commitBlock();
    assertTrue(state.journalRetains(pt(100)), "the inverse of 200 still reconstructs 100");
    assertTrue(state.lookupAt(pt(100), List.of()).isPresent());

    state.beginBlock(pt(300));
    state.commitBlock();
    assertFalse(state.journalRetains(pt(100)), "100 is now below the k=1 reconstruction floor");
    assertTrue(
        state.lookupAt(pt(100), List.of()).isEmpty(),
        "journalRetains agrees with lookupAt here too");
    assertTrue(state.journalRetains(pt(200)));
  }

  @Test
  void historicalCertProjectionRestoresPoolMembershipAcrossBoundaryReap() {
    byte[] poolId = filled(28, 0x4A);
    String poolHex = hex(poolId);
    LedgerState state = new LedgerState();
    state.seedSnapshots(EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, 300L);
    state.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRegistration(poolId, vrf(0x01), poolParams(0x99))),
            List.of()));
    state.enableJournal(4);
    state.beginBlock(pt(100));
    state.commitBlock();

    state.beginBlock(pt(200));
    state.applyStakeCerts(
        new TxStakeCerts(
            List.of(), List.of(), List.of(), List.of(), List.of(new PoolRetirement(poolId, 301L))));
    state.tickEpoch();
    state.commitBlock();

    assertFalse(state.isPoolRegistered(poolHex), "the live boundary state reaped the pool");
    CertState ancestor = state.certStateAt(pt(100), List.of(), List.of(poolHex)).orElseThrow();
    assertTrue(ancestor.isPoolRegistered(poolHex), "the ancestor still has the pool registered");
    assertFalse(state.isPoolRegistered(poolHex), "the historical read did not mutate live state");
  }

  @Test
  void rollbackUndoesBlocksPrecisely() {
    byte[] poolA = filled(28, 0xAA);
    Credential c = key(0x55);
    LedgerState s = new LedgerState();
    s.enableJournal(10);

    // block 1: register + delegate c to poolA, and produce a 100-coin output to c
    s.beginBlock(pt(100));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(c, poolA)), List.of(c), List.of(), List.of(), List.of()));
    s.applyTransaction(tx(filled(32, 0xA0), List.of(), baseAddress(0x55), 100L));
    s.commitBlock();

    // block 2: deregister c and spend that output (to a different staking credential)
    s.beginBlock(pt(200));
    s.applyStakeCerts(new TxStakeCerts(List.of(), List.of(), List.of(c), List.of(), List.of()));
    s.applyTransaction(
        tx(
            filled(32, 0xB0),
            List.of(new Transaction.Input(filled(32, 0xA0), 0)),
            baseAddress(0x66),
            40L));
    s.commitBlock();
    assertFalse(s.isRegistered(c));
    assertEquals(0L, s.utxoStakeOf(c));
    assertEquals(40L, s.utxoStakeOf(key(0x66)));

    // roll back block 2 → state as of the end of block 1
    s.rollbackTo(pt(100));
    assertTrue(s.isRegistered(c));
    assertEquals(Optional.of(hex(poolA)), s.delegatedPool(c));
    assertEquals(100L, s.utxoStakeOf(c));
    assertEquals(0L, s.utxoStakeOf(key(0x66)));

    // roll back block 1 too → empty initial state
    s.rollbackTo(pt(0));
    assertFalse(s.isRegistered(c));
    assertEquals(Optional.empty(), s.delegatedPool(c));
    assertEquals(0L, s.utxoStakeOf(c));
    assertEquals(0, s.delegationCount());
  }

  @Test
  void rollbackUndoesProduceThenConsumeInSameBlock() {
    LedgerState s = new LedgerState();
    s.enableJournal(10);
    byte[] producer = filled(32, 0xA0);
    s.beginBlock(pt(100));
    s.applyTransaction(tx(producer, List.of(), baseAddress(0x55), 100L)); // produce (producer,0)
    s.applyTransaction(
        tx(filled(32, 0xB0), List.of(new Transaction.Input(producer, 0)), baseAddress(0x66), 60L));
    s.commitBlock();
    assertEquals(0L, s.utxoStakeOf(key(0x55))); // produced then spent within the block
    assertEquals(60L, s.utxoStakeOf(key(0x66)));

    s.rollbackTo(pt(0)); // LIFO undo must net to the pre-block state
    assertEquals(0L, s.utxoStakeOf(key(0x55)));
    assertEquals(0L, s.utxoStakeOf(key(0x66)));
    assertEquals(0, s.stakeCredentialCount());
  }

  @Test
  void rollbackUndoesEpochTickAndPots() {
    byte[] poolA = filled(28, 0xAA);
    LedgerState s = new LedgerState();
    s.enableJournal(10);
    s.seedPoolVrf(vrfSeed(poolA, vrf(0x01)));
    StakeSnapshot set = new StakeSnapshot(Map.of(key(0x11), 60L), Map.of(key(0x11), poolA));
    s.seedSnapshots(EMPTY_SNAPSHOT, set, EMPTY_SNAPSHOT, 300L);
    s.seedPots(new Pots(100L, 1000L, 50L));

    s.beginBlock(pt(100));
    s.tickEpoch(); // rotate: set ← empty mark, epoch 301
    s.accrueFees(7L);
    s.commitBlock();
    assertEquals(301L, s.currentEpoch());
    assertEquals(57L, s.pots().orElseThrow().fees());

    s.rollbackTo(pt(0)); // undo the tick + the fee accrual
    assertEquals(300L, s.currentEpoch());
    assertEquals(50L, s.pots().orElseThrow().fees());
    assertEquals(
        60L, s.poolDistributionForEpoch(300L).orElseThrow().pools().get(0).stakeNumerator());
  }

  @Test
  void rollbackUndoesPoolRegistration() {
    byte[] poolId = filled(28, 0xAA);
    LedgerState s = new LedgerState();
    s.enableJournal(10);
    s.beginBlock(pt(100));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRegistration(poolId, filled(32, 0xBB), poolParams(0x99))),
            List.of()));
    s.commitBlock();
    assertTrue(s.isPoolRegistered(hex(poolId)));
    assertEquals(1, s.poolParameterCount());

    s.rollbackTo(pt(0));
    assertFalse(s.isPoolRegistered(hex(poolId)));
    assertEquals(0, s.poolParameterCount());
  }

  @Test
  void rollbackUndoesBlockCountsAndSwap() {
    String poolA = hex(filled(28, 0xAA));
    LedgerState s = new LedgerState();
    s.enableJournal(10);
    s.seedSnapshots(EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, 300L);

    s.beginBlock(pt(100));
    s.recordBlock(poolA);
    s.recordBlock(poolA);
    s.commitBlock();

    s.beginBlock(pt(200));
    s.tickEpoch(); // swap: nesBprev ← {poolA:2}; nesBcur ← {}
    s.recordBlock(poolA); // one block in the new epoch
    s.commitBlock();
    assertEquals(301L, s.currentEpoch());
    assertEquals(1L, s.blocksThisEpochOf(poolA));
    assertEquals(2L, s.blocksPrevEpochOf(poolA));

    s.rollbackTo(pt(100)); // undo the tick + the new block
    assertEquals(300L, s.currentEpoch());
    assertEquals(2L, s.blocksThisEpochOf(poolA));
    assertEquals(0L, s.blocksPrevEpochOf(poolA));
  }

  @Test
  void rollbackUndoesPoolRetirementReap() {
    // A reorg across the boundary that reaped a pool must restore it (leadership depends on it).
    byte[] poolA = filled(28, 0xAA);
    LedgerState s = new LedgerState();
    s.enableJournal(10);
    s.seedPoolVrf(vrfSeed(poolA, vrf(0x01)));
    s.seedSnapshots(EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, 300L);
    s.applyStakeCerts( // baseline (un-journaled): pool A registered
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRegistration(poolA, vrf(0x01), poolParams(0x99))),
            List.of()));

    s.beginBlock(pt(100));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(), List.of(), List.of(), List.of(), List.of(new PoolRetirement(poolA, 301L))));
    s.tickEpoch(); // cross into 301 → reap A
    s.commitBlock();
    assertFalse(s.isPoolRegistered(hex(poolA)));
    assertEquals(301L, s.currentEpoch());

    s.rollbackTo(pt(0)); // undo the tick + the reap
    assertTrue(s.isPoolRegistered(hex(poolA)), "rollback restores the reaped pool");
    assertEquals(300L, s.currentEpoch());
  }

  @Test
  void blocksThisEpochReturnsAnImmutableCopyOfTheCurrentEpochCounts() {
    // Positive: the whole nesBcur map is exposed for the epoch-history retention snapshot.
    LedgerState s = new LedgerState();
    s.recordBlock(hex(filled(28, 0xAA)));
    s.recordBlock(hex(filled(28, 0xAA)));
    s.recordBlock(hex(filled(28, 0xBB)));
    Map<String, Long> snap = s.blocksThisEpoch();
    assertEquals(2L, snap.get(hex(filled(28, 0xAA))));
    assertEquals(1L, snap.get(hex(filled(28, 0xBB))));
    assertEquals(2, snap.size());

    // The returned map is an immutable copy: mutation is rejected, and further recordBlock calls do
    // not mutate the already-returned snapshot (so a caller may retain it across the boundary
    // tick).
    assertThrows(UnsupportedOperationException.class, () -> snap.put("x", 1L));
    s.recordBlock(hex(filled(28, 0xAA)));
    assertEquals(2L, snap.get(hex(filled(28, 0xAA))), "prior snapshot unaffected by later blocks");
    assertEquals(
        3L, s.blocksThisEpoch().get(hex(filled(28, 0xAA))), "fresh read sees the new block");
  }

  @Test
  void blocksThisEpochIsEmptyBeforeAnyBlock() {
    // Negative/edge: no blocks recorded ⇒ empty map (not null).
    assertTrue(new LedgerState().blocksThisEpoch().isEmpty());
  }

  /**
   * The intra-block savepoint the σ fold uses to make one transaction's fold all-or-nothing. The
   * stake fold is best-effort per transaction: a body it cannot apply is dropped so the follow is
   * never wedged. But a body that throws <em>mid</em>-mutation would otherwise be committed
   * half-applied — some inputs consumed, some certs applied — which is strictly worse for σ than
   * skipping it. undoMark/undoToMark unwind exactly that transaction's mutations, leaving the rest
   * of the block intact.
   */
  @Test
  void undoToMarkUnwindsOnlyTheMutationsAfterTheMark() {
    LedgerState s = new LedgerState();
    s.enableJournal(10);
    s.beginBlock(pt(100));

    // Transaction 1 folds cleanly and must survive the unwind.
    s.applyTransaction(tx(filled(32, 0xA0), List.of(), baseAddress(0x55), 100L));
    int mark = s.undoMark();

    // Transaction 2 gets half-applied, then fails.
    s.applyTransaction(tx(filled(32, 0xA1), List.of(), baseAddress(0x66), 700L));
    s.applyStakeCerts(
        new TxStakeCerts(List.of(), List.of(key(0x66)), List.of(), List.of(), List.of()));
    assertEquals(700L, s.utxoStakeOf(key(0x66)));
    assertTrue(s.isRegistered(key(0x66)));

    assertTrue(s.undoToMark(mark), "a journalled frame must be unwindable to a savepoint");

    assertEquals(0L, s.utxoStakeOf(key(0x66)), "the failed transaction's stake must be unwound");
    assertFalse(s.isRegistered(key(0x66)), "its certificates must be unwound too");
    assertEquals(100L, s.utxoStakeOf(key(0x55)), "the block's earlier transaction must survive");

    // The frame stays a faithful inverse of what remains applied: committing then rolling the whole
    // block back must not double-undo, and must restore the pre-block state exactly.
    s.commitBlock();
    s.rollbackTo(pt(0));
    assertEquals(0L, s.utxoStakeOf(key(0x55)), "a later reorg still undoes the whole block");
  }

  @Test
  void undoToMarkReportsFailureWithoutAnOpenFrame() {
    // Negative: with journaling off (seeding / the boot replay) there is no frame to unwind, so the
    // caller must be told — it has to report the mutations as permanent rather than as a clean
    // skip.
    LedgerState s = new LedgerState();
    assertEquals(-1, s.undoMark(), "no open frame ⇒ no savepoint");
    assertFalse(s.undoToMark(-1));
    assertFalse(s.undoToMark(0));

    s.enableJournal(10);
    s.beginBlock(pt(100));
    assertEquals(0, s.undoMark());
    assertFalse(s.undoToMark(1), "a mark beyond the frame is not a savepoint of it");
  }

  @Test
  void sigmaFoldCensusStartsCleanAndIsNotRolledBack() {
    // The census counts transactions the fold FAILED to apply. It is a diagnostic event count, not
    // ledger state: a reorg must not decrement it, or a node could roll back to "healthy" while its
    // σ still has the hole that was never re-folded.
    LedgerState s = new LedgerState();
    s.enableJournal(10);
    assertTrue(s.sigmaFoldCensus().clean());

    s.beginBlock(pt(100));
    s.sigmaFoldCensus().recordDropped("tx: undecodable");
    s.commitBlock();
    s.rollbackTo(pt(0));

    assertEquals(1, s.sigmaFoldCensus().total(), "a reorg must not erase a recorded σ hole");
  }

  @Test
  void rollbackIsNoOpWhenJournalDisabled() {
    // Without enableJournal the begin/commit frames are inert and rollbackTo does nothing — the
    // forward-only behaviour used by seeding and unit tests.
    LedgerState s = new LedgerState();
    s.beginBlock(pt(100));
    s.applyTransaction(tx(filled(32, 0xA0), List.of(), baseAddress(0x55), 100L));
    s.commitBlock();
    s.rollbackTo(pt(0));
    assertEquals(100L, s.utxoStakeOf(key(0x55))); // not undone
  }

  @Test
  void ar411aTreasuryWithdrawalTotalDoesNotOverflowToASilentNoOp() {
    // Two coins each ≥ 2^63 wrap a plain long sum to ≤ 0; the old `total <= 0 -> return` then made
    // this huge withdrawal silently do nothing. It is malformed (Σ ≫ maxLovelaceSupply). HC42: it
    // now fails closed (RATIFY cannot have enacted it) — and still moves nothing, never a wrapped
    // debit.
    LedgerState s = new LedgerState();
    s.seedPots(new com.zw3rk.bean.ledger.conway.Pots(100L, 0L, 0L));
    byte[] acct = new byte[29];
    acct[0] = (byte) 0xE0;
    java.util.Arrays.fill(acct, 1, 29, (byte) 0x11);
    assertThrows(
        ArithmeticException.class,
        () ->
            s.applyEnactedTreasuryWithdrawals(
                java.util.List.of(acct, acct.clone()),
                java.util.List.of(Long.MAX_VALUE, Long.MAX_VALUE))); // sum overflows a long
    assertEquals(
        100L,
        s.pots().orElseThrow().treasury(),
        "an overflowing (malformed) withdrawal total moves nothing, never a wrapped debit");

    // A valid in-range withdrawal to a registered account debits the treasury.
    LedgerState s2 = new LedgerState();
    s2.seedPots(new com.zw3rk.bean.ledger.conway.Pots(1_000L, 0L, 0L));
    com.zw3rk.bean.ledger.conway.Credential c =
        com.zw3rk.bean.ledger.conway.Credential.keyHash(filledBytes(28, 0x11));
    s2.seedRegisteredStake(java.util.Set.of(c));
    s2.applyEnactedTreasuryWithdrawals(java.util.List.of(acct), java.util.List.of(300L));
    assertEquals(
        700L, s2.pots().orElseThrow().treasury(), "a valid withdrawal debits the treasury");
  }

  private static byte[] filledBytes(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }
}
