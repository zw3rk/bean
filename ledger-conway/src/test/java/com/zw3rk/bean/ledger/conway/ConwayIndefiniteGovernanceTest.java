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

import static com.zw3rk.bean.ledger.conway.IndefHex.h28;
import static com.zw3rk.bean.ledger.conway.IndefHex.h32;
import static com.zw3rk.bean.ledger.conway.IndefHex.hex;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * CBD T2-B, governance: {@code proposal_procedure}, {@code gov_action}, {@code protocol_version},
 * {@code constitution}, {@code voter} and {@code voting_procedure} as indefinite-length arrays.
 *
 * <p>cardano-ledger: {@code decodeRecordNamed "ProposalProcedure" (const 4)} ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:559-571}), {@code
 * decodeRecordSum "GovAction"} / {@code Summands} ({@code :927-976}), {@code decodeRecordSum
 * "Voter"} ({@code :384-392}), {@code VotingProcedure} ({@code :487-497}), {@code Constitution}
 * ({@code :1036-1046}), and {@code ProtVer} as a {@code CBORGroup} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:244-264}), all at {@code a8202cd7f3},
 * all read by the typed readers in either spelling. Below decoder version 12 the proposal
 * procedure, the voting procedure and the constitution are RecD upstream (only the definite and the
 * header-first form are valid), which the transaction-part walk enforces. Mirrors dataset samples
 * {@code conway:gov_action/valid}, {@code conway:proposal_procedure/valid}, {@code
 * conway:voting_procedure/valid} (hand-built bytes).
 */
class ConwayIndefiniteGovernanceTest {

  private static final String REWARD = "581d e0" + "66".repeat(28);
  private static final String ANCHOR = "82 61 75 " + h32("44");
  private static final String GUARD = h28("99");

  private static String proposal(String govAction) {
    return "84 1a000f4240 " + REWARD + " " + govAction + " " + ANCHOR;
  }

  /** {@code {0: [], 1: [], 2: 0, 20: [proposal]}}. */
  private static Transaction decodeProposal(String proposalCbor) {
    return ConwayTx.decodeBody(hex(IndefHex.body(1, "80", "80", "14 81 " + proposalCbor)));
  }

  private static Governance.GovAction action(String govAction) {
    Transaction tx = decodeProposal(proposal(govAction));
    assertEquals(1, tx.governanceProposals().size());
    return tx.governanceProposals().get(0).action();
  }

  @Test
  void indefiniteGovActionsOfEveryShapeAreDecoded() {
    assertInstanceOf(Governance.GovAction.InfoAction.class, action("9f 06 ff"));
    assertInstanceOf(Governance.GovAction.NoConfidence.class, action("9f 03 f6 ff"));
    assertInstanceOf(Governance.GovAction.ParameterChange.class, action("9f 00 f6 a0 f6 ff"));
    Governance.GovAction hf = action("9f 01 f6 9f 0a 00 ff ff");
    assertEquals(
        10,
        assertInstanceOf(Governance.GovAction.HardForkInitiation.class, hf)
            .protocolVersion()
            .major());
    assertInstanceOf(Governance.GovAction.TreasuryWithdrawals.class, action("9f 02 a0 f6 ff"));
    assertInstanceOf(
        Governance.GovAction.NewConstitution.class,
        action("9f 05 f6 9f 82 61 75 " + h32("44") + " f6 ff ff"));
  }

  @Test
  void definiteTwinsStillDecode() {
    assertInstanceOf(Governance.GovAction.InfoAction.class, action("81 06"));
    assertInstanceOf(Governance.GovAction.HardForkInitiation.class, action("83 01 f6 82 0a 00"));
  }

  @Test
  void indefiniteProposalProcedureItselfIsDecoded() {
    Transaction tx = decodeProposal("9f 1a000f4240 " + REWARD + " 81 06 " + ANCHOR + " ff");
    assertEquals(1, tx.governanceProposals().size());
  }

  @Test
  void guardrailScriptOfAnIndefiniteGovActionIsStillANeededScript() {
    Transaction tx = decodeProposal(proposal("9f 00 f6 a0 " + GUARD + " ff"));
    assertTrue(
        tx.requiredScriptWitnesses().stream()
            .anyMatch(h -> java.util.Arrays.equals(h, hex(GUARD.substring(4)))));
    Transaction tw = decodeProposal(proposal("9f 02 a0 " + GUARD + " ff"));
    assertTrue(
        tw.requiredScriptWitnesses().stream()
            .anyMatch(h -> java.util.Arrays.equals(h, hex(GUARD.substring(4)))));
  }

  @Test
  void indefiniteGovActionWithAnExcessTermOrNoBreakIsRefused() {
    assertThrows(RuntimeException.class, () -> action("9f 06 00 ff"));
    assertThrows(RuntimeException.class, () -> action("9f 06"));
    assertThrows(RuntimeException.class, () -> action("9f 01 f6 9f 0a 00 00 ff ff"));
  }

  @Test
  void standaloneProposalProcedureReaderTakesBothSpellings() {
    for (String p :
        List.of(proposal("81 06"), "9f 1a000f4240 " + REWARD + " 9f 06 ff " + ANCHOR + " ff")) {
      Governance.ProposalProcedure pp =
          Governance.decodeProposalProcedure(new CborReader(MemorySegment.ofArray(hex(p))));
      assertEquals(1_000_000L, pp.deposit());
    }
  }

  // ---- votes ----

  private static final String ID = "82 " + h32("aa") + " 00"; // gov_action_id

  private static Transaction decodeVotes(String voter, String votingProcedure) {
    return ConwayTx.decodeBody(
        hex(IndefHex.body(1, "80", "80", "13 a1 " + voter + " a1 " + ID + " " + votingProcedure)));
  }

  @Test
  void indefiniteVoterAndVotingProcedureAreDecodedAndScriptVoterIsNeeded() {
    Transaction tx = decodeVotes("9f 01 " + h28("11") + " ff", "9f 01 f6 ff");
    assertEquals(1, tx.governance().votes().size());
    assertEquals(1, tx.requiredScriptWitnesses().size());
    assertArrayEquals(hex(h28("11").substring(4)), tx.requiredScriptWitnesses().get(0));
  }

  @Test
  void definiteVoterAndVotingProcedureTwinsStillDecode() {
    Transaction tx = decodeVotes("82 01 " + h28("11"), "82 01 f6");
    assertEquals(1, tx.governance().votes().size());
    assertEquals(1, tx.requiredScriptWitnesses().size());
  }

  @Test
  void indefiniteVotingProcedureWithAnExcessTermIsRefused() {
    assertThrows(RuntimeException.class, () -> decodeVotes("82 01 " + h28("11"), "9f 01 f6 00 ff"));
  }
}
