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
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>L-TERM</b> — RATIFY assumed {@code validCommitteeTerm} true, so an {@code
 * UpdateCommittee} seating a member beyond {@code committeeMaxTermLength} could be enacted.
 *
 * <p>Upstream (cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/Ratify.hs:336-340, 369-380}):
 *
 * <pre>{@code
 * if prevActionAsExpected gas ensPrevGovActionIds
 *   && validCommitteeTerm govAction ensCurPParams reCurrentEpoch
 *   && not rsDelayed && withdrawalCanWithdraw govAction ensTreasury && acceptedByEveryone env st gas
 * ...
 * validCommitteeTerm govAction pp currentEpoch = case govAction of
 *   UpdateCommittee _ _ newMembers _ -> withinMaxTermLength newMembers
 *   _ -> True
 *   where committeeMaxTermLength = pp ^. ppCommitteeMaxTermLengthL
 *         withinMaxTermLength = all (<= addEpochInterval currentEpoch committeeMaxTermLength)
 * }</pre>
 *
 * The bound is inclusive, it is read from the <em>evolving</em> enact-state pparams ({@code
 * ensCurPParams}), and the epoch is {@code reCurrentEpoch} — the one RatifyLoop already receives.
 */
final class Regression_l_term_valid_committee_term {

  private static final long CURRENT_EPOCH = 100; // reCurrentEpoch
  private static final long MAX_TERM = 25; // pparams idx 25 below

  private static byte[] f(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static GovActionId id(int b) {
    return new GovActionId(f(32, b), 0);
  }

  /** A 31-field Conway PParams array: idx i = uint i (so committeeMaxTermLength = 25), PV 10. */
  private static byte[] pparams() {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(10).writeUInt(0);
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

  private static GovAction updateCommittee(long memberExpiry) {
    return new GovAction.UpdateCommittee(
        Optional.empty(),
        List.of(),
        List.of(new Governance.CommitteeMember(Credential.keyHash(f(28, 0xC7)), memberExpiry)),
        new Governance.UnitInterval(BigInteger.ONE, BigInteger.TWO));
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
  void memberBeyondMaxTermIsNotEnacted() {
    Outcome o = ratify(List.of(supported(id(1), updateCommittee(CURRENT_EPOCH + MAX_TERM + 1))));
    assertTrue(
        o.enactedIds().isEmpty(),
        "a member expiring at currentEpoch + committeeMaxTermLength + 1 fails validCommitteeTerm");
    assertTrue(o.expiredIds().isEmpty(), "not yet expired: the action carries forward");
  }

  @Test
  void memberAtExactlyMaxTermIsEnacted() {
    Outcome o = ratify(List.of(supported(id(2), updateCommittee(CURRENT_EPOCH + MAX_TERM))));
    assertEquals(List.of(id(2)), o.enactedIds(), "the bound is inclusive (<=)");
  }

  @Test
  void aSameEpochParameterChangeLoweringMaxTermIsHonoured() {
    // A non-delaying ParameterChange enacted first sets committeeMaxTermLength (update key 28 ->
    // idx 25) to 10; the UpdateCommittee after it is judged against the EVOLVED pparams, so a term
    // that was valid under 25 is now too long.
    byte[] lowerMaxTerm =
        new CborWriter().writeMapHeader(1).writeUInt(28).writeUInt(10).toByteArray();
    Proposal pc =
        supported(
            id(3), new GovAction.ParameterChange(Optional.empty(), lowerMaxTerm, Optional.empty()));
    Proposal uc = supported(id(4), updateCommittee(CURRENT_EPOCH + MAX_TERM));
    Outcome o = ratify(List.of(pc, uc));
    assertEquals(
        List.of(id(3)),
        o.enactedIds(),
        "the parameter change enacts; the committee update now exceeds the lowered max term");
  }

  @Test
  void anUpdateCommitteeThatAddsNobodyIsUnaffected() {
    Outcome o =
        ratify(
            List.of(
                supported(
                    id(5),
                    new GovAction.UpdateCommittee(
                        Optional.empty(),
                        List.of(Credential.keyHash(f(28, 0xC8))),
                        List.of(),
                        new Governance.UnitInterval(BigInteger.ONE, BigInteger.TWO)))));
    assertEquals(List.of(id(5)), o.enactedIds(), "all over an empty member set is True upstream");
  }
}
