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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.parentBody;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.set;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.signed;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.utxo;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.Field;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * NDC-B1 on the Dijkstra admission path (magic-164): an armed {@link DijkstraLedgerValidator} that
 * requires certificate state does not refuse a committee certificate or a committee vote while the
 * committee is UNKNOWN (upstream accepts an elected member's hot-key rotation and vote; Dijkstra
 * reuses the Conway GOVCERT and GOV transitions, {@code d93c6546}), and judges both once the
 * committee is known.
 */
final class Regression_ndc4_unknown_committee_dijkstra_admission {

  // The transaction is witnessed by the one key HierarchyWire signs with, and a committee
  // certificate or vote needs its cold / hot key witness: both credentials are that key's hash.
  private static final byte[] COLD = HierarchyWire.keyHash();
  private static final byte[] HOT = HierarchyWire.keyHash();

  private static byte[] credential(byte[] hash) {
    return new CborWriter().writeArrayHeader(2).writeUInt(0).writeBytes(hash).toByteArray();
  }

  /** {@code auth_committee_hot_cert = [14, cold, hot]}. */
  private static byte[] authHot() {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(14)
        .writeEncoded(credential(COLD))
        .writeEncoded(credential(HOT))
        .toByteArray();
  }

  /** {@code voting_procedures}: the committee hot key HOT votes yes on one action. */
  private static byte[] committeeVote() {
    return new CborWriter()
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeUInt(0) // constitutional committee hot key hash
        .writeBytes(HOT)
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeBytes(HierarchyWire.filled(32, 0x70))
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(1) // yes
        .writeNull()
        .toByteArray();
  }

  private static DijkstraTx.DecodedTransaction cert() throws Exception {
    return DijkstraTx.decodeTransaction(
        signed(parentBody(new Field(4, set(authHot())))), LeiosPrototype.W42);
  }

  private static DijkstraTx.DecodedTransaction vote() throws Exception {
    return DijkstraTx.decodeTransaction(
        signed(parentBody(new Field(19, committeeVote()))), LeiosPrototype.W42);
  }

  /**
   * The state tabling the action {@link #committeeVote} votes on, as an InfoAction (a committee may
   * vote on it). An admission validator without any governance state refuses every vote it cannot
   * resolve (G2), so the committee rule is judged with the action known.
   */
  private static GovState votedActionTabled() {
    return GovState.EMPTY.applyTx(
        HierarchyWire.filled(32, 0x70),
        new Governance.TxGovernance(
            List.of(
                new Governance.ProposalProcedure(
                    0, HierarchyWire.filled(29, 0xE0), new Governance.GovAction.InfoAction())),
            Map.of()));
  }

  private static DijkstraLedgerValidator armed(ConstitutionalCommitteeState committee) {
    DijkstraLedgerValidator v = HierarchyWire.validator(utxo());
    v.setGovState(votedActionTabled());
    v.setCertState(CertState.EMPTY.withCommittee(committee));
    v.requireCertState();
    v.enforceRegistrationRules();
    return v;
  }

  /** (+) An UNKNOWN committee: the certificate and the vote are not refused for want of a view. */
  @Test
  void anUnknownCommitteeIsInert() throws Exception {
    DijkstraTx.DecodedTransaction cert = cert();
    DijkstraTx.DecodedTransaction vote = vote();
    DijkstraLedgerValidator v = armed(ConstitutionalCommitteeState.UNKNOWN);
    assertDoesNotThrow(() -> v.validate(cert, -1L, true));
    assertDoesNotThrow(() -> v.validate(vote, -1L, true));
  }

  /** (-) A KNOWN committee judges both: a resigned member's re-authorisation is refused. */
  @Test
  void aKnownCommitteeRefusesAResignedMembersReauthorisation() throws Exception {
    DijkstraTx.DecodedTransaction cert = cert();
    Credential cold = Credential.keyHash(COLD);
    DijkstraLedgerValidator v =
        armed(ConstitutionalCommitteeState.of(Map.of(cold, Optional.empty()), Map.of(cold, 500L)));
    ValidationException refused =
        assertThrows(ValidationException.class, () -> v.validate(cert, -1L, true));
    assertInstanceOf(
        ConwayApplyTxErr.CommitteeHasPreviouslyResigned.class,
        refused.structuredError().orElse(null),
        refused.getMessage());
  }

  /** (-) ...and a vote by a hot credential nobody authorised is refused by the known committee. */
  @Test
  void aKnownCommitteeRefusesAnUnauthorisedVoter() throws Exception {
    DijkstraTx.DecodedTransaction vote = vote();
    DijkstraLedgerValidator v =
        armed(
            ConstitutionalCommitteeState.of(
                Map.of(), Map.of(Credential.keyHash(HierarchyWire.filled(28, 0xC0)), 500L)));
    ValidationException refused =
        assertThrows(ValidationException.class, () -> v.validate(vote, -1L, true));
    ConwayApplyTxErr error = refused.structuredError().orElse(null);
    assertTrue(
        error instanceof ConwayApplyTxErr.UnelectedCommitteeVoters
            || error instanceof ConwayApplyTxErr.VotersDoNotExist,
        "a structured committee refusal: " + refused.getMessage());
  }
}
