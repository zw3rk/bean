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
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.filled;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.input;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.parameterChange;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.proposal;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.proposing;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.GovStateChecks;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * NDC-3 / NDC-4: the enacted view (prev-action roots, constitution guardrails) reaches the forge
 * re-check with the parent state, and does not survive a tick across a boundary.
 *
 * <p>The mempool judges the rules at admission against the view of the pass; the forge re-checks
 * the packed subset against the parent state's view, so a constitution enacted after the
 * transaction was admitted keeps it out of the block ({@code Gov.hs:420-426}, cardano-ledger {@code
 * a8202cd7f3}). When the forge ticks the ledger to a slot whose rules differ from the tip's ({@code
 * ProducerWiring}: {@link Mempool.ForgeValidationState#under}), a boundary lies between the view
 * and the block, which may have enacted a root or a constitution the view does not show: the view
 * is dropped. Owner flip (2026-11-14, G1 follow-up): without the view the re-check cannot place a
 * proposal's parent, and refuses it rather than sign it unjudged; it stays held.
 */
final class Regression_ndc4_forge_recheck_carries_the_enacted_view {

  private static final byte[] SCRIPT = filled(28, 0xA1);

  private static LedgerValidator.EnactedGovView constitution(byte[] script) {
    return new LedgerValidator.EnactedGovView(
        GovStateChecks.PrevRoots.GENESIS, Optional.of(script));
  }

  private static Transaction changingWithoutAPolicy() {
    return proposing(
        1, input(1), proposal(account(0x60), parameterChange(Optional.empty(), Optional.empty())));
  }

  /** The roots (no lineage enacted) without the constitution's guardrails. */
  private static LedgerValidator.EnactedGovView rootsOnly() {
    return new LedgerValidator.EnactedGovView(GovStateChecks.PrevRoots.GENESIS, null);
  }

  /**
   * A mempool that admitted the transaction while it knew the roots but not the constitution, then
   * learns a constitution that names a script the transaction omits.
   */
  private static Mempool admittedBeforeTheConstitutionIsKnown(
      AtomicReference<LedgerValidator.EnactedGovView> view) {
    view.set(rootsOnly());
    Mempool mempool = NdcGovFixtures.mempool(input(1));
    mempool.setEnactedGovViewSource(view::get);
    assertTrue(
        mempool.add(NdcGovFixtures.held(changingWithoutAPolicy())),
        "roots known, constitution not: admitted");
    return mempool;
  }

  /** (-) With the view, the forge re-check drops the transaction. */
  @Test
  void theForgeRecheckRefusesWhatTheConstitutionNowRefuses() {
    AtomicReference<LedgerValidator.EnactedGovView> view = new AtomicReference<>();
    Mempool mempool = admittedBeforeTheConstitutionIsKnown(view);
    List<Mempool.Tx> held = mempool.snapshot();

    view.set(constitution(SCRIPT));

    Mempool.ForgeValidationState parent = mempool.forgeValidationState();
    assertNotNull(parent.enactedGovView());
    assertTrue(
        Mempool.retainForgeable(held, held, null, parent).isEmpty(),
        "a transaction the enacted constitution refuses is not signed into a block");
  }

  /** (+) With the roots and still no constitution the re-check keeps it. */
  @Test
  void withTheRootsAndNoConstitutionTheForgeRecheckKeepsIt() {
    AtomicReference<LedgerValidator.EnactedGovView> view = new AtomicReference<>();
    Mempool mempool = admittedBeforeTheConstitutionIsKnown(view);
    List<Mempool.Tx> held = mempool.snapshot();

    assertEquals(
        1, Mempool.retainForgeable(held, held, null, mempool.forgeValidationState()).size());
  }

  /**
   * (-) Owner flip: without the view the re-check cannot place the parent and does not sign it; it
   * judged less, and kept it, before.
   */
  @Test
  void withoutTheViewTheForgeRecheckRefusesIt() {
    AtomicReference<LedgerValidator.EnactedGovView> view = new AtomicReference<>();
    Mempool mempool = admittedBeforeTheConstitutionIsKnown(view);
    List<Mempool.Tx> held = mempool.snapshot();
    view.set(null);

    Mempool.ForgeValidationState parent = mempool.forgeValidationState();

    assertNull(parent.enactedGovView());
    assertTrue(Mempool.retainForgeable(held, held, null, parent).isEmpty());
  }

  /**
   * A state ticked across a boundary does not carry the tip's view; owner flip: the re-check then
   * does not sign the proposal (−), which stays held for the next block (+).
   */
  @Test
  void aStateTickedAcrossABoundaryDropsTheView() {
    AtomicReference<LedgerValidator.EnactedGovView> view = new AtomicReference<>();
    Mempool mempool = admittedBeforeTheConstitutionIsKnown(view);
    List<Mempool.Tx> held = mempool.snapshot();
    view.set(constitution(SCRIPT));

    Mempool.ForgeValidationState ticked =
        mempool.forgeValidationState().under(new ProtocolParams(0, 0), 11);

    assertNull(ticked.enactedGovView());
    assertTrue(Mempool.retainForgeable(held, held, null, ticked).isEmpty());
    assertEquals(1, mempool.snapshot().size(), "held, not dropped");
  }

  /** The 14-argument form that predates the view carries none. */
  @Test
  void theFormThatPredatesTheViewCarriesNone() {
    Mempool.ForgeValidationState legacy =
        new Mempool.ForgeValidationState(
            NdcGovFixtures.utxo(input(1)),
            new ProtocolParams(0, 0),
            null,
            false,
            null,
            false,
            -1,
            null,
            null,
            11,
            null,
            null,
            null,
            null,
            -1L);
    assertNull(legacy.enactedGovView());
  }
}
