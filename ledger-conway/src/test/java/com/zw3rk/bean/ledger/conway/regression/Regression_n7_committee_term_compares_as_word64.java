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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyLoop.CommitteeStatus;
import com.zw3rk.bean.ledger.conway.RatifyLoop.Outcome;
import com.zw3rk.bean.ledger.conway.RatifyLoop.Proposal;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.DRepVotingThresholds;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.PoolVotingThresholds;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>N7</b>: RATIFY compared an added committee member's term as a signed {@code
 * long}, so a term at or above 2<sup>63</sup> (a negative {@code long}) was never past the bound
 * and the {@code UpdateCommittee} carrying it was enacted.
 *
 * <p>Upstream (cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/Ratify.hs:369-381}; the same
 * lines at {@code cardano-ledger-conway-1.22.1.0}):
 *
 * <pre>{@code
 * validCommitteeTerm govAction pp currentEpoch =
 *   case govAction of
 *     UpdateCommittee _ _ newMembers _ -> withinMaxTermLength newMembers
 *     _ -> True
 *   where
 *     committeeMaxTermLength = pp ^. ppCommitteeMaxTermLengthL
 *     withinMaxTermLength = all (<= addEpochInterval currentEpoch committeeMaxTermLength)
 * }</pre>
 *
 * {@code EpochNo} is a {@code newtype} over {@code Word64} with a derived {@code Ord}, and {@code
 * addEpochInterval (EpochNo n) (EpochInterval m) = EpochNo (n + fromIntegral m)} with {@code
 * EpochInterval} a {@code Word32} (cardano-slotting {@code Cardano/Slotting/Slot.hs:117-118,
 * 127-128, 139-140}). The comparison is therefore unsigned over the whole 64-bit range: 2<sup>63
 * </sup> is far past {@code currentEpoch + committeeMaxTermLength}, so the action stays tabled, it
 * does not delay the rest of the pass, and the committee parent does not move.
 */
final class Regression_n7_committee_term_compares_as_word64 {

  private static final long CURRENT_EPOCH = 500; // reCurrentEpoch
  private static final long MAX_TERM = 146; // committeeMaxTermLength, pparams idx 25

  /** 2^63 as the decoder stores it: {@code CborReader.readUInt} keeps the 64 bits in a long. */
  private static final long TWO_TO_THE_63 = Long.MIN_VALUE;

  /** 2^64 - 1, the largest {@code EpochNo}. */
  private static final long WORD64_MAX = -1L;

  private static byte[] f(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static GovActionId id(int b) {
    return new GovActionId(f(32, b), 0);
  }

  /** A 31-field Conway PParams array: idx i = uint i, idx 25 = {@link #MAX_TERM}, PV 10. */
  private static byte[] pparams() {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(10).writeUInt(0);
      } else if (i == 25) {
        w.writeUInt(MAX_TERM);
      } else {
        w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  private static DRepVotingThresholds dvt() {
    Ratio h = Ratio.of(1, 2);
    return new DRepVotingThresholds(h, h, h, h, h, h, h, h, h, h);
  }

  private static PoolVotingThresholds pvt() {
    Ratio h = Ratio.of(1, 2);
    return new PoolVotingThresholds(h, h, h, h, h);
  }

  private static final CommitteeStatus HEALTHY = new CommitteeStatus(Ratio.of(1, 2), true, true);

  private static GovAction updateCommittee(long... memberExpiries) {
    List<Governance.CommitteeMember> added = new ArrayList<>();
    for (int i = 0; i < memberExpiries.length; i++) {
      added.add(
          new Governance.CommitteeMember(Credential.keyHash(f(28, 0xC0 + i)), memberExpiries[i]));
    }
    return new GovAction.UpdateCommittee(
        Optional.empty(),
        List.of(),
        added,
        new Governance.UnitInterval(BigInteger.ONE, BigInteger.TWO));
  }

  /** A non-delaying ParameterChange (update key 0, minFeeA) at the root of the pparams chain. */
  private static GovAction parameterChange() {
    byte[] update = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(44).toByteArray();
    return new GovAction.ParameterChange(Optional.empty(), update, Optional.empty());
  }

  private static Proposal supported(GovActionId gid, GovAction a) {
    Ratio nine = Ratio.of(9, 10);
    return new Proposal(gid, CURRENT_EPOCH + 50, a, nine, nine, nine);
  }

  private static Outcome ratify(List<Proposal> ordered) {
    return RatifyLoop.ratify(
        ordered,
        pparams(),
        GovRelation.ROOT,
        CURRENT_EPOCH,
        HEALTHY,
        x -> dvt(),
        x -> pvt(),
        unusedPParams -> false,
        Long.MAX_VALUE);
  }

  @Test
  void aTermOfTwoToThe63IsNotEnacted() {
    Outcome o = ratify(List.of(supported(id(1), updateCommittee(TWO_TO_THE_63))));
    assertTrue(
        o.enactedIds().isEmpty(),
        "2^63 is past currentEpoch + committeeMaxTermLength when compared as a Word64");
    assertEquals(GovRelation.ROOT, o.enacted(), "the committee parent does not move");
    assertTrue(o.expiredIds().isEmpty(), "not expired: the action carries forward");
  }

  @Test
  void theLargestWord64TermIsNotEnacted() {
    Outcome o = ratify(List.of(supported(id(2), updateCommittee(WORD64_MAX))));
    assertTrue(o.enactedIds().isEmpty(), "2^64 - 1 is the furthest term there is");
    assertEquals(GovRelation.ROOT, o.enacted());
  }

  @Test
  void oneOversizedTermAmongValidOnesRefusesTheWholeUpdate() {
    Outcome o =
        ratify(
            List.of(
                supported(
                    id(3), updateCommittee(CURRENT_EPOCH + 1, TWO_TO_THE_63, CURRENT_EPOCH + 2))));
    assertTrue(o.enactedIds().isEmpty(), "withinMaxTermLength is `all` over the added members");
  }

  @Test
  void aRefusedTermDoesNotDelayTheRestOfThePass() {
    // UpdateCommittee is a delaying action only when it is enacted. Refused, it leaves rsDelayed
    // false, so the ParameterChange behind it is still judged and enacted in this pass.
    Outcome o =
        ratify(
            List.of(
                supported(id(4), updateCommittee(TWO_TO_THE_63)),
                supported(id(5), parameterChange())));
    assertEquals(List.of(id(5)), o.enactedIds(), "only the parameter change is enacted");
    assertEquals(Optional.empty(), o.enacted().committee(), "the committee parent stays at root");
    assertEquals(Optional.of(id(5)), o.enacted().pparams());
  }

  @Test
  void aTermAtExactlyTheBoundIsStillEnactedAndDelays() {
    // The valid neighbour: the bound is inclusive, and an enacted UpdateCommittee delays the pass.
    Outcome o =
        ratify(
            List.of(
                supported(id(6), updateCommittee(CURRENT_EPOCH + MAX_TERM)),
                supported(id(7), parameterChange())));
    assertEquals(List.of(id(6)), o.enactedIds(), "<= currentEpoch + committeeMaxTermLength");
    assertEquals(Optional.of(id(6)), o.enacted().committee());
    assertEquals(Optional.empty(), o.enacted().pparams(), "the parameter change is delayed");
  }

  @Test
  void aTermOneEpochPastTheBoundIsStillRefused() {
    Outcome o = ratify(List.of(supported(id(8), updateCommittee(CURRENT_EPOCH + MAX_TERM + 1))));
    assertTrue(o.enactedIds().isEmpty(), "the ordinary over-long term is refused as before");
  }
}
