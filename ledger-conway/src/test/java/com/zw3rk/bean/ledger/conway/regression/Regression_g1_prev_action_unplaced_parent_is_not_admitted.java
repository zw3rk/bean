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

import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.account;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.blockValidator;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.held;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.id;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.inBlock;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.input;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.parameterChange;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.proposal;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.proposing;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovStateChecks;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.TxGovernance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * G1 follow-up (owner flip, 2026-11-14): the parent rule ({@code proposalsAddAction}, upstream
 * {@code InvalidPrevGovActionId}, cardano-ledger {@code a8202cd7f3} {@code Conway/Rules/Gov.hs:564
 * -566}) answered UNJUDGED on an admission validator whenever the enacted roots were not known and
 * the parent was not tabled or proposed earlier in the same transaction. A ParameterChange,
 * UpdateCommittee, NewConstitution or NoConfidence with a dangling parent was therefore admitted
 * and forged, and the network rejected the block. An admission validator now refuses what the rule
 * cannot judge, for every purpose; chain data is unchanged.
 */
final class Regression_g1_prev_action_unplaced_parent_is_not_admitted {

  private static final GovActionId DANGLING = new GovActionId(id(0xD7), 0);
  private static final GovActionId TABLED = new GovActionId(id(0xD8), 0);

  /** The four purposes with a parent other than the hard fork (see the G1 test for that one). */
  private static final Map<String, Function<Optional<GovActionId>, GovAction>> PURPOSES =
      Map.of(
          "ParameterChange",
          prev -> parameterChange(prev, Optional.empty()),
          "UpdateCommittee",
          GovAction.UpdateCommittee::new,
          "NewConstitution",
          prev -> new GovAction.NewConstitution(prev, Optional.empty(), Optional.empty()),
          "NoConfidence",
          GovAction.NoConfidence::new);

  private static LedgerValidator.EnactedGovView genesisRoots() {
    return new LedgerValidator.EnactedGovView(GovStateChecks.PrevRoots.GENESIS, null);
  }

  private static Transaction proposingWith(int tag, GovAction action) {
    return proposing(tag, input(tag), proposal(account(0x60), action));
  }

  /** A mempool over inputs 1..8 with {@code gov} and the given view source (null: none). */
  private static Mempool mempool(
      java.util.function.Supplier<GovState> gov,
      java.util.function.Supplier<LedgerValidator.EnactedGovView> view) {
    Transaction.Input[] inputs = new Transaction.Input[8];
    for (int i = 0; i < inputs.length; i++) {
      inputs[i] = input(i + 1);
    }
    Mempool mempool = NdcGovFixtures.mempool(inputs);
    mempool.setGovStateSource(gov);
    mempool.requireGovState();
    if (view != null) {
      mempool.setEnactedGovViewSource(view);
    }
    return mempool;
  }

  // ── (−) the mempool ─────────────────────────────────────────────────────────────────────────

  /** (−) No roots: a dangling parent, and no parent (which could follow a root), are refused. */
  @Test
  void withoutTheRootsAnUnplacedParentIsRefusedForEveryPurpose() {
    PURPOSES.forEach(
        (name, action) -> {
          Mempool mempool = mempool(() -> GovState.EMPTY, null);
          assertFalse(
              mempool.add(held(proposingWith(1, action.apply(Optional.of(DANGLING))))),
              name + ": dangling parent");
          assertFalse(
              mempool.add(held(proposingWith(2, action.apply(Optional.empty())))),
              name + ": no parent, roots unknown");
        });
  }

  /** (−) With the roots the rule runs and refuses the dangling parent itself. */
  @Test
  void withTheRootsADanglingParentIsRefusedForEveryPurpose() {
    PURPOSES.forEach(
        (name, action) ->
            assertFalse(
                mempool(
                        () -> GovState.EMPTY,
                        Regression_g1_prev_action_unplaced_parent_is_not_admitted::genesisRoots)
                    .add(held(proposingWith(3, action.apply(Optional.of(DANGLING))))),
                name));
  }

  /** (−) Without any governance state nothing can be placed. */
  @Test
  void withoutGovernanceStateEveryParentIsRefused() {
    PURPOSES.forEach(
        (name, action) ->
            assertFalse(
                mempool(
                        () -> null,
                        Regression_g1_prev_action_unplaced_parent_is_not_admitted::genesisRoots)
                    .add(held(proposingWith(4, action.apply(Optional.empty())))),
                name));
  }

  // ── (−) the forge re-check ──────────────────────────────────────────────────────────────────

  /** (−) Admitted with the roots known; the forge then has none: it does not sign the proposal. */
  @Test
  void theForgeReCheckDropsAProposalWhoseParentItCannotPlace() {
    PURPOSES.forEach(
        (name, action) -> {
          AtomicReference<LedgerValidator.EnactedGovView> view =
              new AtomicReference<>(genesisRoots());
          Mempool mempool = mempool(() -> GovState.EMPTY, view::get);
          assertTrue(mempool.add(held(proposingWith(5, action.apply(Optional.empty())))), name);
          List<Mempool.Tx> held = mempool.snapshot();
          assertEquals(
              1,
              Mempool.retainForgeable(held, held, null, mempool.forgeValidationState()).size(),
              name + ": with the roots it is signed");

          view.set(null);

          assertTrue(
              Mempool.retainForgeable(held, held, null, mempool.forgeValidationState()).isEmpty(),
              name + ": without them it is not");
        });
  }

  // ── (+) the valid neighbours ────────────────────────────────────────────────────────────────

  /** (+) With the roots, a proposal from the (genesis) root is admitted for every purpose. */
  @Test
  void withTheRootsAProposalFromTheRootIsAdmitted() {
    PURPOSES.forEach(
        (name, action) ->
            assertTrue(
                mempool(
                        () -> GovState.EMPTY,
                        Regression_g1_prev_action_unplaced_parent_is_not_admitted::genesisRoots)
                    .add(held(proposingWith(6, action.apply(Optional.empty())))),
                name));
  }

  /** (+) Without the roots, a parent of the same purpose tabled in the state is placed. */
  @Test
  void withoutTheRootsATabledParentOfTheSamePurposeIsAdmitted() {
    PURPOSES.forEach(
        (name, action) -> {
          GovState tabled =
              GovState.EMPTY.applyTx(
                  TABLED.txId(),
                  new TxGovernance(
                      List.of(proposal(account(0x60), action.apply(Optional.empty()))), Map.of()));
          assertTrue(
              mempool(() -> tabled, null)
                  .add(held(proposingWith(7, action.apply(Optional.of(TABLED))))),
              name);
        });
  }

  /** (+) Chain data without the roots does not judge a dangling parent (refused nowhere here). */
  @Test
  void chainDataWithoutTheRootsLeavesADanglingParentUnjudged() {
    PURPOSES.forEach(
        (name, action) -> {
          LedgerValidator v = blockValidator(input(8));
          v.setGovState(GovState.EMPTY);
          assertDoesNotThrow(
              () ->
                  v.applyBlockTransaction(
                      inBlock(proposingWith(8, action.apply(Optional.of(DANGLING))))),
              name);
        });
  }
}
