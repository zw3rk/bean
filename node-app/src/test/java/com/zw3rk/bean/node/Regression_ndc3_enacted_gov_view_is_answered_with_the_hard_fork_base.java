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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovStateChecks;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.node.RatifyMonitor.EnactedChain;
import com.zw3rk.bean.node.RatifyMonitor.Guardrails;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * NDC-3 / NDC-4: the GOV prev-action and guardrails rules are judged against one source of the
 * enacted state, the one the hard-fork base is read from.
 *
 * <p>The roots are {@code ensPrevGovActionIds} (cardano-ledger {@code a8202cd7f3} {@code pRootsL},
 * {@code Governance/Proposals.hs:297-333}) and the guardrails script is the enacted constitution's
 * ({@code constitutionGuardrailsScriptHashL}, {@code Rules/Ledger.hs:432}). Both come from {@link
 * RatifyMonitor.EnactedChain}, answered only when the served protocol version is the chain's own
 * ({@link EnactedChain#standsAt}), as {@link GovernanceBoot#wireHardForkBase} answers its base: a
 * root one boundary ahead of the version would refuse a valid proposal. The constitution is held in
 * memory only; a chain that does not know it still answers its roots.
 */
final class Regression_ndc3_enacted_gov_view_is_answered_with_the_hard_fork_base {

  /** A served protocol-parameter array: 13 entries, index 12 the protocol version [10, 0]. */
  private static final byte[] SERVED_10_0 =
      HexFormat.of().parseHex("8D000000000000000000000000820A00");

  private static final Governance.ProtocolVersion V10_0 = new Governance.ProtocolVersion(10, 0);
  private static final Governance.ProtocolVersion V11_0 = new Governance.ProtocolVersion(11, 0);

  private static final GovActionId PPARAMS_ROOT = new GovActionId(bytes(32, 0xA1), 0);
  private static final GovActionId HARD_FORK_ROOT = new GovActionId(bytes(32, 0xA2), 1);
  private static final byte[] SCRIPT = bytes(28, 0xC3);

  private static byte[] bytes(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  private static GovRelation relation() {
    return GovRelation.ROOT
        .withEnacted(RatifyRules.Purpose.PPARAMS, PPARAMS_ROOT)
        .withEnacted(RatifyRules.Purpose.HARD_FORK, HARD_FORK_ROOT);
  }

  private static LedgerValidator.EnactedGovView answer(EnactedChain chain, byte[] served) {
    return GovernanceBoot.enactedGovViewSource(() -> served, () -> chain).get();
  }

  // ---- the view ----------------------------------------------------------------------------

  /** (+) A chain that stands at the served version answers its roots and its constitution. */
  @Test
  void aChainStandingAtTheServedVersionAnswersRootsAndGuardrails() {
    EnactedChain chain =
        new EnactedChain(relation(), Optional.empty(), true, new Guardrails(Optional.of(SCRIPT)));

    LedgerValidator.EnactedGovView view = answer(chain, SERVED_10_0);

    assertNotNull(view);
    assertEquals(Optional.of(PPARAMS_ROOT), view.roots().pparamUpdate());
    assertEquals(Optional.of(HARD_FORK_ROOT), view.roots().hardFork());
    assertEquals(Optional.empty(), view.roots().committee());
    assertEquals(Optional.empty(), view.roots().constitution());
    assertArrayEquals(SCRIPT, view.guardrailScriptHash().orElseThrow());
  }

  /** (+) A constitution with no guardrails script is "none", which is not "unknown". */
  @Test
  void aConstitutionWithoutAScriptIsKnownToHaveNone() {
    EnactedChain chain =
        new EnactedChain(relation(), Optional.empty(), true, new Guardrails(Optional.empty()));
    assertEquals(Optional.empty(), answer(chain, SERVED_10_0).guardrailScriptHash());
  }

  /** (+) Roots are answered without the constitution; the guardrails are then "unknown". */
  @Test
  void aChainThatDoesNotKnowTheConstitutionStillAnswersItsRoots() {
    EnactedChain chain = new EnactedChain(relation(), Optional.empty(), true);

    LedgerValidator.EnactedGovView view = answer(chain, SERVED_10_0);

    assertNotNull(view);
    assertEquals(Optional.of(PPARAMS_ROOT), view.roots().pparamUpdate());
    assertNull(view.guardrailScriptHash(), "unknown, not 'none'");
  }

  /**
   * (-) A chain one boundary ahead of (or unversioned beside) the served version answers nothing.
   */
  @Test
  void aChainNotAtTheServedVersionIsUnknown() {
    EnactedChain ahead =
        new EnactedChain(relation(), Optional.of(V11_0), false, new Guardrails(Optional.empty()));
    assertNull(answer(ahead, SERVED_10_0));

    EnactedChain unversioned =
        new EnactedChain(relation(), Optional.empty(), false, new Guardrails(Optional.empty()));
    assertNull(answer(unversioned, SERVED_10_0));

    EnactedChain level =
        new EnactedChain(relation(), Optional.of(V10_0), false, new Guardrails(Optional.empty()));
    assertNotNull(answer(level, SERVED_10_0));
  }

  /** (-) Nothing served, no chain, or a served array that cannot be read is unknown. */
  @Test
  void anUnreadableSourceIsUnknown() {
    EnactedChain chain = new EnactedChain(relation(), Optional.empty(), true);
    assertNull(answer(chain, null));
    assertNull(answer(chain, new byte[] {(byte) 0x80}));
    assertNull(answer(null, SERVED_10_0));
  }

  /** The view and the hard-fork base are answered together or not at all, for the same root. */
  @Test
  void theViewAndTheHardForkBaseAreAnsweredTogetherFromTheSameRoot() {
    List<EnactedChain> chains =
        List.of(
            new EnactedChain(relation(), Optional.empty(), true),
            new EnactedChain(relation(), Optional.of(V10_0), false),
            new EnactedChain(relation(), Optional.of(V11_0), false),
            new EnactedChain(relation(), Optional.empty(), false));
    for (EnactedChain chain : chains) {
      LedgerValidator.EnactedGovView view = answer(chain, SERVED_10_0);
      assertEquals(chain.standsAt(V10_0), view != null, chain.toString());
      if (view != null) {
        assertEquals(
            chain.relation().hardFork(),
            view.roots().hardFork(),
            "the hard-fork root of the view is the base's");
      }
    }
  }

  /** Either consumer may be absent. */
  @Test
  void bothConsumersMayBeAbsent() {
    GovernanceBoot.wireEnactedGovView(
        null, null, () -> SERVED_10_0, () -> new EnactedChain(relation(), Optional.empty(), true));
  }

  // ---- the monitor --------------------------------------------------------------------------

  private static RatifyMonitor monitor(GovRelation built) {
    return new RatifyMonitor(
        EpochSchedule.forNetwork("preview"),
        1000,
        built,
        () -> GovState.EMPTY,
        () -> VoteDelegationState.EMPTY,
        (Credential c) -> 0L,
        Map::of,
        () -> SERVED_10_0,
        epoch ->
            new Inputs(
                new DRepStakeDistribution(Map.of()),
                cred -> false,
                List.of(),
                0L,
                new CommitteeState(List.of(), Ratio.ZERO, false, false),
                id -> 1_000_000L,
                GovernanceEnactment.UNBOUNDED_TREASURY));
  }

  /** The constitution a monitor is booted on is published with the chain it was built with. */
  @Test
  void bootGuardrailsArePublishedWithTheChainAsBuilt() {
    RatifyMonitor monitor = monitor(relation());
    assertNull(monitor.enactedChain().guardrails(), "unknown until the boot says");

    monitor.bootGuardrails(Optional.of(SCRIPT));

    EnactedChain chain = monitor.enactedChain();
    assertEquals(relation(), chain.relation());
    assertArrayEquals(SCRIPT, chain.guardrails().script().orElseThrow());
    assertTrue(chain.asBuilt());
  }

  // ---- what an enacted boundary does to the constitution ------------------------------------

  private static GovState tabled(GovActionId id, GovAction action) {
    return GovState.seeded(
        Map.of(id, new Governance.ProposalProcedure(0, bytes(29, 0xE0), action)), Map.of());
  }

  private static RatifyLoop.Outcome enacting(GovActionId... ids) {
    return new RatifyLoop.Outcome(new byte[0], GovRelation.ROOT, List.of(ids), List.of());
  }

  @Test
  void anEnactedConstitutionReplacesTheGuardrailsAndOtherActionsLeaveThem() {
    GovActionId constitution = new GovActionId(bytes(32, 0xB1), 0);
    GovActionId info = new GovActionId(bytes(32, 0xB2), 0);
    GovState gov =
        tabled(constitution, new GovAction.NewConstitution(Optional.empty(), Optional.of(SCRIPT)));
    Guardrails before = new Guardrails(Optional.empty());

    Guardrails after = RatifyMonitor.guardrailsAfter(before, gov, enacting(constitution));
    assertArrayEquals(SCRIPT, after.script().orElseThrow());

    // Nothing enacted, or an info action enacted: the constitution stands.
    assertSame(before, RatifyMonitor.guardrailsAfter(before, gov, enacting()));
    GovState other = tabled(info, new GovAction.InfoAction());
    assertSame(before, RatifyMonitor.guardrailsAfter(before, other, enacting(info)));
  }

  @Test
  void anEnactedActionThatCannotBeResolvedMakesTheGuardrailsUnknown() {
    GovActionId unresolved = new GovActionId(bytes(32, 0xB3), 0);
    Guardrails before = new Guardrails(Optional.of(SCRIPT));

    assertNull(RatifyMonitor.guardrailsAfter(before, GovState.EMPTY, enacting(unresolved)));
    assertNull(RatifyMonitor.guardrailsAfter(before, null, enacting(unresolved)));
  }

  @Test
  void unknownStaysUnknownUntilAConstitutionIsEnacted() {
    GovActionId info = new GovActionId(bytes(32, 0xB2), 0);
    assertNull(
        RatifyMonitor.guardrailsAfter(
            null, tabled(info, new GovAction.InfoAction()), enacting(info)));

    GovActionId constitution = new GovActionId(bytes(32, 0xB1), 0);
    Guardrails known =
        RatifyMonitor.guardrailsAfter(
            null,
            tabled(constitution, new GovAction.NewConstitution(Optional.empty(), Optional.empty())),
            enacting(constitution));
    assertEquals(Optional.empty(), known.script(), "a constitution without a script is known");
  }

  /** The roots of the chain are those a validator's prev-action rule reads. */
  @Test
  void theRootsAreThoseOfTheRelation() {
    assertEquals(Optional.of(PPARAMS_ROOT), GovStateChecks.PrevRoots.of(relation()).pparamUpdate());
  }

  // ---- SOAK-WIRE: the monitored-rule soak reads the same view ------------------------------

  /**
   * The soak's snapshot boot hands the enactors no validator, so nothing wired the validator's
   * enacted view and {@code GOV_PREV_ACTION} (roots half) and {@code GOV_GUARDRAILS} judged
   * nothing. {@link ReplayGovernance#wireEnactedGovView} installs the node's own source.
   */
  @Test
  void theSoakWiringGivesTheBlockValidatorTheEnactedView() {
    BlockValidator validator = new BlockValidator(new java.util.HashMap<>(), null, 0, false);
    assertNull(validator.enactedGovViewNow(), "(-) unwired: no view, the rules judge nothing");

    RatifyMonitor monitor = monitor(relation());
    monitor.bootGuardrails(Optional.of(SCRIPT));
    ReplayGovernance.wireEnactedGovView(validator, () -> SERVED_10_0, monitor);

    LedgerValidator.EnactedGovView view = validator.enactedGovViewNow();
    assertNotNull(view, "(+) wired: the monitor's chain at the served version");
    assertEquals(Optional.of(PPARAMS_ROOT), view.roots().pparamUpdate());
    assertEquals(Optional.of(HARD_FORK_ROOT), view.roots().hardFork());
    assertArrayEquals(SCRIPT, view.guardrailScriptHash().orElseThrow());
  }

  /** (-) The soak wiring answers nothing while the served version is unreadable. */
  @Test
  void theSoakWiringAnswersNothingForUnreadableServedParameters() {
    BlockValidator validator = new BlockValidator(new java.util.HashMap<>(), null, 0, false);
    ReplayGovernance.wireEnactedGovView(
        validator, () -> new byte[] {(byte) 0x80}, monitor(relation()));
    assertNull(validator.enactedGovViewNow());
  }
}
