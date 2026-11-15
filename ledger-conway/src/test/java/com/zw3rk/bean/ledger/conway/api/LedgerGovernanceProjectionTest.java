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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import java.math.BigInteger;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** Contract tests for the owner-neutral transaction-governance projection. */
final class LedgerGovernanceProjectionTest {

  @Test
  void projectsEveryGovernanceActionAndVoteWithoutLosingPayloadsOrOrder() {
    byte[] body = governanceBody();

    LedgerGovernanceProjection.TransactionGovernance projected =
        LedgerGovernanceProjection.fromBody(body, true);

    assertArrayEquals(Blake2b.hash256(body), projected.txId(), "id hashes the exact body bytes");
    assertEquals(7, projected.proposals().size());

    LedgerGovernanceProjection.Proposal parameterProposal = projected.proposals().get(0);
    assertEquals(
        new LedgerGovernanceProjection.ActionId(projected.txId(), 0), parameterProposal.id());
    assertEquals(100, parameterProposal.deposit());
    assertArrayEquals(filled(29, 0x70), parameterProposal.rewardAccount());
    var parameter =
        assertInstanceOf(
            LedgerGovernanceProjection.ParameterChange.class, parameterProposal.action());
    assertEquals(
        new LedgerGovernanceProjection.ActionId(filled(32, 0x10), 3),
        parameter.previousActionId().orElseThrow());
    assertArrayEquals(
        new CborWriter().writeMapHeader(1).writeUInt(7).writeUInt(9).toByteArray(),
        parameter.protocolParameterUpdate());
    assertArrayEquals(filled(28, 0x11), parameter.guardrailScriptHash().orElseThrow());

    var hardFork =
        assertInstanceOf(
            LedgerGovernanceProjection.HardForkInitiation.class,
            projected.proposals().get(1).action());
    assertTrue(hardFork.previousActionId().isEmpty());
    assertEquals(new LedgerGovernanceProjection.ProtocolVersion(10, 2), hardFork.protocolVersion());

    var treasury =
        assertInstanceOf(
            LedgerGovernanceProjection.TreasuryWithdrawals.class,
            projected.proposals().get(2).action());
    assertEquals(
        java.util.List.of(
            new LedgerGovernanceProjection.Withdrawal(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x21), 4),
            new LedgerGovernanceProjection.Withdrawal(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x22), 6)),
        treasury.withdrawals());
    assertArrayEquals(filled(28, 0x23), treasury.guardrailScriptHash().orElseThrow());

    var noConfidence =
        assertInstanceOf(
            LedgerGovernanceProjection.NoConfidence.class, projected.proposals().get(3).action());
    assertEquals(
        new LedgerGovernanceProjection.ActionId(filled(32, 0x30), 4),
        noConfidence.previousActionId().orElseThrow());

    var committee =
        assertInstanceOf(
            LedgerGovernanceProjection.UpdateCommittee.class,
            projected.proposals().get(4).action());
    assertEquals(
        java.util.List.of(
            new LedgerStateEventProjection.Credential(false, filled(28, 0x41)),
            new LedgerStateEventProjection.Credential(true, filled(28, 0x42))),
        committee.removed());
    assertEquals(
        java.util.List.of(
            new LedgerGovernanceProjection.CommitteeMember(
                new LedgerStateEventProjection.Credential(true, filled(28, 0x43)), 900)),
        committee.added());
    assertEquals(
        new LedgerGovernanceProjection.Rational(BigInteger.valueOf(2), BigInteger.valueOf(3)),
        committee.quorum());

    var constitution =
        assertInstanceOf(
            LedgerGovernanceProjection.NewConstitution.class,
            projected.proposals().get(5).action());
    assertArrayEquals(filled(28, 0x51), constitution.guardrailScriptHash().orElseThrow());
    assertEquals(
        new LedgerStateEventProjection.Anchor("https://constitution", filled(32, 0x52)),
        constitution.anchor().orElseThrow());

    assertInstanceOf(
        LedgerGovernanceProjection.InfoAction.class, projected.proposals().get(6).action());

    assertEquals(3, projected.votes().size());
    assertEquals(
        new LedgerGovernanceProjection.VoteRecord(
            new LedgerGovernanceProjection.Voter(
                LedgerGovernanceProjection.Role.DREP_SCRIPT, filled(28, 0x61)),
            new LedgerGovernanceProjection.ActionId(filled(32, 0x62), 1),
            LedgerGovernanceProjection.Vote.YES,
            java.util.Optional.of(
                new LedgerStateEventProjection.Anchor("https://vote-1", filled(32, 0x63)))),
        projected.votes().get(0));
    assertEquals(LedgerGovernanceProjection.Vote.NO, projected.votes().get(1).vote());
    assertEquals(LedgerGovernanceProjection.Role.POOL_KEY, projected.votes().get(2).voter().role());
    assertEquals(LedgerGovernanceProjection.Vote.ABSTAIN, projected.votes().get(2).vote());
  }

  @Test
  void exposesOneCrossDomainAnchorSequenceInExistingArchiveTraversalOrder() {
    LedgerGovernanceProjection.TransactionGovernance projected =
        LedgerGovernanceProjection.fromBody(governanceBody(), true);

    assertEquals(5, projected.anchorEvents().size());
    var proposal0 =
        assertInstanceOf(
            LedgerGovernanceProjection.ProposalAnchor.class, projected.anchorEvents().get(0));
    assertEquals(0, proposal0.actionId().index());
    assertEquals("https://proposal-0", proposal0.anchor().url());

    var proposal5 =
        assertInstanceOf(
            LedgerGovernanceProjection.ProposalAnchor.class, projected.anchorEvents().get(1));
    assertEquals(5, proposal5.actionId().index());
    assertEquals("https://proposal-5", proposal5.anchor().url());

    var constitution =
        assertInstanceOf(
            LedgerGovernanceProjection.ConstitutionAnchor.class, projected.anchorEvents().get(2));
    assertEquals(5, constitution.actionId().index());
    assertEquals("https://constitution", constitution.anchor().url());

    var vote1 =
        assertInstanceOf(
            LedgerGovernanceProjection.VoteAnchor.class, projected.anchorEvents().get(3));
    assertEquals(LedgerGovernanceProjection.Role.DREP_SCRIPT, vote1.voter().role());
    assertEquals("https://vote-1", vote1.anchor().url());

    var vote2 =
        assertInstanceOf(
            LedgerGovernanceProjection.VoteAnchor.class, projected.anchorEvents().get(4));
    assertEquals(LedgerGovernanceProjection.Role.POOL_KEY, vote2.voter().role());
    assertEquals("https://vote-2", vote2.anchor().url());
  }

  @Test
  void mapsEveryVoterRoleAndVoteValueInWireOrder() {
    CborWriter body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0) // inputs
            .writeArrayHeader(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2) // fee
            .writeUInt(0)
            .writeUInt(19)
            .writeMapHeader(5);
    for (int role = 0; role < 5; role++) {
      voter(body, role, 0x40 + role);
      body.writeMapHeader(1);
      actionId(body, 0x50 + role, role);
      body.writeArrayHeader(2).writeUInt(role % 3).writeNull();
    }

    LedgerGovernanceProjection.TransactionGovernance projected =
        LedgerGovernanceProjection.fromBody(body.toByteArray(), true);
    assertEquals(
        java.util.List.of(LedgerGovernanceProjection.Role.values()),
        projected.votes().stream().map(vote -> vote.voter().role()).toList());
    assertEquals(
        java.util.List.of(
            LedgerGovernanceProjection.Vote.NO,
            LedgerGovernanceProjection.Vote.YES,
            LedgerGovernanceProjection.Vote.ABSTAIN,
            LedgerGovernanceProjection.Vote.NO,
            LedgerGovernanceProjection.Vote.YES),
        projected.votes().stream().map(LedgerGovernanceProjection.VoteRecord::vote).toList());
  }

  private static byte[] governanceBody() {
    CborWriter body =
        new CborWriter()
            .writeMapHeader(5)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(170_000)
            .writeUInt(19);
    votes(body);
    body.writeUInt(20).writeArrayHeader(7);
    parameterChange(body);
    hardFork(body);
    treasury(body);
    noConfidence(body);
    updateCommittee(body);
    newConstitution(body);
    info(body);
    return body.toByteArray();
  }

  private static void parameterChange(CborWriter writer) {
    proposalStart(writer, 100, 0x70).writeArrayHeader(4).writeUInt(0);
    actionId(writer, 0x10, 3);
    writer.writeMapHeader(1).writeUInt(7).writeUInt(9).writeBytes(filled(28, 0x11));
    anchor(writer, "https://proposal-0", 0x12);
  }

  private static void hardFork(CborWriter writer) {
    proposalStart(writer, 101, 0x71)
        .writeArrayHeader(3)
        .writeUInt(1)
        .writeNull()
        .writeArrayHeader(2)
        .writeUInt(10)
        .writeUInt(2)
        .writeNull();
  }

  private static void treasury(CborWriter writer) {
    proposalStart(writer, 102, 0x72)
        .writeArrayHeader(3)
        .writeUInt(2)
        .writeMapHeader(2)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x21))
        .writeUInt(4)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x22))
        .writeUInt(6)
        .writeBytes(filled(28, 0x23))
        .writeNull();
  }

  private static void noConfidence(CborWriter writer) {
    proposalStart(writer, 103, 0x73).writeArrayHeader(2).writeUInt(3);
    actionId(writer, 0x30, 4);
    writer.writeNull();
  }

  private static void updateCommittee(CborWriter writer) {
    proposalStart(writer, 104, 0x74)
        .writeArrayHeader(5)
        .writeUInt(4)
        .writeNull()
        .writeArrayHeader(2);
    credential(writer, false, 0x41);
    credential(writer, true, 0x42);
    writer.writeMapHeader(1);
    credential(writer, true, 0x43);
    writer.writeUInt(900).writeTag(30).writeArrayHeader(2).writeUInt(2).writeUInt(3).writeNull();
  }

  private static void newConstitution(CborWriter writer) {
    proposalStart(writer, 105, 0x75)
        .writeArrayHeader(3)
        .writeUInt(5)
        .writeNull()
        .writeArrayHeader(2);
    anchor(writer, "https://constitution", 0x52);
    writer.writeBytes(filled(28, 0x51));
    anchor(writer, "https://proposal-5", 0x53);
  }

  private static void info(CborWriter writer) {
    proposalStart(writer, 106, 0x76).writeArrayHeader(1).writeUInt(6).writeNull();
  }

  private static void votes(CborWriter writer) {
    writer.writeMapHeader(2);
    voter(writer, 3, 0x61);
    writer.writeMapHeader(2);
    actionId(writer, 0x62, 1);
    writer.writeArrayHeader(2).writeUInt(1);
    anchor(writer, "https://vote-1", 0x63);
    actionId(writer, 0x64, 2);
    writer.writeArrayHeader(2).writeUInt(0).writeNull();
    voter(writer, 4, 0x65);
    writer.writeMapHeader(1);
    actionId(writer, 0x66, 3);
    writer.writeArrayHeader(2).writeUInt(2);
    anchor(writer, "https://vote-2", 0x67);
  }

  private static CborWriter proposalStart(CborWriter writer, long deposit, int rewardByte) {
    return writer.writeArrayHeader(4).writeUInt(deposit).writeBytes(filled(29, rewardByte));
  }

  private static void actionId(CborWriter writer, int txByte, int index) {
    writer.writeArrayHeader(2).writeBytes(filled(32, txByte)).writeUInt(index);
  }

  private static void voter(CborWriter writer, int role, int hashByte) {
    writer.writeArrayHeader(2).writeUInt(role).writeBytes(filled(28, hashByte));
  }

  private static void credential(CborWriter writer, boolean script, int hashByte) {
    writer.writeArrayHeader(2).writeUInt(script ? 1 : 0).writeBytes(filled(28, hashByte));
  }

  private static void anchor(CborWriter writer, String url, int hashByte) {
    writer.writeArrayHeader(2).writeText(url).writeBytes(filled(32, hashByte));
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
