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

import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.INPUT;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.KEY_DEPOSIT;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.OTHER_POOL;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.POOL;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.STAKE;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.delegatePool;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.held;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.input;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.regPool;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.regStake;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.tx;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.unregStake;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.Tip;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * NDC-4 (PLAN 6.16, NDC-C3): the mempool pass folds every kept transaction's certificates into ONE
 * in-place {@code CertState.Accumulator} instead of building a new state per transaction. The cost
 * change is measured by {@code MempoolRevalidationBench}; this pins that the pass still behaves as
 * the per-transaction fold did: a held transaction's registration or deregistration is visible to
 * the candidate and to the held transactions after it, in arrival order, through admission,
 * incremental revalidation and the full rebuild, and a transaction the pass drops leaves no trace.
 */
final class Regression_ndc4_cert_pass_accumulator {

  private static Credential cred(int i) {
    // A test-ring key (HC29): the certificate it authorises carries a real witness.
    return Credential.keyHash(MempoolTxs.keyHash(0x80 + i));
  }

  private static List<Cert> registerAndDelegate(Credential c) {
    return List.of(
        new Cert.RegStaking(c, OptionalLong.of(KEY_DEPOSIT)),
        new Cert.DelegStaking(c, new Cert.Delegatee.Stake(POOL)));
  }

  /** (+) A held registration is what a later delegation in the same mempool is judged against. */
  @Test
  void aHeldRegistrationIsVisibleToALaterDelegation() {
    Tip tip = new Tip().pool(POOL);
    Mempool mempool = tip.mempool(10, input(1), input(2));
    assertTrue(mempool.add(held(tx(1, input(1), List.of(regStake())))));
    assertTrue(
        mempool.add(held(tx(2, input(2), List.of(delegatePool(POOL))))),
        "the delegator is registered by the held transaction");
    mempool.revalidate();
    assertEquals(2, mempool.snapshot().size(), "an incremental pass keeps both, in order");
  }

  /** (-) The same delegation without the held registration is refused: the control for the (+). */
  @Test
  void withoutTheHeldRegistrationTheDelegationIsRefused() {
    Tip tip = new Tip().pool(POOL);
    Mempool mempool = tip.mempool(10, input(3));
    assertFalse(mempool.add(held(tx(3, input(3), List.of(delegatePool(POOL))))));
    assertEquals(
        1L,
        mempool
            .registrationRefusals()
            .count(LedgerValidator.RegistrationRule.STAKE_NOT_REGISTERED));
  }

  /** (-) A held deregistration makes a later delegation of the same credential a refusal. */
  @Test
  void aHeldDeregistrationIsVisibleToALaterDelegation() {
    Tip tip = new Tip().stake(STAKE).pool(POOL);
    Mempool mempool = tip.mempool(10, input(4), input(5));
    assertTrue(mempool.add(held(tx(4, input(4), List.of(unregStake())))));
    assertFalse(
        mempool.add(held(tx(5, input(5), List.of(delegatePool(POOL))))),
        "the held transaction already removed the account");
  }

  /**
   * (+/-) Many held delegations with distinct credentials, then an incremental and a full
   * revalidation: every one is kept, and a second registration of any of them is still refused
   * afterwards, so the accumulator a pass ends with is the state the next pass starts from.
   */
  @Test
  void manyHeldDelegationsSurviveRevalidationAndStayVisible() {
    int n = 60;
    Tip tip = new Tip().pool(POOL);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (int i = 0; i <= n; i++) {
      utxo.put(input(i), UtxoEntry.ofCoin(INPUT));
    }
    Mempool mempool = tip.mempool(10, utxo.keySet().toArray(new Transaction.Input[0]));
    for (int i = 0; i < n; i++) {
      assertTrue(
          mempool.add(held(tx(i, input(i), registerAndDelegate(cred(i))))),
          "delegation " + i + " admitted");
    }
    assertEquals(n, mempool.snapshot().size());
    mempool.revalidate();
    assertEquals(n, mempool.snapshot().size(), "incremental pass keeps all");
    mempool.revalidate(utxo);
    assertEquals(n, mempool.snapshot().size(), "full rebuild keeps all");
    assertFalse(
        mempool.add(
            held(
                tx(
                    n,
                    input(n),
                    List.of(new Cert.RegStaking(cred(n / 2), OptionalLong.of(KEY_DEPOSIT)))))),
        "a credential a held transaction registered cannot be registered again");
    assertEquals(n, mempool.snapshot().size());
  }

  /**
   * (-) A held registration that the chain overtakes (the credential is registered at the new tip)
   * is dropped, and the delegation after it is judged against the tip alone, where it is valid.
   */
  @Test
  void aDroppedRegistrationLeavesTheDelegationJudgedAgainstTheTip() {
    Tip tip = new Tip().pool(POOL);
    Mempool mempool = tip.mempool(10, input(6), input(7));
    assertTrue(mempool.add(held(tx(6, input(6), List.of(regStake())))));
    assertTrue(mempool.add(held(tx(7, input(7), List.of(delegatePool(POOL))))));
    tip.stake(STAKE); // the chain registers the credential itself
    mempool.revalidate();
    assertEquals(
        1, mempool.snapshot().size(), "the duplicate registration goes, the delegation stays");
  }

  /**
   * (+/-) The rule an incremental pass judges from the pass state alone: a delegation names a pool
   * that only an EARLIER held transaction registers. The incremental pass re-checks the delegatee
   * pool against the pass's certificate state, so it keeps the delegation only if the registration
   * was folded into that state first; and when the registration is gone the delegation goes too.
   */
  @Test
  void anIncrementalPassJudgesADelegationAgainstAnEarlierHeldPoolRegistration() {
    Tip tip = new Tip().stake(STAKE);
    Mempool mempool = tip.mempool(10, input(8), input(9));
    assertTrue(mempool.add(held(tx(8, input(8), List.of(regPool(OTHER_POOL))))));
    assertTrue(
        mempool.add(held(tx(9, input(9), List.of(delegatePool(OTHER_POOL))))),
        "the pool is registered by the held transaction");
    mempool.revalidate();
    assertEquals(
        2, mempool.snapshot().size(), "kept: the earlier registration was folded into the pass");

    Tip alone = new Tip().stake(STAKE);
    Mempool without = alone.mempool(10, input(9));
    assertFalse(
        without.add(held(tx(9, input(9), List.of(delegatePool(OTHER_POOL))))),
        "control: with no held registration the same delegation is refused");
  }
}
