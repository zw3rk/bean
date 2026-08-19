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
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import java.util.Arrays;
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
}
