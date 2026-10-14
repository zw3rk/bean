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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * P32: a {@code committeeMinSize} at or above 2<sup>63</sup> in the parameter array leaves the
 * committee unable to act. The accounting state read index 24 with {@code readUInt}, which gives
 * such a uint back as a negative {@code long}, and compared the active member count to it signed,
 * so every elected committee with any member counted as healthy and its quorum decided the
 * committee-gated actions.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: the minimum is a {@code Word16} ({@code
 * cppCommitteeMinSize}, {@code eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:696}) and the
 * committee threshold is {@code SJust t | bootstrap || activeCommitteeSize >= minSize ->
 * VotingThreshold t; _ -> NoVotingThreshold}, {@code minSize = pp ^. ppCommitteeMinSizeL} ({@code
 * Conway/Governance/Internal.hs:452-471}), a comparison of natural numbers. {@code
 * cardano-ledger-conway-1.22.1.0}, the relays' revision, has the same type and rule ({@code
 * PParams.hs:694}; {@code Internal.hs:460-479}). A minimum past every member count is never met, so
 * a {@code ParameterChange} or {@code TreasuryWithdrawals} cannot pass.
 *
 * <p>The seed is the snapshot decoder's over a hand-built {@code ConwayGovState}: an elected
 * committee of one member with a hot key, quorum 2/3, and one {@code ParameterChange} that member
 * voted Yes on. Every DRep threshold is 0 and the change touches no security parameter, so the
 * committee gate alone decides it.
 */
final class Regression_p32_committee_minimum_size_past_2_63_is_never_met {

  private static final long SNAPSHOT_EPOCH = 5L;
  private static final Credential STAKER = Credential.keyHash(bytes(28, 0x71));
  private static final byte[] POOL = bytes(28, 0x61);
  private static final Credential MEMBER = Credential.keyHash(bytes(28, 0x73));
  private static final Credential HOT = Credential.keyHash(bytes(28, 0x74));
  private static final GovActionId CHANGE = new GovActionId(bytes(32, 0x32), 0);

  // ---- fail before the fix -------------------------------------------------------------------

  /** 2^63 read back as {@link Long#MIN_VALUE}: one active member is not that many. */
  @Test
  void aMinimumOfTwoToTheSixtyThreeIsNotMet() {
    assertEquals(List.of(), enactedAt(Long.MIN_VALUE));
  }

  /** The largest {@code Word64}, read back as -1: still no committee meets it. */
  @Test
  void theLargestUnsignedMinimumIsNotMet() {
    assertEquals(List.of(), enactedAt(-1L));
  }

  // ---- the neighbours ------------------------------------------------------------------------

  /** A minimum of one, met by the one active member: the quorum decides, and the Yes passes. */
  @Test
  void aMinimumTheActiveMembersMeetLetsTheQuorumDecide() {
    assertEquals(List.of(CHANGE), enactedAt(1L));
  }

  /** A minimum of two, and of the largest {@code Word16}: one active member meets neither. */
  @Test
  void aMinimumAboveTheActiveMembersIsNotMet() {
    assertEquals(List.of(), enactedAt(2L));
    assertEquals(List.of(), enactedAt(65_535L));
  }

  private static List<GovActionId> enactedAt(long committeeMinSize) {
    LedgerAccountingGovernanceState seeded =
        LedgerAccountingGovernanceState.fromSnapshot(
            SnapshotGovStateLoader.decode(conwayGovState()),
            VoteDelegationState.EMPTY,
            Map.of(MEMBER, Optional.of(HOT)),
            SNAPSHOT_EPOCH);
    LedgerState ledger =
        ProjectionGovernanceChain.ledgerAt(
            SNAPSHOT_EPOCH + 1, Map.of(STAKER, 9L), Map.of(STAKER, POOL));
    return seeded.enact(ledger, protocol(committeeMinSize), SNAPSHOT_EPOCH + 1, false).enacted();
  }

  // ---- hand-built wire -----------------------------------------------------------------------

  /**
   * {@code ConwayGovState = [proposals, committee, constitution, curPParams, prevPParams,
   * futurePParams, dRepPulsingState]}: one {@code ParameterChange} of {@code
   * committeeMaxTermLength} (key 28) tabled in the snapshot's epoch with the member's Yes, an
   * elected committee {@code {MEMBER => 20}} at quorum 2/3, and an empty completed pulser.
   */
  private static byte[] conwayGovState() {
    CborWriter w = new CborWriter().writeArrayHeader(7);
    w.writeArrayHeader(2).writeArrayHeader(4);
    for (int root = 0; root < 4; root++) {
      w.writeArrayHeader(0);
    }
    w.writeArrayHeader(1).writeArrayHeader(7);
    w.writeArrayHeader(2).writeBytes(CHANGE.txId()).writeUInt(CHANGE.index());
    w.writeMapHeader(1).writeEncoded(credentialed(HOT)).writeUInt(1L); // committee: Yes
    w.writeMapHeader(0).writeMapHeader(0); // no DRep or pool vote
    // ProposalProcedure = [deposit, reward_account, parameter_change, anchor];
    // parameter_change = [0, prev / nil, {28: 99}, policy_hash / nil]
    w.writeArrayHeader(4).writeUInt(4L).writeBytes(rewardAccount(STAKER));
    w.writeArrayHeader(4).writeUInt(0L).writeNull();
    w.writeMapHeader(1).writeUInt(28L).writeUInt(99L).writeNull();
    w.writeArrayHeader(2).writeText("https://example.invalid/p32").writeBytes(bytes(32, 0x21));
    w.writeUInt(SNAPSHOT_EPOCH).writeUInt(SNAPSHOT_EPOCH + 10L);
    w.writeArrayHeader(1).writeArrayHeader(2); // committee: SJust [members, quorum]
    w.writeMapHeader(1).writeEncoded(credentialed(MEMBER)).writeUInt(20L);
    w.writeTag(30L).writeArrayHeader(2).writeUInt(2L).writeUInt(3L);
    w.writeNull().writeNull().writeNull().writeNull(); // constitution, cur/prev/future pparams
    w.writeArrayHeader(2).writeArrayHeader(4).writeArrayHeader(0);
    w.writeMapHeader(0).writeMapHeader(0).writeMapHeader(0);
    w.writeNull(); // the pulser's RatifyState is not read
    return w.toByteArray();
  }

  /**
   * Protocol parameters at version 10.0, past the bootstrap phase, with every pool and DRep
   * threshold 0, maximum term 100 and {@code committeeMinSize} the unsigned 64 bits of {@code
   * committeeMinSize}.
   */
  private static byte[] protocol(long committeeMinSize) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int index = 0; index < 31; index++) {
      if (index == 12) {
        w.writeArrayHeader(2).writeUInt(10L).writeUInt(0L);
      } else if (index == 22 || index == 23) {
        int count = index == 22 ? 5 : 10;
        w.writeArrayHeader(count);
        for (int threshold = 0; threshold < count; threshold++) {
          w.writeTag(30L).writeArrayHeader(2).writeUInt(0L).writeUInt(1L);
        }
      } else if (index == 24) {
        w.writeUInt(committeeMinSize);
      } else if (index == 25) {
        w.writeUInt(100L);
      } else {
        w.writeUInt(0L);
      }
    }
    return w.toByteArray();
  }
}
