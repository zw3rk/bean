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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.ActionId;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Role;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Vote;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Voter;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Consumer-side contract for the neutral governance fold and archive boundary. */
final class LedgerProjectionGovernanceBoundaryTest {

  private static final ActionId VOTED_ACTION = new ActionId(filled(32, 0x44), 3);
  private static final Voter VOTER = new Voter(Role.DREP_SCRIPT, filled(28, 0x55));

  @Test
  void exactBodyPopulatesNeutralProposalVotesAndAllThreeAnchorKinds() {
    byte[] body = governanceBody(Vote.YES, true);
    LedgerProjection projection = new LedgerProjection();

    projection.apply(block(100, 9, body, true));

    LedgerProjection.GovernanceState state = projection.governance();
    assertEquals(1, state.tabledCount());
    var proposal = state.tabledProposals().values().iterator().next();
    assertInstanceOf(LedgerGovernanceProjection.NewConstitution.class, proposal.action());
    assertEquals(Vote.YES, state.votesFor(VOTED_ACTION).get(VOTER));
    assertEquals(
        List.of("proposal", "constitution", "vote"),
        projection.governanceAnchors().stream()
            .map(anchor -> anchor.kind().name().toLowerCase(java.util.Locale.ROOT))
            .toList());
  }

  @Test
  void laterVoteReplacesSameVoterAndRollbackRestoresTheEarlierVote() {
    LedgerProjection projection = new LedgerProjection();
    projection.apply(block(100, 9, governanceBody(Vote.YES, true), true));
    projection.apply(block(200, 9, voteOnlyBody(Vote.NO, "https://vote.example/revised"), true));

    assertEquals(Vote.NO, projection.governance().votesFor(VOTED_ACTION).get(VOTER));
    assertEquals(
        "https://vote.example/revised", projection.voteAnchors().values().iterator().next().url());
    assertEquals(1, projection.voteAnchors().size());
    assertEquals(Set.of(voteAnchorKey()), projection.voteAnchors().keySet());
    assertEquals(
        List.of(
            new LedgerProjection.GovernanceAnchor(
                LedgerProjection.GovernanceAnchorKind.VOTE,
                voteAnchorKey(),
                projection.voteAnchors().get(voteAnchorKey()))),
        projection.governanceAnchors().stream()
            .filter(anchor -> anchor.kind() == LedgerProjection.GovernanceAnchorKind.VOTE)
            .toList());

    projection.rollbackTo(Fixtures.point(100, 0x64));
    assertEquals(Vote.YES, projection.governance().votesFor(VOTED_ACTION).get(VOTER));
    assertEquals(
        "https://vote.example/rationale",
        projection.voteAnchors().values().iterator().next().url());
    assertEquals(1, projection.voteAnchors().size());
    assertEquals(Set.of(voteAnchorKey()), projection.voteAnchors().keySet());
    assertEquals(
        List.of(
            new LedgerProjection.GovernanceAnchor(
                LedgerProjection.GovernanceAnchorKind.VOTE,
                voteAnchorKey(),
                projection.voteAnchors().get(voteAnchorKey()))),
        projection.governanceAnchors().stream()
            .filter(anchor -> anchor.kind() == LedgerProjection.GovernanceAnchorKind.VOTE)
            .toList());
  }

  @Test
  void preprojectsEveryGovernanceBodyBeforeMutatingAnyProjectionState() {
    LedgerProjection projection = new LedgerProjection();
    projection.apply(block(50, 9, voteOnlyBody(Vote.ABSTAIN), true));
    LedgerProjection.Snapshot before = projection.snapshot();

    byte[] good = certificateAndGovernanceBody(Vote.YES);
    byte[] bad = proposalWithRewardAccountLength(28);
    IngestBlock batch =
        new IngestBlock(
            Fixtures.point(100, 0x64),
            100,
            List.of(blockTransaction(good, true), decodedEmptyWithBody(bad, true)),
            9,
            0);

    assertThrows(IllegalArgumentException.class, () -> projection.apply(batch));
    assertEquals(before.tip(), projection.snapshot().tip());
    assertEquals(before.governance(), projection.snapshot().governance());
    assertEquals(before.proposalAnchors(), projection.snapshot().proposalAnchors());
    assertEquals(before.constitutionAnchors(), projection.snapshot().constitutionAnchors());
    assertEquals(before.voteAnchors(), projection.snapshot().voteAnchors());
    assertEquals(before.dreps(), projection.snapshot().dreps());
    assertEquals(before.drepAnchors(), projection.snapshot().drepAnchors());
  }

  @Test
  void malformedPhaseTwoInvalidGovernanceAlsoRejectsBeforeMutation() {
    LedgerProjection projection = new LedgerProjection();
    projection.apply(block(50, 9, governanceBody(Vote.ABSTAIN, false), true));
    LedgerProjection.Snapshot before = projection.snapshot();

    assertThrows(
        IllegalArgumentException.class,
        () -> projection.apply(block(100, 9, proposalWithRewardAccountLength(28), false)));

    assertEquals(before.tip(), projection.snapshot().tip());
    assertEquals(before.governance(), projection.snapshot().governance());
  }

  @Test
  void exactBodyIsAuthoritativeWhenDecodedTransactionGovernanceDisagrees() {
    byte[] body = governanceBody(Vote.YES, true);
    Transaction conflictingDecoded =
        Fixtures.txGov(
            0x7A,
            new Governance.TxGovernance(
                List.of(
                    new Governance.ProposalProcedure(
                        9,
                        filled(29, 0x09),
                        new Governance.GovAction.InfoAction(),
                        Optional.empty())),
                Map.of()));
    IngestBlock block =
        new IngestBlock(
            Fixtures.point(100, 0x64),
            100,
            List.of(decodedWithBody(conflictingDecoded, body, true)),
            9,
            0);

    LedgerProjection projection = new LedgerProjection();
    projection.apply(block);

    assertEquals(1, projection.tabledProposalCount());
    assertEquals(
        new ActionId(com.zw3rk.bean.crypto.Blake2b.hash256(body), 0),
        projection.governance().tabledProposals().keySet().iterator().next());
    assertInstanceOf(
        LedgerGovernanceProjection.NewConstitution.class,
        projection.governance().tabledProposals().values().iterator().next().action());
    assertEquals(Vote.YES, projection.governance().votesFor(VOTED_ACTION).get(VOTER));
  }

  @Test
  void phaseTwoInvalidTransactionContributesNoGovernanceOrAnchors() {
    LedgerProjection projection = new LedgerProjection();
    projection.apply(block(100, 9, governanceBody(Vote.YES, true), false));

    assertEquals(0, projection.tabledProposalCount());
    assertTrue(projection.governance().votes().isEmpty());
    assertTrue(projection.governanceAnchors().isEmpty());
  }

  @Test
  void eraSelectionSkipsByronRejectsPreConwayGovernanceAndTreatsUnknownAsConway() {
    byte[] body = governanceBody(Vote.YES, false);

    LedgerProjection byron = new LedgerProjection();
    byron.apply(block(100, 0, body, true));
    assertEquals(0, byron.tabledProposalCount());

    LedgerProjection historical = new LedgerProjection();
    assertThrows(IllegalArgumentException.class, () -> historical.apply(block(100, 8, body, true)));

    LedgerProjection unknown = new LedgerProjection();
    unknown.apply(block(100, IngestBlock.UNKNOWN_PROTO, body, true));
    assertEquals(1, unknown.tabledProposalCount());
  }

  @Test
  void snapshotAndGovernanceSurfaceDoNotExposeNodeInternalGovernanceTypes() {
    Set<Class<?>> visited = new HashSet<>();
    assertNoRawGovernanceTypes(LedgerProjection.class, visited);
    assertNoRawGovernanceTypes(LedgerProjection.Snapshot.class, visited);
    assertNoRawGovernanceTypes(LedgerProjection.GovernanceState.class, visited);
  }

  @Test
  void governanceStateRejectsProposalStoredUnderTheWrongActionId() {
    ActionId key = new ActionId(filled(32, 0x01), 0);
    ActionId embedded = new ActionId(filled(32, 0x02), 0);
    LedgerGovernanceProjection.Proposal proposal =
        new LedgerGovernanceProjection.Proposal(
            embedded,
            1,
            filled(29, 0x03),
            new LedgerGovernanceProjection.InfoAction(),
            Optional.empty());

    assertThrows(
        IllegalArgumentException.class,
        () -> new LedgerProjection.GovernanceState(Map.of(key, proposal), Map.of()));
  }

  private static void assertNoRawGovernanceTypes(Class<?> type, Set<Class<?>> visited) {
    if (!visited.add(type)) {
      return;
    }
    assertAllowed(type.getName());
    RecordComponent[] components = type.getRecordComponents();
    if (components != null) {
      for (RecordComponent component : components) {
        assertAllowed(component.getGenericType().getTypeName());
        recurse(component.getType(), visited);
      }
    }
    for (Constructor<?> constructor : type.getDeclaredConstructors()) {
      for (Type parameter : constructor.getGenericParameterTypes()) {
        assertAllowed(parameter.getTypeName());
      }
    }
    for (Method method : type.getDeclaredMethods()) {
      assertAllowed(method.getGenericReturnType().getTypeName());
      for (Type parameter : method.getGenericParameterTypes()) {
        assertAllowed(parameter.getTypeName());
      }
    }
  }

  private static void recurse(Class<?> type, Set<Class<?>> visited) {
    if (type.isRecord() && type.getName().startsWith("com.zw3rk.bean.index.")) {
      assertNoRawGovernanceTypes(type, visited);
    }
  }

  private static void assertAllowed(String typeName) {
    assertTrue(
        !typeName.contains("com.zw3rk.bean.ledger.conway.GovState")
            && !typeName.contains("com.zw3rk.bean.ledger.conway.Governance")
            && !typeName.contains("com.zw3rk.bean.ledger.conway.Cert$Anchor"),
        () -> "raw governance type escaped through " + typeName);
  }

  private static IngestBlock block(long slot, int protocolMajor, byte[] body, boolean valid) {
    return new IngestBlock(
        Fixtures.point(slot, (int) slot),
        slot,
        List.of(blockTransaction(body, valid)),
        protocolMajor,
        0);
  }

  private static BlockTransaction blockTransaction(byte[] body, boolean valid) {
    return new BlockTransaction(
        ConwayTx.decodeBody(body), body, new WitnessSet(List.of()), new byte[0], null, valid);
  }

  private static BlockTransaction decodedEmptyWithBody(byte[] body, boolean valid) {
    return decodedWithBody(Fixtures.txGov(0x7A, Governance.TxGovernance.EMPTY), body, valid);
  }

  private static BlockTransaction decodedWithBody(Transaction decoded, byte[] body, boolean valid) {
    return new BlockTransaction(decoded, body, new WitnessSet(List.of()), new byte[0], null, valid);
  }

  private static byte[] governanceBody(Vote vote, boolean includeAnchors) {
    CborWriter writer = new CborWriter().writeMapHeader(2).writeUInt(19);
    votes(writer, vote, includeAnchors);
    writer
        .writeUInt(20)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(1_000_000)
        .writeBytes(filled(29, 0x70))
        .writeArrayHeader(3)
        .writeUInt(5)
        .writeNull()
        .writeArrayHeader(2);
    anchor(writer, "https://constitution.example/doc", 0x22);
    writer.writeNull();
    if (includeAnchors) {
      anchor(writer, "https://proposal.example/rationale", 0x23);
    } else {
      writer.writeNull();
    }
    return writer.toByteArray();
  }

  private static byte[] voteOnlyBody(Vote vote) {
    CborWriter writer = new CborWriter().writeMapHeader(1).writeUInt(19);
    votes(writer, vote, false);
    return writer.toByteArray();
  }

  private static byte[] certificateAndGovernanceBody(Vote vote) {
    CborWriter writer =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(4)
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(16)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(filled(28, 0x5A))
            .writeUInt(500);
    anchor(writer, "https://drep.example/meta", 0x5B);
    writer.writeUInt(19);
    votes(writer, vote, true);
    writer
        .writeUInt(20)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(1_000_000)
        .writeBytes(filled(29, 0x70))
        .writeArrayHeader(1)
        .writeUInt(6)
        .writeNull();
    return writer.toByteArray();
  }

  private static byte[] voteOnlyBody(Vote vote, String anchorUrl) {
    CborWriter writer = new CborWriter().writeMapHeader(1).writeUInt(19).writeMapHeader(1);
    voter(writer, VOTER);
    writer.writeMapHeader(1);
    actionId(writer, VOTED_ACTION);
    writer.writeArrayHeader(2).writeUInt(vote.ordinal());
    anchor(writer, anchorUrl, 0x66);
    return writer.toByteArray();
  }

  private static byte[] proposalWithRewardAccountLength(int length) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(20)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(1)
        .writeBytes(filled(length, 0x71))
        .writeArrayHeader(1)
        .writeUInt(6)
        .writeNull()
        .toByteArray();
  }

  private static void votes(CborWriter writer, Vote vote, boolean includeAnchor) {
    writer.writeMapHeader(1);
    voter(writer, VOTER);
    writer.writeMapHeader(1);
    actionId(writer, VOTED_ACTION);
    writer.writeArrayHeader(2).writeUInt(vote.ordinal());
    if (includeAnchor) {
      anchor(writer, "https://vote.example/rationale", 0x24);
    } else {
      writer.writeNull();
    }
  }

  private static void actionId(CborWriter writer, ActionId id) {
    writer.writeArrayHeader(2).writeBytes(id.txId()).writeUInt(id.index());
  }

  private static void voter(CborWriter writer, Voter voter) {
    writer.writeArrayHeader(2).writeUInt(voter.role().ordinal()).writeBytes(voter.hash());
  }

  private static String voteAnchorKey() {
    return java.util.HexFormat.of().formatHex(VOTER.hash())
        + "@"
        + java.util.HexFormat.of().formatHex(VOTED_ACTION.txId())
        + "#"
        + VOTED_ACTION.index();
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
