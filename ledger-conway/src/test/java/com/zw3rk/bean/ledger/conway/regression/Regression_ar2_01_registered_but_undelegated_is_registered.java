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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRetirement;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * AR2-01 — a credential that is REGISTERED on chain but delegates to no pool must be seeded as
 * registered.
 *
 * <p>{@code seedDelegations} was the only bootstrap writer of {@code registeredStake}, so bean's
 * registered population was silently the DELEGATED population. Harmless while nothing enforced
 * membership; the #204 withdrawal-drain work then began enforcing it. {@code LedgerState.lookup}
 * marks every asked-for credential {@code queried} but resolves it only when {@code
 * registeredStake.contains(c)}, so the {@code covers} guard passes and the rule reads back "not
 * registered" — false-rejecting a chain-valid withdrawal, and the same seed drives
 * {@code ProposalReturnAccountDoesNotExist}.
 *
 * <p>The population is not theoretical: bean's own POOLREAP path ({@code clearDelegationsTo})
 * manufactures registered-undelegated credentials at every pool retirement, and re-registering an
 * already-registered credential is itself invalid — so once missed, such a credential can never
 * re-enter the set.
 *
 * <p>This is exactly the population the -04 remediation documented as unusable for membership
 * ("enforcing them on that state would reject chain-valid transactions… a chain split"). The fix is
 * to make the population complete rather than to stop enforcing.
 */
final class Regression_ar2_01_registered_but_undelegated_is_registered {

  private static Credential cred(int fill) {
    byte[] h = new byte[28];
    Arrays.fill(h, (byte) fill);
    return Credential.keyHash(h);
  }

  private static byte[] poolId(int fill) {
    byte[] p = new byte[28];
    Arrays.fill(p, (byte) fill);
    return p;
  }

  /** Seed a ledger the way the production snapshot path now does. */
  private static LedgerState seededLikeProduction(boolean withRegistrationSeed) {
    LedgerState ls = new LedgerState();
    Credential delegated = cred(0x11);
    Credential undelegated = cred(0x22);
    // Both seed sites decode the FULL accounts map and seed rewards from it — every registered
    // credential is present here, delegating or not.
    ls.seedRewards(Map.of(delegated, 500L, undelegated, 250_000L));
    if (withRegistrationSeed) {
      ls.seedRegisteredStake(Set.of(delegated, undelegated));
    }
    ls.seedDelegations(Map.of(delegated, poolId(0xA1))); // only the delegating one
    return ls;
  }

  @Test
  void anUndelegatedRegisteredCredentialResolvesAsRegistered() {
    LedgerState ls = seededLikeProduction(true);
    Credential undelegated = cred(0x22);

    RewardAccountView.Accounts accounts = ls.lookup(List.of(undelegated));

    assertTrue(
        accounts.covers(undelegated),
        "precondition: lookup marks every asked-for credential queried, registered or not — which is"
            + " why the membership verdict fires rather than deferring");
    assertTrue(
        accounts.isRegistered(undelegated),
        "a credential registered on chain but delegating to no pool must read back REGISTERED;"
            + " otherwise the #204 rules false-reject its chain-valid withdrawal");
    assertEquals(
        250_000L,
        accounts.registeredBalances().get(undelegated),
        "and its reward balance must resolve, since the drain rule compares against it");
  }

  @Test
  void theDelegatedCredentialIsUnaffected() {
    // The over-correction direction: seeding registration separately must not disturb delegation.
    LedgerState ls = seededLikeProduction(true);
    Credential delegated = cred(0x11);

    assertTrue(
        ls.lookup(List.of(delegated)).isRegistered(delegated),
        "a delegating credential stays registered");
    assertTrue(
        ls.delegatedPool(delegated).isPresent(),
        "and its delegation is untouched");
  }

  @Test
  void withoutTheRegistrationSeedTheCredentialIsInvisible() {
    // The defect itself, pinned: this is what every snapshot-bootstrapped node saw.
    LedgerState ls = seededLikeProduction(false);
    Credential undelegated = cred(0x22);

    RewardAccountView.Accounts accounts = ls.lookup(List.of(undelegated));
    assertTrue(accounts.covers(undelegated), "still queried — so the rule does not defer");
    assertTrue(
        !accounts.isRegistered(undelegated),
        "delegation-only seeding reports a registered credential as unregistered; this is the"
            + " false-reject, and it is why the production seed sites must pass the full key set");
  }

  // ── AR2-20 — the same seed decides where 500 ADA goes ──────────────────────
  // reapRetiredPools (LedgerState.java:592) routes the POOLREAP deposit refund on the SAME
  // `registeredStake.contains(rewardCred)` membership: refund to the credential if registered,
  // else "unclaimed" to the treasury. So on a snapshot-bootstrapped node a retiring pool whose
  // reward account is registered-but-undelegated paid its deposit to the treasury — a monotone,
  // silently-accumulating reward/treasury divergence rather than a reject.
  //
  // The existing Regression_poolreap_deposit_refund_sigma covers the LIVE cert path, which was
  // never broken: applyStakeCerts writes registeredStake directly (line 442). Only the bootstrap
  // seed was incomplete, so the discriminating scenario has to be seeded, not certified.

  private static final long POOL_DEPOSIT = 500_000_000L; // 500 ADA
  private static final byte[] RETIRING = poolId(0xD0);

  /** Pool params whose reward account is the registered-but-UNDELEGATED credential 0x22. */
  private static PoolParameters retiringPoolParams() {
    return new PoolParameters(
        1_000L, 340L, Ratio.of(1, 50), cred(0x22), List.of(cred(0x77)));
  }

  /** A ledger bootstrapped the way SnapshotLedgerStateFactory does, with a pool due to retire. */
  private static LedgerState bootstrappedWithRetiringPool(boolean withRegistrationSeed) {
    LedgerState ls = seededLikeProduction(withRegistrationSeed);
    ls.seedPoolParams(Map.of(HexFormat.of().formatHex(RETIRING), retiringPoolParams()));
    ls.seedPoolDeposit(POOL_DEPOSIT);
    ls.seedPots(new Pots(1_000L, 0L, 0L)); // treasury = 1000, so a misroute is visible
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 300L);
    ls.applyStakeCerts(
        new TxStakeCerts(
            List.of(), List.of(), List.of(), List.of(), List.of(new PoolRetirement(RETIRING, 301L))));
    return ls;
  }

  @Test
  void aRetiringPoolRefundsToItsUndelegatedRewardAccountNotTheTreasury() {
    LedgerState ls = bootstrappedWithRetiringPool(true);
    Credential rewardAccount = cred(0x22);
    long before = ls.rewardBalanceOf(rewardAccount);

    ls.tickEpoch(); // 300 -> 301: SNAP, then POOLREAP reaps RETIRING

    assertEquals(
        before + POOL_DEPOSIT,
        ls.rewardBalanceOf(rewardAccount),
        "the deposit is refunded to the pool's reward account: registration, not delegation, is"
            + " what makes a refund claimable (cardano-ledger PoolReap.hs:145-178)");
    assertEquals(
        1_000L,
        ls.pots().orElseThrow().treasury(),
        "and the treasury is untouched — the refund was claimed, so nothing is unclaimed");
  }

  @Test
  void withoutTheRegistrationSeedTheRefundMisroutesToTheTreasury() {
    // The defect itself, pinned on the money: this is AR2-20 on every snapshot-bootstrapped node.
    LedgerState ls = bootstrappedWithRetiringPool(false);
    Credential rewardAccount = cred(0x22);
    long before = ls.rewardBalanceOf(rewardAccount);

    ls.tickEpoch();

    assertEquals(
        before,
        ls.rewardBalanceOf(rewardAccount),
        "delegation-only seeding leaves the reward account looking unregistered, so it is never"
            + " credited");
    assertEquals(
        1_000L + POOL_DEPOSIT,
        ls.pots().orElseThrow().treasury(),
        "and its 500 ADA is booked as unclaimed into the treasury — the divergence AR2-20 records");
  }
}
