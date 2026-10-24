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

import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.delegateDRep;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.drepCred;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.held;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.input;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.regDRep;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.regStake;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4DelegFixture.tx;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Mempool;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * NDC-C6: a vote delegation to a DRep registered by an earlier held transaction in the mempool is
 * accepted (the DRep twin of {@code Regression_ndc4_cert_pass_accumulator}'s pool case).
 */
final class Regression_ndc_c6_held_drep_registration_visible {

  /** (+) A held DRep registration is what a later vote delegation in the mempool is judged by. */
  @Test
  void aHeldDRepRegistrationIsVisibleToALaterVoteDelegation() {
    Ndc4DelegFixture.Tip tip = new Ndc4DelegFixture.Tip();
    Mempool mempool = tip.mempool(10, input(11), input(12));
    assertTrue(
        mempool.add(held(tx(81, input(11), List.of(regStake(), regDRep())))),
        "the stake credential and the DRep register together");
    assertTrue(
        mempool.add(held(tx(82, input(12), List.of(delegateDRep(drepCred()))))),
        "the delegator votes for the DRep the held transaction registered");
    mempool.revalidate();
    assertEquals(2, mempool.snapshot().size(), "an incremental pass keeps both, in order");
  }

  /** (-) The same vote delegation without the held DRep registration is refused: the control. */
  @Test
  void withoutTheHeldDRepRegistrationTheVoteDelegationIsRefused() {
    Ndc4DelegFixture.Tip tip = new Ndc4DelegFixture.Tip();
    Mempool mempool = tip.mempool(10, input(13), input(14));
    assertTrue(mempool.add(held(tx(83, input(13), List.of(regStake())))));
    assertFalse(
        mempool.add(held(tx(84, input(14), List.of(delegateDRep(drepCred()))))),
        "no held transaction registered the DRep");
  }
}
