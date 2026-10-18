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
package com.zw3rk.bean.ledger.conway.ndc;

import static com.zw3rk.bean.ledger.conway.ndc.SyntheticLedgerFixtures.ERA_REF;
import static com.zw3rk.bean.ledger.conway.ndc.SyntheticLedgerFixtures.fixture;
import static com.zw3rk.bean.ledger.conway.ndc.SyntheticLedgerFixtures.paramsRef;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.ndc.FixtureRunner.Observed;
import com.zw3rk.bean.ledger.conway.ndc.FixtureRunner.Outcome;
import com.zw3rk.bean.ledger.conway.ndc.FixtureRunner.Path;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Stage 2 of the builder and the runner's routing. Every input is hand-built here: a synthetic
 * fixture document, a two-element legacy output, a credential written out in CBOR.
 */
final class InitialLedgerStateTest {

  private static final String H28_KEY = "33".repeat(28);
  private static final String H28_POOL = "44".repeat(28);
  private static final String H28_DREP = "55".repeat(28);
  private static final String H28_SCRIPT = "66".repeat(28);
  private static final String H32_TX = "77".repeat(32);
  private static final String PTR =
      "{\"transaction\":{\"slot\":0,\"transaction_index\":0},\"certificate_index\":0}";

  /** One of everything the builder maps. */
  private static final String STATE =
      "{\"utxo\":[{\"input\":\"825820"
          + "11".repeat(32)
          + "00\",\"output\":\"82581d60"
          + "22".repeat(28)
          + "1a002dc6c0\"}],"
          + "\"pools\":[\""
          + H28_POOL
          + "\"],"
          + "\"accounts\":[{\"credential\":\"8200581c"
          + H28_KEY
          + "\",\"deposit\":2000000,\"rewards\":7,"
          + "\"pool\":{\"id\":\""
          + H28_POOL
          + "\",\"delegated_at\":"
          + PTR
          + "},"
          + "\"drep\":{\"id\":\"8200581c"
          + H28_DREP
          + "\",\"delegated_at\":"
          + PTR
          + "}},"
          + "{\"credential\":\"8201581c"
          + H28_SCRIPT
          + "\",\"deposit\":2000000}],"
          + "\"dreps\":[{\"credential\":\"8200581c"
          + H28_DREP
          + "\",\"deposit\":500000000,\"registered_at\":"
          + PTR
          + ",\"valid_until\":100}],"
          + "\"proposals\":[[{\"transaction_id\":\""
          + H32_TX
          + "\",\"proposal_index\":0},\"HardFork(10.1)\",6]],"
          + "\"proposals_roots\":{\"hard_fork\":{\"transaction_id\":\""
          + H32_TX
          + "\",\"proposal_index\":0}},"
          + "\"pots\":{\"treasury\":1234,\"reserves\":0}}";

  @TempDir java.nio.file.Path tmp;
  java.nio.file.Path root;

  @BeforeEach
  void setUp() throws IOException {
    root = SyntheticLedgerFixtures.root(tmp);
  }

  private LedgerFixture fixtureWith(String state, String txHex) {
    return fixture(root, "preprod", 100, ERA_REF, paramsRef(null), state, txHex);
  }

  private InitialLedgerState build(LedgerFixture fx) {
    return InitialLedgerState.build(
        fx, fx.params().stakePoolDeposit(), FixtureStateBuilder.build(fx).epochOfSlot());
  }

  @Test
  void buildsEveryPartOfTheSeededState() {
    InitialLedgerState st = build(fixtureWith(STATE, "84a0"));
    Credential key = Credential.keyHash(HexHelper.bytes(H28_KEY));
    Credential script = Credential.scriptHash(HexHelper.bytes(H28_SCRIPT));
    Credential drep = Credential.keyHash(HexHelper.bytes(H28_DREP));

    // UTxO: one entry, and every caller gets its own mutable copy.
    assertEquals(1, st.freshUtxo().size());
    assertNotSame(st.freshUtxo(), st.freshUtxo());

    CertState cs = st.certState();
    assertEquals(2_000_000L, cs.stakeDeposits().get(key));
    assertEquals(2_000_000L, cs.stakeDeposits().get(script));
    assertEquals(H28_POOL, cs.delegations().get(key));
    assertFalse(cs.delegations().containsKey(script));
    // The registered pool carries the stake_pool_deposit of the fixture's parameters.
    assertEquals(500_000_000L, cs.poolDeposits().get(H28_POOL));
    assertEquals(500_000_000L, cs.drepDeposits().get(drep));
    assertEquals(new Cert.DRep.Cred(drep), cs.voteDelegations().get(key));

    // Reward accounts: registered credentials carry their balance, others are absent (not zero).
    RewardAccountView.Accounts a = st.rewardAccounts().lookup(Set.of(key, script, drep));
    assertEquals(7L, a.balanceOf(key));
    assertTrue(a.isRegistered(key));
    assertTrue(a.isRegistered(script));
    assertFalse(a.isRegistered(drep));
    assertEquals(Set.of(key, script, drep), a.queried());

    // DRep views.
    assertTrue(st.drepDelegations().isDRepDelegated(key));
    assertFalse(st.drepDelegations().isDRepDelegated(script));
    assertEquals(Set.of(key), st.drepDelegatorIndex().delegatorsOf(drep));
    assertFalse(st.drepDelegatorIndex().cleared(key));

    // Treasury, whatever the epoch.
    assertEquals(OptionalLong.of(1234), st.treasury().treasuryInEpoch(0));
    assertEquals(OptionalLong.of(1234), st.treasury().treasuryInEpoch(-1));

    // Proposals and the hard-fork root.
    Governance.GovActionId id = new Governance.GovActionId(HexHelper.bytes(H32_TX), 0);
    Governance.ProposalProcedure p = st.govState().tabledProposals().get(id);
    assertInstanceOf(Governance.GovAction.HardForkInitiation.class, p.action());
    assertEquals(
        new Governance.ProtocolVersion(10, 1),
        ((Governance.GovAction.HardForkInitiation) p.action()).protocolVersion());
    assertEquals(100_000_000_000L, p.deposit());
    assertEquals(6L, st.govState().proposalMeta(id).orElseThrow().expiresAfter());
    assertEquals(Optional.of(id), st.hardForkBase().root());
    assertEquals(new Governance.ProtocolVersion(10, 0), st.hardForkBase().enacted());
    assertFalse(st.hardForkBase().boundaryPending());

    // The roots and the guardrails script reach bean as one value: the fixture's hard-fork root,
    // genesis for every root it does not state, and no guardrails script it does not state.
    assertEquals(Optional.of(id), st.enactedGovView().roots().hardFork());
    assertEquals(Optional.empty(), st.enactedGovView().roots().pparamUpdate());
    assertEquals(Optional.empty(), st.enactedGovView().roots().committee());
    assertEquals(Optional.empty(), st.enactedGovView().roots().constitution());
    assertEquals(Optional.empty(), st.enactedGovView().guardrailScriptHash());

    // dreps.valid_until: the DRep's expiry, in the one value the ledger keeps it in.
    assertTrue(st.govState().drepActivity().tracked());
    assertTrue(st.govState().drepActivity().expiredAt(drep, 101));
    assertFalse(st.govState().drepActivity().expiredAt(drep, 100));

    // What bean has no seam for is recorded, never wired.
    assertEquals(List.of(), st.unwired());
  }

  @Test
  void theStatedRootsAndGuardrailsScriptAreWired() {
    String state =
        "{\"proposals_roots\":{\"protocol_parameters\":{\"transaction_id\":\""
            + H32_TX
            + "\",\"proposal_index\":3},\"constitution\":{\"transaction_id\":\""
            + H32_TX
            + "\",\"proposal_index\":4}},\"guardrail_script\":\""
            + H28_DREP
            + "\"}";
    InitialLedgerState st = build(fixtureWith(state, "84a0"));
    Governance.GovActionId pparams = new Governance.GovActionId(HexHelper.bytes(H32_TX), 3);
    Governance.GovActionId constitution = new Governance.GovActionId(HexHelper.bytes(H32_TX), 4);
    assertEquals(Optional.of(pparams), st.enactedGovView().roots().pparamUpdate());
    assertEquals(Optional.of(constitution), st.enactedGovView().roots().constitution());
    assertEquals(Optional.empty(), st.enactedGovView().roots().hardFork());
    assertArrayEquals(
        HexHelper.bytes(H28_DREP), st.enactedGovView().guardrailScriptHash().orElseThrow());
    assertFalse(st.govState().drepActivity().tracked(), "no DRep and no dormant counter stated");
    assertTrue(st.unwired().isEmpty());
  }

  @Test
  void anEmptyStateIsEmptyAndHasNoRoot() {
    InitialLedgerState st = build(fixtureWith("{}", "84a0"));
    assertTrue(st.freshUtxo().isEmpty());
    assertTrue(st.certState().stakeDeposits().isEmpty());
    assertTrue(st.govState().tabledProposals().isEmpty());
    assertTrue(st.hardForkBase().root().isEmpty());
    assertEquals(OptionalLong.of(0), st.treasury().treasuryInEpoch(0));
    assertTrue(st.unwired().isEmpty());
  }

  @Test
  void everyProposalKindHasAStandInAndAnUnknownKindIsAnError() {
    assertInstanceOf(
        Governance.GovAction.ParameterChange.class,
        InitialLedgerState.action("ProtocolParameters"));
    Governance.GovAction.ParameterChange security =
        (Governance.GovAction.ParameterChange)
            InitialLedgerState.action("ProtocolParameters(security-group)");
    assertEquals(3, security.protocolParamUpdate().length);
    assertInstanceOf(
        Governance.GovAction.NoConfidence.class,
        InitialLedgerState.action("ConstitutionalCommittee"));
    assertInstanceOf(
        Governance.GovAction.NewConstitution.class, InitialLedgerState.action("Constitution"));
    assertInstanceOf(
        Governance.GovAction.TreasuryWithdrawals.class,
        InitialLedgerState.action("TreasuryWithdrawals"));
    assertInstanceOf(
        Governance.GovAction.InfoAction.class, InitialLedgerState.action("Information"));
    assertInstanceOf(Governance.GovAction.InfoAction.class, InitialLedgerState.action("Orphan"));
    assertEquals(
        new Governance.ProtocolVersion(11, 2),
        ((Governance.GovAction.HardForkInitiation) InitialLedgerState.action("HardFork(11.2)"))
            .protocolVersion());
    assertThrows(IllegalArgumentException.class, () -> InitialLedgerState.action("Mystery"));
  }

  @Test
  void drepCborCoversTheFourConstructors() {
    Credential c = Credential.keyHash(HexHelper.bytes(H28_DREP));
    assertEquals(
        new Cert.DRep.Cred(c), InitialLedgerState.drep(HexHelper.bytes("8200581c" + H28_DREP)));
    assertEquals(
        new Cert.DRep.Cred(Credential.scriptHash(HexHelper.bytes(H28_DREP))),
        InitialLedgerState.drep(HexHelper.bytes("8201581c" + H28_DREP)));
    assertInstanceOf(
        Cert.DRep.AlwaysAbstain.class, InitialLedgerState.drep(HexHelper.bytes("8102")));
    assertInstanceOf(
        Cert.DRep.AlwaysNoConfidence.class, InitialLedgerState.drep(HexHelper.bytes("8103")));
    assertThrows(
        IllegalArgumentException.class, () -> InitialLedgerState.drep(HexHelper.bytes("8104")));
  }

  // ---- runner routing -------------------------------------------------------------------------

  /** {@code [{0: [], 1: [], 2: 0}, {}, <valid>, null]}: no inputs, so a rule must refuse it. */
  private static String envelope(boolean valid) {
    return "84a3008001800200a0" + (valid ? "f5" : "f4") + "f6";
  }

  @Test
  void anUndecodableEnvelopeIsADecodeFailureOnTheDecodePath() {
    Observed o = FixtureRunner.run(fixtureWith("{}", "84a0"));
    assertEquals(Path.DECODE, o.path());
    assertEquals(Outcome.DECODE_FAILURE, o.outcome());
    assertTrue(o.message().startsWith("malformed transaction: "), o.message());
  }

  @Test
  void theIsValidByteAloneChoosesTheRoute() {
    Observed admission = FixtureRunner.run(fixtureWith("{}", envelope(true)));
    assertEquals(Path.ADMISSION, admission.path(), admission.toString());
    assertEquals(Boolean.TRUE, admission.isValid());

    Observed block = FixtureRunner.run(fixtureWith("{}", envelope(false)));
    assertEquals(Path.BLOCK, block.path(), block.toString());
    assertEquals(Boolean.FALSE, block.isValid());
    // Neither tolerates a transaction with no inputs and no funds; both name a rule, not an error.
    assertEquals(Outcome.REJECTED, admission.outcome(), admission.toString());
    assertEquals(Outcome.REJECTED, block.outcome(), block.toString());
  }

  @Test
  void aRunNeverSharesStateWithTheNext() {
    LedgerFixture fx = fixtureWith(STATE, envelope(true));
    Observed first = FixtureRunner.run(fx);
    Observed second = FixtureRunner.run(fx);
    assertEquals(first.outcome(), second.outcome());
    assertEquals(first.message(), second.message());
    assertEquals(first.structured(), second.structured());
  }

  /** Hex to bytes for the hand-built documents. */
  private static final class HexHelper {
    static byte[] bytes(String hex) {
      return java.util.HexFormat.of().parseHex(hex);
    }
  }
}
