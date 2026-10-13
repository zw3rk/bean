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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.TxGovernance;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.SpoStake;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteTally;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>N13</b>: an {@code UpdateCommittee} read off the wire with a member term at or
 * above 2<sup>63</sup> was enacted at the epoch boundary. The decoder keeps the term's 64 bits in a
 * {@code long} ({@code CborReader.readUInt}), which is right: the proposal is legal, and its term
 * has to survive a re-encode. What was wrong is that RATIFY then read that {@code long} as signed.
 *
 * <p>Upstream, the term is an {@code EpochNo}, a {@code Word64} (cardano-slotting {@code
 * Cardano/Slotting/Slot.hs:117}). Two rules read it, at cardano-ledger {@code a8202cd7f3} and
 * unchanged in {@code cardano-ledger-conway-1.22.1.0}:
 *
 * <ul>
 *   <li>GOV, when the proposal is submitted ({@code Conway/Rules/Gov.hs:555-556} at the pin, {@code
 *       :567-568} in the release): {@code invalidMembers = Map.filter (<= currentEpoch)
 *       membersToAdd}, reported as {@code ExpirationEpochTooSmall}. A term of 2<sup>63</sup> is not
 *       too small, so the proposal is tabled.
 *   <li>RATIFY, at the boundary ({@code Conway/Rules/Ratify.hs:369-381} in both): {@code
 *       withinMaxTermLength = all (<= addEpochInterval currentEpoch committeeMaxTermLength)}. A
 *       term of 2<sup>63</sup> is past that bound, so the action is not enacted: its deposit is not
 *       returned and the committee lineage does not advance.
 * </ul>
 *
 * This test drives the whole seam the report names: wire bytes, {@link Governance#fromTxBody}, the
 * tabled {@link GovState}, and {@link GovernanceEnactment#enactForEpoch} with every body voting
 * Yes.
 */
final class Regression_n13_decoded_committee_term_past_int64_stays_tabled {

  private static final long ENTERING_EPOCH = 100; // reCurrentEpoch is 99
  private static final long MAX_TERM = 25; // committeeMaxTermLength, pparams idx 25

  private static final byte[] TX_ID = f(32, 0x13);
  private static final GovActionId ACTION = new GovActionId(TX_ID, 0);
  private static final byte[] DREP = f(28, 0xD1);
  private static final byte[] POOL = f(28, 0xB1);
  private static final byte[] CC_HOT = f(28, 0xC1);
  private static final byte[] NEW_COLD = f(28, 0xC7);

  private static byte[] f(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A 31-field Conway PParams array: PV 10, all-1/2 voting thresholds, idx 25 = MAX_TERM. */
  private static byte[] pparams() {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(10).writeUInt(0); // protocol_version
      } else if (i == 22 || i == 23) {
        int n = i == 22 ? 5 : 10; // pool_voting_thresholds, drep_voting_thresholds
        w.writeArrayHeader(n);
        for (int k = 0; k < n; k++) {
          w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
        }
      } else if (i == 25) {
        w.writeUInt(MAX_TERM);
      } else {
        w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  /**
   * A transaction body carrying one proposal: {@code update_committee} adding {@link #NEW_COLD}
   * with {@code term} written as a CBOR uint (so 2<sup>63</sup> is {@code 1b 8000000000000000}).
   */
  private static byte[] txBodyProposing(long term) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs
            .writeUInt(20) // proposal_procedures
            .writeArrayHeader(1)
            .writeArrayHeader(4) // [deposit, reward_account, gov_action, anchor]
            .writeUInt(100_000_000_000L)
            .writeBytes(f(29, 0xE0))
            .writeArrayHeader(5) // [4, prev/nil, removed, {cold => epoch}, quorum]
            .writeUInt(4)
            .writeNull()
            .writeArrayHeader(0)
            .writeMapHeader(1)
            .writeArrayHeader(2) // credential = [0, key hash]
            .writeUInt(0)
            .writeBytes(NEW_COLD)
            .writeUInt(term)
            .writeTag(30)
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeUInt(3);
    w.writeArrayHeader(2).writeText("https://example.invalid/a").writeBytes(f(32, 0x02)); // anchor
    return w.toByteArray();
  }

  /** Table the proposal decoded from {@code txBody}, then have every body vote Yes on it. */
  private static GovState tabledAndUnanimous(byte[] txBody) {
    return GovState.EMPTY
        .applyTx(TX_ID, Governance.fromTxBody(txBody))
        .applyTx(
            f(32, 0x14),
            new TxGovernance(
                List.of(),
                Map.of(
                    new Voter(Role.DREP_KEY, DREP), Map.of(ACTION, Vote.YES),
                    new Voter(Role.POOL_KEY, POOL), Map.of(ACTION, Vote.YES),
                    new Voter(Role.CC_HOT_KEY, CC_HOT), Map.of(ACTION, Vote.YES))));
  }

  private static Inputs inputs() {
    return new Inputs(
        new DRepStakeDistribution(Map.of(new DRep.Credentialed(Credential.keyHash(DREP)), 1_000L)),
        c -> false, // no DRep is expired
        List.of(new SpoStake(Credential.keyHash(POOL), 1_000L, VoteTally.DefaultVote.NO)),
        1_000L,
        new CommitteeState(
            List.of(new CommitteeMember(Optional.of(Credential.keyHash(CC_HOT)), true)),
            Ratio.of(1, 2),
            true,
            true),
        actionId -> 1_000L, // expires long after this boundary
        GovernanceEnactment.UNBOUNDED_TREASURY);
  }

  private static RatifyLoop.Outcome enact(byte[] txBody) {
    return GovernanceEnactment.enactForEpoch(
        tabledAndUnanimous(txBody), pparams(), GovRelation.ROOT, ENTERING_EPOCH, inputs());
  }

  @Test
  void theDecoderKeepsTheWholeWord64Term() {
    // The proposal is legal on the wire and is tabled as it stands: nothing is refused at decode,
    // and the 64 bits survive (a signed long reads them as Long.MIN_VALUE).
    GovAction action =
        Governance.fromTxBody(txBodyProposing(Long.MIN_VALUE)).proposals().get(0).action();
    GovAction.UpdateCommittee update = assertInstanceOf(GovAction.UpdateCommittee.class, action);
    assertEquals(
        "9223372036854775808", Long.toUnsignedString(update.added().get(0).epoch()), "2^63");
  }

  @Test
  void aVotedUpdateWithATermOfTwoToThe63StaysTabled() {
    RatifyLoop.Outcome out = enact(txBodyProposing(Long.MIN_VALUE));
    assertTrue(
        out.enactedIds().isEmpty(), "not enacted, so its deposit is not returned at this boundary");
    assertEquals(
        Optional.empty(), out.enacted().committee(), "the committee lineage does not advance");
    assertTrue(out.expiredIds().isEmpty(), "and it is not dropped either: it carries forward");
  }

  @Test
  void aVotedUpdateWithATermAtTheBoundIsStillEnacted() {
    // The valid neighbour: reCurrentEpoch + committeeMaxTermLength = 99 + 25, inclusive.
    RatifyLoop.Outcome out = enact(txBodyProposing(ENTERING_EPOCH - 1 + MAX_TERM));
    assertEquals(List.of(ACTION), out.enactedIds());
    assertEquals(Optional.of(ACTION), out.enacted().committee());
  }
}
