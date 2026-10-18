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

import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.DREP;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.OTHER_POOL;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.POOL;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.STAKE;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.delegateBoth;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.delegateDRep;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.delegatePool;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.drepCred;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.held;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.hex;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.input;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.retire;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.tx;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.CertStateSource;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.Tip;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * NDC-4: the mempool asks the validation source for what the new DELEG/POOL rules read. The source
 * answers only for what it is asked, so a credential or pool that was not requested reads as
 * unregistered and the rule would refuse every honest transaction. The request extension and the
 * rules therefore land together; the fixtures 00061-00068 and 00112/00113 exercise exactly this
 * wiring (FixtureRunner admits through the mempool).
 */
final class Regression_ndc4_mempool_requests_delegatee_and_retire_state {

  /** The delegatee pool, the delegator and the delegatee DRep are requested for a delegation. */
  @Test
  void aDelegationRequestsItsPoolItsDelegatorAndItsDRep() {
    Tip tip = new Tip().stake(STAKE).pool(POOL).drep(DREP);
    Mempool mempool = tip.mempool(10, input(1));

    assertTrue(mempool.add(held(tx(1, input(1), List.of(delegateBoth(POOL, drepCred()))))));

    Set<String> pools = new LinkedHashSet<>();
    Set<com.zw3rk.bean.ledger.conway.Credential> credentials = new LinkedHashSet<>();
    tip.requests.forEach(
        request -> {
          pools.addAll(request.poolIds());
          credentials.addAll(request.credentials());
        });
    assertTrue(pools.contains(hex(POOL)), "the delegatee pool: " + pools);
    assertTrue(credentials.contains(STAKE), "the delegator: " + credentials);
    assertTrue(credentials.contains(DREP), "the delegatee DRep: " + credentials);
  }

  /** A pool-only delegation opens the cert-state view (the single-admission pass is stateful). */
  @Test
  void aPoolOnlyDelegationOpensTheCertStateView() {
    Tip tip = new Tip().stake(STAKE).pool(POOL);
    Mempool mempool = tip.mempool(10, input(2));

    assertTrue(mempool.add(held(tx(2, input(2), List.of(delegatePool(POOL))))));

    assertTrue(
        tip.requests.stream().anyMatch(r -> r.poolIds().contains(hex(POOL))),
        "no request named the pool: the rule would have judged against no state");
  }

  /** A retirement requests the retired pool. */
  @Test
  void aRetirementRequestsTheRetiredPool() {
    Tip tip = new Tip().pool(OTHER_POOL);
    Mempool mempool = tip.mempool(10, input(3));

    assertTrue(mempool.add(held(tx(3, input(3), List.of(retire(OTHER_POOL))))));

    assertTrue(tip.requests.stream().anyMatch(r -> r.poolIds().contains(hex(OTHER_POOL))));
  }

  /** A vote-only delegation requests the DRep and no pool. */
  @Test
  void aVoteOnlyDelegationRequestsTheDRepAndNoPool() {
    Tip tip = new Tip().stake(STAKE).drep(DREP);
    Mempool mempool = tip.mempool(10, input(4));

    assertTrue(mempool.add(held(tx(4, input(4), List.of(delegateDRep(drepCred()))))));

    assertTrue(tip.requests.stream().anyMatch(r -> r.credentials().contains(DREP)));
    assertTrue(tip.requests.stream().allMatch(r -> r.poolIds().isEmpty()));
  }

  /**
   * Revalidation after a block re-judges a held delegation against the new tip: the chain retires
   * the pool the held transaction named (POOLREAP), and the transaction is dropped.
   */
  @Test
  void aHeldDelegationIsDroppedOnceTheTipLosesThePool() {
    Tip tip = new Tip().stake(STAKE).pool(POOL);
    Mempool mempool = tip.mempool(10, input(5));
    assertTrue(mempool.add(held(tx(5, input(5), List.of(delegatePool(POOL))))));

    tip.certState = tip.certState.retirePool(hex(POOL)); // POOLREAP removed it
    mempool.revalidate();

    assertTrue(mempool.snapshot().isEmpty(), "the pool is not registered at the new tip");
  }

  /** The static request helpers, the source of truth for what the three call sites ask. */
  @Test
  void theRequestHelpersNameTheDelegateeAndTheRetiredPool() {
    var delegation = tx(6, input(6), List.of(delegateBoth(POOL, drepCred())));
    var retirement = tx(7, input(7), List.of(retire(OTHER_POOL)));

    Set<String> pools = CertStateSource.poolIdsFor(List.of(delegation, retirement));
    assertEquals(Set.of(hex(POOL), hex(OTHER_POOL)), pools);
    Set<com.zw3rk.bean.ledger.conway.Credential> credentials =
        CertStateSource.credentialsFor(List.of(delegation));
    assertTrue(credentials.contains(STAKE));
    assertTrue(credentials.contains(DREP));
    assertFalse(
        CertStateSource.credentialsFor(
                List.of(
                    tx(
                        8,
                        input(8),
                        List.of(
                            delegateDRep(
                                new com.zw3rk.bean.ledger.conway.Cert.DRep.AlwaysAbstain())))))
            .contains(DREP));
  }
}
