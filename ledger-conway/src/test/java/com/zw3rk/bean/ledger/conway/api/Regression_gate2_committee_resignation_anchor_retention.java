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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepActivity;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingGovernanceState.Boundary;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.CommitteeMemberView;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.CommitteeColdResigned;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.CommitteeHotAuthorized;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Events;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * DEBUG-EPOCHSTATE gate 2: cold-key resignation anchors are retained — from the live fold, the
 * snapshot seed, and the checkpoint — instead of being dropped.
 *
 * <p>Before, {@code ConstitutionalCommitteeState.resign()} kept only the resignation bit and the
 * snapshot loader kept only the deposit and expiry, so the {@code anchor} of a {@code
 * CommitteeMemberResigned} overlay entry ({@code Conway/Rules/GovCert.hs:276}) was lost: the live
 * fold had nowhere to put it, the seed never decoded it, and the checkpoint never carried it. Now
 * the fold stores the verbatim anchor item bytes by cold credential (absent key = {@code SNothing}),
 * the seed decodes them from the same {@code VState} as the authorizations, and the checkpoint
 * carries them as an 18th element only while one is held (an empty map keeps the exact 15-element
 * {@code FORMAT_VERSION = 4} array).
 */
final class Regression_gate2_committee_resignation_anchor_retention {

  private static final byte[] POOL = bytes(28, 0x61);
  private static final byte[] VRF = bytes(32, 0x62);
  private static final Credential STAKER = Credential.keyHash(bytes(28, 0x71));
  private static final Credential DREP = Credential.keyHash(bytes(28, 0x72));
  private static final Credential COLD = Credential.keyHash(bytes(28, 0x73));
  private static final Credential HOT = Credential.keyHash(bytes(28, 0x74));
  private static final Credential COLD_2 = Credential.keyHash(bytes(28, 0x75));
  private static final Credential HOT_2 = Credential.keyHash(bytes(28, 0x76));
  private static final Credential COLD_3 = Credential.keyHash(bytes(28, 0x77));
  private static final byte[] ANCHOR =
      new CborWriter().writeArrayHeader(2).writeText("https://a.b").writeBytes(bytes(32, 0xaa))
          .toByteArray();
  private static final byte[] ANCHOR_2 =
      new CborWriter().writeArrayHeader(2).writeText("https://c.d").writeBytes(bytes(32, 0xbb))
          .toByteArray();

  /**
   * (+) {@code Cert.Anchor#toCbor} is the canonical {@code [url, hash]} 2-list (cardano-ledger
   * a8202cd7f3, {@code BaseTypes.hs:1013-1018}). Passes before and after the fix; pins the bytes
   * the projection stores.
   */
  @Test
  void anchorToCborIsTheCanonicalTwoList() {
    byte[] encoded = new Cert.Anchor("https://a.b", bytes(32, 0xaa)).toCbor();
    assertArrayEquals(ANCHOR, encoded);
    assertEquals(
        "82"
            + "6b"
            + HexFormat.of().formatHex("https://a.b".getBytes(java.nio.charset.StandardCharsets.UTF_8))
            + "5820"
            + "aa".repeat(32),
        HexFormat.of().formatHex(encoded),
        "82 [2-list], 6b [11-char text], 5820 [32 bytes]");
  }

  /**
   * (-) the projection carries the resignation anchor as its canonical bytes. Before the fix the
   * projection built the single-arg event, so the byte assertion fails there and passes here.
   */
  @Test
  void projectionCarriesTheResignAnchorCanonically() {
    Events events =
        LedgerStateEventProjection.fromBlockTransaction(
            transaction(
                true,
                new Cert.ResignColdCommittee(
                    COLD, Optional.of(new Cert.Anchor("https://a.b", bytes(32, 0xaa)))),
                new Cert.ResignColdCommittee(COLD_2)));

    assertEquals(2, events.committee().size());
    CommitteeColdResigned withAnchor =
        (CommitteeColdResigned) events.committee().getFirst();
    assertArrayEquals(ANCHOR, withAnchor.anchorCbor().orElseThrow(), "verbatim anchor bytes");
    assertTrue(
        ((CommitteeColdResigned) events.committee().get(1)).anchorCbor().isEmpty(),
        "anchorless resign carries no bytes");
  }

  /**
   * (+) a seated resign without an anchor stores no entry and the checkpoint stays exactly 15
   * elements. Passes before and after the fix.
   */
  @Test
  void seatedResignWithoutAnchorStoresNoEntryAndCheckpointStaysFifteen() {
    LedgerAccountingGovernanceState state = folded(seated(), resign(COLD, Optional.empty()));

    assertTrue(member(state, COLD).resigned());
    assertTrue(state.committeeResignationAnchors().isEmpty(), "SNothing stores no entry");
    assertEquals(15, topLevelArity(state.encode()), "no anchors: the 15-element array");
    assertArrayEquals(
        state.encode(),
        LedgerAccountingGovernanceState.decode(state.encode()).encode(),
        "round-trips");
  }

  /**
   * (-) a seated resign with an anchor retains the verbatim bytes and the checkpoint grows to 18
   * elements. Before the fix there is no anchor map at all, so every assertion fails there and
   * passes here.
   */
  @Test
  void seatedResignWithAnchorRetainsVerbatimBytes() {
    LedgerAccountingGovernanceState state = folded(seated(), resign(COLD, Optional.of(ANCHOR)));

    assertTrue(member(state, COLD).resigned());
    assertArrayEquals(
        ANCHOR, state.committeeResignationAnchors().get(COLD), "verbatim bytes by cold");
    assertEquals(18, topLevelArity(state.encode()), "one anchor: 18 elements");
    LedgerAccountingGovernanceState restored =
        LedgerAccountingGovernanceState.decode(state.encode());
    assertArrayEquals(state.encode(), restored.encode(), "the anchor round-trips");
    assertArrayEquals(
        ANCHOR, restored.committeeResignationAnchors().get(COLD), "re-decoding keeps the bytes");
  }

  /**
   * (-) an anchorless resign clears a previously stored anchor (the resign transition overwrites
   * the overlay entry in place; GovCert.hs:276). Before the fix no anchor is ever stored, so the
   * middle assertion fails there and passes here.
   */
  @Test
  void emptyAnchorResignClearsAStoredAnchor() {
    LedgerAccountingGovernanceState resigned = folded(seated(), resign(COLD, Optional.of(ANCHOR)));
    assertEquals(18, topLevelArity(resigned.encode()));

    LedgerAccountingGovernanceState cleared = folded(resigned, resign(COLD, Optional.empty()));

    assertTrue(member(cleared, COLD).resigned(), "still resigned");
    assertTrue(cleared.committeeResignationAnchors().isEmpty(), "empty anchor clears the entry");
    assertEquals(15, topLevelArity(cleared.encode()), "15 elements again");
  }

  /**
   * (-) an authorization overwrites the cold's overlay entry (GovCert.hs
   * checkAndOverwriteCommitteeMemberState), so a stored resignation anchor goes with it. Before the
   * fix no anchor is ever stored, so the middle assertion fails there and passes here.
   */
  @Test
  void authorizeAfterResignClearsTheStoredAnchor() {
    LedgerAccountingGovernanceState resigned = folded(seated(), resign(COLD, Optional.of(ANCHOR)));

    LedgerAccountingGovernanceState reauthorized =
        folded(
            resigned,
            new Events(
                List.of(),
                List.of(new CommitteeHotAuthorized(neutral(COLD), neutral(HOT))),
                List.of(),
                List.of(),
                List.of(),
                List.of()));

    assertEquals(
        neutral(HOT),
        member(reauthorized, COLD).hot().orElseThrow(),
        "authorization applies over the resignation");
    assertTrue(
        reauthorized.committeeResignationAnchors().isEmpty(), "the anchor goes with the overwrite");
  }

  /**
   * (-) the full seed overload carries decoded anchors into the state. Before the fix the overload
   * takes no anchors, so this fails to compile there and passes here.
   */
  @Test
  void fullSeedOverloadCarriesDecodedAnchors() {
    LedgerAccountingGovernanceState state =
        LedgerAccountingGovernanceState.fromSnapshot(
            snapshot(GovState.EMPTY, Map.of(), Map.of(COLD, 20L)),
            VoteDelegationState.EMPTY,
            Map.of(COLD, Optional.empty()),
            Map.of(COLD, ANCHOR),
            5L,
            DRepActivity.of(Map.of(DREP, 20L), 0L),
            GovState.EMPTY,
            pool -> Optional.empty(),
            null);

    assertTrue(member(state, COLD).resigned());
    assertArrayEquals(ANCHOR, state.committeeResignationAnchors().get(COLD), "seeded anchor");
    assertEquals(18, topLevelArity(state.encode()), "one seeded anchor: 18 elements");
    assertArrayEquals(
        state.encode(),
        LedgerAccountingGovernanceState.decode(state.encode()).encode(),
        "round-trips");
  }

  /**
   * (-) the loader decodes verbatim resignation anchors: a resigned-with-anchor entry contributes
   * its bytes, an authorised entry and a {@code SNothing} resignation contribute nothing. Before
   * the fix the decoder does not exist, so this fails there and passes here.
   */
  @Test
  void loaderDecodesVerbatimResignationAnchors() {
    byte[] rawVState =
        new CborWriter()
            .writeArrayHeader(3)
            .writeMapHeader(0)
            .writeMapHeader(3)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(COLD.hash())
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(HOT.hash())
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(COLD_2.hash())
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(ANCHOR_2)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeBytes(COLD_3.hash())
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(0)
            .toByteArray();

    Map<Credential, byte[]> anchors =
        SnapshotGovStateLoader.decodeCommitteeResignationAnchors(rawVState);

    assertEquals(1, anchors.size(), "only the anchored resignation contributes");
    assertArrayEquals(ANCHOR_2, anchors.get(COLD_2), "verbatim bytes");
  }

  /**
   * (-) a boundary drops the anchors of removed members ({@code updateCommitteeState} intersects
   * the overlay with the seated members; Epoch.hs:341-348). Before the fix no anchor is ever
   * stored, so the pre-boundary assertion fails there and passes here.
   */
  @Test
  void boundaryDropsAnchorsOfRemovedMembers() {
    DRep credentialed = new DRep.Credentialed(DREP);
    GovActionId updateId = action(0x50, 0);
    GovAction.UpdateCommittee update =
        new GovAction.UpdateCommittee(
            Optional.empty(),
            List.of(COLD),
            List.of(),
            new Governance.UnitInterval(BigInteger.ONE, BigInteger.valueOf(2L)));
    // COLD_2 stays authorized and votes with HOT_2: with COLD resigned (non-counting) the
    // committee approval is 1/1 against the 1/2 threshold.
    Map<Voter, Vote> votes =
        Map.of(
            new Voter(Role.DREP_KEY, DREP.hash()),
            Vote.YES,
            new Voter(Role.POOL_KEY, POOL),
            Vote.YES,
            new Voter(Role.CC_HOT_KEY, HOT_2.hash()),
            Vote.YES);
    LedgerAccountingGovernanceState before =
        LedgerAccountingGovernanceState.fromSnapshot(
            snapshot(
                GovState.seeded(
                    Map.of(updateId, proposal(update, 5L)), Map.of(updateId, votes)),
                Map.of(updateId, 10L),
                Map.of(COLD, 20L, COLD_2, 20L)),
            VoteDelegationState.restore(Map.of(STAKER, credentialed), Set.of(DREP)),
            Map.of(COLD, Optional.of(HOT), COLD_2, Optional.of(HOT_2)),
            0L);
    // COLD resigns with an anchor; COLD_2 stays authorized so the committee still approves.
    LedgerAccountingGovernanceState resigned = folded(before, resign(COLD, Optional.of(ANCHOR)));
    assertArrayEquals(
        ANCHOR, resigned.committeeResignationAnchors().get(COLD), "pre-boundary anchor");
    LedgerState ledger = ledgerAt(0L);
    ledger.seedProposalDeposits(
        Map.of(updateId, resigned.govState().proposal(updateId).orElseThrow()), Map.of(updateId, 10L));

    Boundary boundary = resigned.enact(ledger, protocol(), 1L, false);

    assertEquals(List.of(updateId), boundary.enacted());
    assertTrue(
        boundary.state().committeeResignationAnchors().isEmpty(),
        "the removed member's anchor is dropped with the intersection");
    assertEquals(15, topLevelArity(boundary.state().encode()), "nothing anchors afterwards");
  }

  /**
   * (-) a boundary keeps the anchor of a cold it seats from a pended resignation (the resignation
   * now lives in the seated member; Epoch.hs:423-427). Before the fix no anchor is ever stored, so
   * the final assertion fails there and passes here.
   */
  @Test
  void boundaryKeepsAnchorOfASeatedPendingResignation() {
    DRep credentialed = new DRep.Credentialed(DREP);
    GovActionId updateId = action(0x51, 0);
    GovAction.UpdateCommittee update =
        new GovAction.UpdateCommittee(
            Optional.empty(),
            List.of(),
            List.of(new Governance.CommitteeMember(COLD_2, 30L)),
            new Governance.UnitInterval(BigInteger.ONE, BigInteger.valueOf(2L)));
    LedgerAccountingGovernanceState before =
        LedgerAccountingGovernanceState.fromSnapshot(
            snapshot(
                GovState.seeded(
                    Map.of(updateId, proposal(update, 5L)), Map.of(updateId, allYesVotes())),
                Map.of(updateId, 10L),
                Map.of(COLD, 20L)),
            VoteDelegationState.restore(Map.of(STAKER, credentialed), Set.of(DREP)),
            Map.of(COLD, Optional.of(HOT)),
            0L);
    // COLD_2 resigns ahead of the UpdateCommittee that seats it: pended, with its anchor.
    Events resignation =
        new Events(
            List.of(),
            List.of(new CommitteeColdResigned(neutral(COLD_2), Optional.of(ANCHOR_2))),
            List.of(),
            List.of(),
            List.of(),
            List.of());
    LedgerAccountingGovernanceState tabled =
        before.apply(
            updateId.txId(),
            new Governance.TxGovernance(List.of(proposal(update, 5L)), Map.of()),
            DelegationCerts.TxDelegations.EMPTY,
            resignation,
            0L,
            3L,
            7L);
    assertArrayEquals(
        ANCHOR_2,
        tabled.committeeResignationAnchors().get(COLD_2),
        "the pended resignation keeps its anchor");
    LedgerState ledger = ledgerAt(0L);
    ledger.seedProposalDeposits(
        Map.of(updateId, tabled.govState().proposal(updateId).orElseThrow()), Map.of(updateId, 10L));

    Boundary boundary = tabled.enact(ledger, protocol(), 1L, false);

    assertEquals(List.of(updateId), boundary.enacted());
    assertTrue(
        member(boundary.state(), COLD_2).resigned(), "the seating boundary applies the resignation");
    assertArrayEquals(
        ANCHOR_2,
        boundary.state().committeeResignationAnchors().get(COLD_2),
        "the seated member keeps its anchor");
    assertEquals(18, topLevelArity(boundary.state().encode()), "one anchor: 18 elements");
    assertArrayEquals(
        boundary.state().encode(),
        LedgerAccountingGovernanceState.decode(boundary.state().encode()).encode(),
        "round-trips");
  }

  // ---- fixtures (mirroring Regression_led8_1) ---------------------------------

  private static LedgerAccountingGovernanceState seated() {
    return LedgerAccountingGovernanceState.fromSnapshot(
        snapshot(GovState.EMPTY, Map.of(), Map.of(COLD, 20L)),
        VoteDelegationState.EMPTY,
        Map.of(COLD, Optional.of(HOT)),
        5L);
  }

  private static LedgerAccountingGovernanceState folded(
      LedgerAccountingGovernanceState state, Events events) {
    return state.apply(
        bytes(32, 0x44),
        new Governance.TxGovernance(List.of(), Map.of()),
        DelegationCerts.TxDelegations.EMPTY,
        events,
        5L,
        3L,
        7L);
  }

  private static Events resign(Credential cold, Optional<byte[]> anchor) {
    return new Events(
        List.of(),
        List.of(new CommitteeColdResigned(neutral(cold), anchor)),
        List.of(),
        List.of(),
        List.of(),
        List.of());
  }

  private static CommitteeMemberView member(
      LedgerAccountingGovernanceState state, Credential cold) {
    return state.committee().orElseThrow().members().stream()
        .filter(m -> m.cold().equals(neutral(cold)))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no such committee member: " + cold));
  }

  private static long topLevelArity(byte[] encoded) {
    return new CborReader(MemorySegment.ofArray(encoded)).readArrayHeader();
  }

  private static SnapshotGovState snapshot(
      GovState gov, Map<GovActionId, Long> expiry, Map<Credential, Long> committee) {
    return new SnapshotGovState(
        gov,
        committee,
        Ratio.of(1L, 2L),
        expiry,
        List.of(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
        new DRepStakeDistribution(Map.of(new DRep.Credentialed(DREP), 9L)),
        Map.of(DREP, 20L),
        Map.of(Credential.keyHash(POOL), 9L));
  }

  private static LedgerState ledgerAt(long epoch) {
    LedgerState ledger = new LedgerState();
    StakeSnapshot snapshot = snapshotStake();
    ledger.seedSnapshots(snapshot, snapshot, snapshot, epoch);
    ledger.seedPoolVrf(
        new PoolDistribution(List.of(new PoolDistribution.PoolStake(POOL, VRF, 1L, 1L, 9L)), 9L));
    ledger.seedDelegations(Map.of(STAKER, POOL));
    ledger.seedRewards(Map.of(STAKER, 0L));
    return ledger;
  }

  private static StakeSnapshot snapshotStake() {
    return new StakeSnapshot(Map.of(STAKER, 9L), Map.of(STAKER, POOL));
  }

  private static Map<Voter, Vote> allYesVotes() {
    return Map.of(
        new Voter(Role.DREP_KEY, DREP.hash()),
        Vote.YES,
        new Voter(Role.POOL_KEY, POOL),
        Vote.YES,
        new Voter(Role.CC_HOT_KEY, HOT.hash()),
        Vote.YES);
  }

  private static ProposalProcedure proposal(GovAction action, long deposit) {
    return new ProposalProcedure(deposit, rewardAccount(STAKER), action);
  }

  private static GovActionId action(int fill, int index) {
    return new GovActionId(bytes(32, fill), index);
  }

  private static LedgerStateEventProjection.Credential neutral(Credential credential) {
    return new LedgerStateEventProjection.Credential(credential.isScript(), credential.hash());
  }

  private static byte[] rewardAccount(Credential credential) {
    byte[] reward = new byte[29];
    reward[0] = (byte) (credential.isScript() ? 0xf0 : 0xe0);
    System.arraycopy(credential.hash(), 0, reward, 1, 28);
    return reward;
  }

  private static byte[] protocol() {
    CborWriter writer = new CborWriter().writeArrayHeader(31);
    for (int index = 0; index < 31; index++) {
      if (index == 12) {
        writer.writeArrayHeader(2).writeUInt(9L).writeUInt(0L);
      } else if (index == 22) {
        writeRatios(writer, 5);
      } else if (index == 23) {
        writeRatios(writer, 10);
      } else if (index == 24) {
        writer.writeUInt(1L);
      } else if (index == 25) {
        writer.writeUInt(100L);
      } else {
        writer.writeUInt(0L);
      }
    }
    return writer.toByteArray();
  }

  private static void writeRatios(CborWriter writer, int count) {
    writer.writeArrayHeader(count);
    for (int index = 0; index < count; index++) {
      writer.writeArrayHeader(2).writeUInt(1L).writeUInt(2L);
    }
  }

  private static BlockTransaction transaction(boolean valid, Cert... certs) {
    Transaction transaction =
        new Transaction(
            bytes(32, 0x77),
            List.of(),
            List.of(),
            0L,
            0L,
            0L,
            new Certificates(0, 0, false, 0L, 0L, List.of(certs)));
    return new BlockTransaction(
        transaction, new byte[0], new WitnessSet(List.of()), new byte[0], null, valid);
  }

  private static byte[] bytes(int count, int fill) {
    byte[] out = new byte[count];
    Arrays.fill(out, (byte) fill);
    return out;
  }
}
