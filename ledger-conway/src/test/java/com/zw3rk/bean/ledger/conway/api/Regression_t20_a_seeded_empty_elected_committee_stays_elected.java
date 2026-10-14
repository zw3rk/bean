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

import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.bytes;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.credentialed;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.rewardAccount;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.CommitteeView;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * T20: an accounting state seeded from a snapshot whose committee is elected ({@code SJust}) but
 * has no member left is an elected committee. The seed took "elected" from the member count, so it
 * came back as no committee, and RATIFY judged an {@code UpdateCommittee} by the thresholds for a
 * committee in no confidence, where the chain, and a fold that enacted that empty committee itself,
 * use the normal ones.
 *
 * <p>The rules, cardano-ledger {@code a8202cd7f3}, {@code eras/conway/impl/src/Cardano/Ledger/
 * Conway/}: ENACT leaves {@code SJust} an {@code UpdateCommittee} that removes every member, and
 * only {@code NoConfidence} makes the committee {@code SNothing} ({@code Rules/Enact.hs:104-111});
 * RATIFY's thresholds read the tag, {@code isElectedCommittee = isSJust $ ratifyState ^.
 * rsEnactStateL . ensCommitteeL} ({@code Governance/Internal.hs:371, :502}), and choose {@code
 * committeeNormal} or {@code committeeNoConfidence} for an {@code UpdateCommittee} by it ({@code
 * :399, :525}). {@code cardano-ledger-conway-1.22.1.0} has the same rules ({@code
 * Enact.hs:104-111}; {@code Internal.hs:379, :510, :407, :533}).
 *
 * <p>The seed is the snapshot decoder's ({@link SnapshotGovStateLoader#decode}) over a hand-built
 * {@code ConwayGovState} holding one {@code UpdateCommittee} with no vote. Under the parameters
 * here every {@code committeeNormal} threshold is 0 and every {@code committeeNoConfidence}
 * threshold is 1, so the boundary enacts the update exactly when the committee is elected.
 */
final class Regression_t20_a_seeded_empty_elected_committee_stays_elected {

  private static final long SNAPSHOT_EPOCH = 5L;
  private static final Credential STAKER = Credential.keyHash(bytes(28, 0x71));
  private static final byte[] POOL = bytes(28, 0x61);
  private static final Credential MEMBER = Credential.keyHash(bytes(28, 0x73));
  private static final Credential NEWCOMER = Credential.keyHash(bytes(28, 0x76));
  private static final GovActionId UPDATE = new GovActionId(bytes(32, 0x20), 0);

  // ---- fails before the fix ------------------------------------------------------------------

  /** {@code SJust} with no member and a threshold of 2/3: elected, and the update is enacted. */
  @Test
  void anElectedCommitteeWithNoMemberIsSeededElected() {
    LedgerAccountingGovernanceState seeded = seed(electedCommittee(Map.of()));

    CommitteeView committee = seeded.committee().orElseThrow();
    assertTrue(committee.present(), "an SJust committee is elected, with no member or with some");
    assertTrue(committee.members().isEmpty());
    assertEquals(
        List.of(UPDATE),
        boundary(seeded).enacted(),
        "the update passes its committeeNormal thresholds of 0");
  }

  // ---- the neighbours ------------------------------------------------------------------------

  /** {@code SNothing}: no committee, and the update meets its no-confidence thresholds of 1. */
  @Test
  void noCommitteeIsSeededAbsent() {
    LedgerAccountingGovernanceState seeded =
        seed(new CborWriter().writeArrayHeader(0).toByteArray());

    assertFalse(seeded.committee().orElseThrow().present());
    assertEquals(List.of(), boundary(seeded).enacted());
  }

  /** {@code SJust} with a member: elected, as before. */
  @Test
  void anElectedCommitteeWithAMemberIsSeededElected() {
    LedgerAccountingGovernanceState seeded = seed(electedCommittee(Map.of(MEMBER, 20L)));

    assertTrue(seeded.committee().orElseThrow().present());
    assertEquals(1, seeded.committee().orElseThrow().members().size());
    assertEquals(List.of(UPDATE), boundary(seeded).enacted());
  }

  private static LedgerAccountingGovernanceState seed(byte[] committee) {
    return LedgerAccountingGovernanceState.fromSnapshot(
        SnapshotGovStateLoader.decode(conwayGovState(committee)),
        VoteDelegationState.EMPTY,
        Map.of(),
        SNAPSHOT_EPOCH);
  }

  private static LedgerAccountingGovernanceState.Boundary boundary(
      LedgerAccountingGovernanceState seeded) {
    LedgerState ledger =
        ProjectionGovernanceChain.ledgerAt(
            SNAPSHOT_EPOCH + 1, Map.of(STAKER, 9L), Map.of(STAKER, POOL));
    return seeded.enact(ledger, protocol(), SNAPSHOT_EPOCH + 1, false);
  }

  // ---- hand-built wire -----------------------------------------------------------------------

  /**
   * {@code committee = StrictMaybe [members : {credential => epoch}, threshold]}, the SJust arm.
   */
  private static byte[] electedCommittee(Map<Credential, Long> members) {
    CborWriter w = new CborWriter().writeArrayHeader(1).writeArrayHeader(2);
    w.writeMapHeader(members.size());
    members.forEach((cold, term) -> w.writeEncoded(credentialed(cold)).writeUInt(term));
    w.writeTag(30L).writeArrayHeader(2).writeUInt(2L).writeUInt(3L);
    return w.toByteArray();
  }

  /**
   * {@code ConwayGovState = [proposals, committee, constitution, curPParams, prevPParams,
   * futurePParams, dRepPulsingState]}: one {@code UpdateCommittee} tabled in the snapshot's epoch,
   * adding {@link #NEWCOMER}, and an empty completed pulser.
   */
  private static byte[] conwayGovState(byte[] committee) {
    CborWriter w = new CborWriter().writeArrayHeader(7);
    w.writeArrayHeader(2).writeArrayHeader(4);
    for (int root = 0; root < 4; root++) {
      w.writeArrayHeader(0);
    }
    w.writeArrayHeader(1).writeArrayHeader(7);
    w.writeArrayHeader(2).writeBytes(UPDATE.txId()).writeUInt(UPDATE.index());
    w.writeMapHeader(0).writeMapHeader(0).writeMapHeader(0);
    // ProposalProcedure = [deposit, reward_account, update_committee, anchor];
    // update_committee = [4, prev / nil, set<cold>, {cold => epoch}, unit_interval]
    w.writeArrayHeader(4).writeUInt(4L).writeBytes(rewardAccount(STAKER));
    w.writeArrayHeader(5).writeUInt(4L).writeNull().writeArrayHeader(0);
    w.writeMapHeader(1).writeEncoded(credentialed(NEWCOMER)).writeUInt(30L);
    w.writeTag(30L).writeArrayHeader(2).writeUInt(1L).writeUInt(2L);
    w.writeArrayHeader(2).writeText("https://example.invalid/t20").writeBytes(bytes(32, 0x21));
    w.writeUInt(SNAPSHOT_EPOCH).writeUInt(SNAPSHOT_EPOCH + 10L);
    w.writeEncoded(committee);
    w.writeNull().writeNull().writeNull().writeNull(); // constitution, cur/prev/future pparams
    w.writeArrayHeader(2).writeArrayHeader(4).writeArrayHeader(0);
    w.writeMapHeader(0).writeMapHeader(0).writeMapHeader(0);
    w.writeNull(); // the pulser's RatifyState is not read
    return w.toByteArray();
  }

  /**
   * Protocol parameters at version 10.0 with committee minimum size 0 and maximum term 100, whose
   * pool and DRep {@code committeeNormal} thresholds are 0, {@code committeeNoConfidence} 1, and
   * every other threshold 1/2.
   */
  private static byte[] protocol() {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int index = 0; index < 31; index++) {
      if (index == 12) {
        w.writeArrayHeader(2).writeUInt(10L).writeUInt(0L);
      } else if (index == 22 || index == 23) {
        int count = index == 22 ? 5 : 10;
        w.writeArrayHeader(count);
        for (int threshold = 0; threshold < count; threshold++) {
          long numerator = threshold == 1 ? 0L : 1L;
          long denominator = threshold == 1 || threshold == 2 ? 1L : 2L;
          w.writeTag(30L).writeArrayHeader(2).writeUInt(numerator).writeUInt(denominator);
        }
      } else if (index == 25) {
        w.writeUInt(100L);
      } else {
        w.writeUInt(0L);
      }
    }
    return w.toByteArray();
  }
}
