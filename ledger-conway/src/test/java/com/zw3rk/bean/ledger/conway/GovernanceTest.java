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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Increment 1 of the governance/pparam-enactment milestone: decoding a tx body's {@code
 * proposal_procedures} and {@code voting_procedures} into typed records. Vectors are built to the
 * Conway CDDL; anchors are arbitrary (the decoder discards them).
 */
final class GovernanceTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static CborReader reader(byte[] b) {
    return new CborReader(MemorySegment.ofArray(b));
  }

  /** Append an anchor = [url, data_hash] — content irrelevant (decoder skips it). */
  private static void anchor(CborWriter w) {
    w.writeArrayHeader(2).writeBytes(filled(8, 0x01)).writeBytes(filled(32, 0x02));
  }

  @Test
  void decodesParameterChangeProposal() {
    byte[] ppUpdate = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(44).toByteArray();
    byte[] rewardAccount = filled(29, 0xE0);
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(1) // proposal_procedures (plain array form)
            .writeArrayHeader(4) // [deposit, reward_account, gov_action, anchor]
            .writeUInt(1_000_000L)
            .writeBytes(rewardAccount)
            .writeArrayHeader(4) // gov_action [0, prev/nil, ppupdate, guardrail/nil]
            .writeUInt(0)
            .writeNull()
            .writeEncoded(ppUpdate)
            .writeNull();
    anchor(w);

    List<Governance.ProposalProcedure> ps =
        Governance.decodeProposalProcedures(reader(w.toByteArray()));
    assertEquals(1, ps.size());
    Governance.ProposalProcedure p = ps.get(0);
    assertEquals(1_000_000L, p.deposit());
    assertArrayEquals(rewardAccount, p.rewardAccount());
    var pc = assertInstanceOf(Governance.GovAction.ParameterChange.class, p.action());
    assertTrue(pc.prevActionId().isEmpty());
    assertArrayEquals(ppUpdate, pc.protocolParamUpdate());
    assertTrue(pc.guardrailScriptHash().isEmpty());
  }

  @Test
  void decodesHardForkInitiationProposalAndSet258() {
    CborWriter w =
        new CborWriter()
            .writeTag(258) // nonempty_oset tag — exercises the optional-set-tag path
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(2_000_000L)
            .writeBytes(filled(29, 0xE1))
            .writeArrayHeader(3) // gov_action [1, prev/nil, protocol_version]
            .writeUInt(1)
            .writeNull()
            .writeArrayHeader(2)
            .writeUInt(11)
            .writeUInt(0);
    anchor(w);

    List<Governance.ProposalProcedure> ps =
        Governance.decodeProposalProcedures(reader(w.toByteArray()));
    assertEquals(1, ps.size());
    var hf = assertInstanceOf(Governance.GovAction.HardForkInitiation.class, ps.get(0).action());
    assertEquals(11, hf.protocolVersion().major());
    assertEquals(0, hf.protocolVersion().minor());
  }

  @Test
  void skipsUnmodelledArmsAndAdvancesReader() {
    // An UpdateCommittee (tag 4, 5-element) then an InfoAction (tag 6): the decoder must consume
    // all
    // of arm 4's fields to reach arm 6 cleanly.
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            // proposal 1: gov_action [4, prev/nil, set, {cred=>epoch}, unit_interval]
            .writeArrayHeader(4)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0xE2))
            .writeArrayHeader(5)
            .writeUInt(4)
            .writeNull()
            .writeArrayHeader(0) // removed set
            .writeMapHeader(0) // added map
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeUInt(2); // unit_interval [1,2]
    anchor(w);
    // proposal 2: gov_action [6] InfoAction
    w.writeArrayHeader(4)
        .writeUInt(0)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0xE3))
        .writeArrayHeader(1)
        .writeUInt(6);
    anchor(w);

    List<Governance.ProposalProcedure> ps =
        Governance.decodeProposalProcedures(reader(w.toByteArray()));
    assertEquals(2, ps.size());
    assertInstanceOf(Governance.GovAction.UpdateCommittee.class, ps.get(0).action());
    assertInstanceOf(Governance.GovAction.InfoAction.class, ps.get(1).action());
  }

  @Test
  void decodesVotingProcedures() {
    byte[] txId = filled(32, 0xCD);
    byte[] drep = filled(28, 0xAB);
    byte[] votes =
        new CborWriter()
            .writeMapHeader(1) // 1 voter
            .writeArrayHeader(2) // voter = [2 (DRep key), hash]
            .writeUInt(2)
            .writeBytes(drep)
            .writeMapHeader(1) // 1 action voted on
            .writeArrayHeader(2) // gov_action_id = [txid, index]
            .writeBytes(txId)
            .writeUInt(3)
            .writeArrayHeader(2) // voting_procedure = [vote, anchor/nil]
            .writeUInt(1) // Yes
            .writeNull()
            .toByteArray();

    Map<Governance.Voter, Map<Governance.GovActionId, Governance.Vote>> m =
        Governance.decodeVotingProcedures(reader(votes));
    assertEquals(1, m.size());
    Map<Governance.GovActionId, Governance.Vote> inner =
        m.get(new Governance.Voter(Governance.Role.DREP_KEY, drep));
    assertEquals(Governance.Vote.YES, inner.get(new Governance.GovActionId(txId, 3)));
  }

  @Test
  void rejectsInvalidVote() {
    byte[] votes =
        new CborWriter()
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeBytes(filled(28, 0xAB))
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0xCD))
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(3) // invalid vote (only 0..2)
            .writeNull()
            .toByteArray();
    assertThrows(
        IllegalStateException.class, () -> Governance.decodeVotingProcedures(reader(votes)));
  }

  @Test
  void fromTxBodyWithRawCapturesVerbatimProcedures() {
    // The verbatim proposal_procedure CBOR (incl. the anchor the typed model drops) is captured in
    // wire order, parallel to the typed proposals — the byte-exact gasProposalProcedure for a
    // post-snapshot GovActionState (residual 2).
    CborWriter procA =
        new CborWriter()
            .writeArrayHeader(4)
            .writeUInt(1_000_000L)
            .writeBytes(filled(29, 0xE0))
            .writeArrayHeader(1)
            .writeUInt(6); // InfoAction
    procA.writeArrayHeader(2).writeBytes(filled(8, 0x01)).writeBytes(filled(32, 0x02)); // anchor
    byte[] procABytes = procA.toByteArray();

    byte[] body =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs
            .writeUInt(20) // proposal_procedures
            .writeArrayHeader(1)
            .writeEncoded(procABytes)
            .toByteArray();

    Governance.TxGovernanceWithRaw gw = Governance.fromTxBodyWithRaw(body);
    assertEquals(1, gw.gov().proposals().size());
    assertInstanceOf(Governance.GovAction.InfoAction.class, gw.gov().proposals().get(0).action());
    assertEquals(1, gw.rawProcedures().size());
    assertArrayEquals(
        procABytes, gw.rawProcedures().get(0), "proposal_procedure captured byte-for-byte");
  }

  @Test
  void fromTxBodyWithRawEmptyWhenNoProposals() {
    byte[] body =
        new CborWriter().writeMapHeader(1).writeUInt(0).writeArrayHeader(0).toByteArray();
    Governance.TxGovernanceWithRaw gw = Governance.fromTxBodyWithRaw(body);
    assertTrue(gw.rawProcedures().isEmpty());
    assertTrue(gw.gov().proposals().isEmpty());
  }
}
