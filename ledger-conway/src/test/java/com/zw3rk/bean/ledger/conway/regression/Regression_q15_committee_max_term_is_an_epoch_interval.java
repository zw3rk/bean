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
 * Regression for <b>Q15</b>: RATIFY read {@code committeeMaxTermLength} as any unsigned integer
 * below 2<sup>63</sup> and added it to the current epoch, so a value from 2<sup>32</sup> up widened
 * the bound an added committee member's term is held to.
 *
 * <p>Upstream (cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:375-381}; the same lines at {@code
 * cardano-ledger-conway-1.22.1.0}) bounds every added member by {@code addEpochInterval
 * currentEpoch committeeMaxTermLength}, where {@code committeeMaxTermLength = pp ^.
 * ppCommitteeMaxTermLengthL} is an {@code EpochInterval} ({@code Conway/PParams.hs:235} and {@code
 * :698} at the pin, {@code :233} and {@code :696} at the relays): a {@code Word32}, decoded with
 * {@code decodeWord32} ({@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/
 * DecCBOR.hs:669} at the pin, {@code :571} at the relays). A protocol-parameter set whose max term
 * is 2<sup>32</sup> or more does not exist there. Bean keeps the parameters as their CBOR array, so
 * it has to say what such a value means: it is no parameter, and, like a max term that cannot be
 * read at all, it enacts no committee update. Refusing one only delays a committee change; a
 * widened bound could seat a member the network never seated.
 */
final class Regression_q15_committee_max_term_is_an_epoch_interval {

  private static final long CURRENT_EPOCH = 500; // reCurrentEpoch
  private static final long WORD32_MAX = 0xFFFF_FFFFL;
  private static final long TWO_TO_THE_32 = 1L << 32;

  /** The positional index of {@code committeeMaxTermLength} (update key 28) in a PParams array. */
  private static final int COMMITTEE_MAX_TERM_LENGTH_INDEX = 25;

  private static byte[] f(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static GovActionId id(int b) {
    return new GovActionId(f(32, b), 0);
  }

  /** A 31-field Conway PParams array: idx i = uint i, idx 25 = {@code maxTerm}, PV 10. */
  private static byte[] pparams(long maxTerm) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(10).writeUInt(0);
      } else if (i == COMMITTEE_MAX_TERM_LENGTH_INDEX) {
        w.writeUInt(maxTerm);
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
        List.of(new Governance.CommitteeMember(Credential.keyHash(f(28, 0xC0)), memberExpiry)),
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

  private static Outcome ratify(long maxTerm, List<Proposal> ordered) {
    return RatifyLoop.ratify(
        ordered,
        pparams(maxTerm),
        GovRelation.ROOT,
        CURRENT_EPOCH,
        HEALTHY,
        x -> dvt(),
        x -> pvt(),
        unusedPParams -> false,
        Long.MAX_VALUE);
  }

  // ---- the defect ------------------------------------------------------------------------------

  @Test
  void aMaxTermOfTwoToThe32DoesNotWidenTheBound() {
    Outcome o =
        ratify(
            TWO_TO_THE_32,
            List.of(supported(id(1), updateCommittee(CURRENT_EPOCH + TWO_TO_THE_32))));
    assertTrue(
        o.enactedIds().isEmpty(),
        "a term of currentEpoch + 2^32 is inside no bound an EpochInterval can give");
    assertEquals(GovRelation.ROOT, o.enacted(), "the committee parent does not move");
    assertTrue(o.expiredIds().isEmpty(), "not expired: the action carries forward");
  }

  @Test
  void theLargestMaxTermALongHoldsDoesNotAdmitEveryTerm() {
    Outcome o = ratify(Long.MAX_VALUE, List.of(supported(id(2), updateCommittee(Long.MAX_VALUE))));
    assertTrue(o.enactedIds().isEmpty(), "2^63 - 1 saturated the bound to every term before");
    assertEquals(GovRelation.ROOT, o.enacted());
  }

  /** A max term that is no parameter bounds nothing, so it seats nobody, however short the term. */
  @Test
  void underSuchAMaxTermNoCommitteeUpdateIsEnacted() {
    Outcome o =
        ratify(TWO_TO_THE_32, List.of(supported(id(3), updateCommittee(CURRENT_EPOCH + 1))));
    assertTrue(o.enactedIds().isEmpty(), "like a max term that cannot be read at all");
  }

  @Test
  void theRefusedUpdateDoesNotDelayTheRestOfThePass() {
    // UpdateCommittee delays the pass only when it is enacted (rsDelayedL, Ratify.hs:348).
    Outcome o =
        ratify(
            TWO_TO_THE_32,
            List.of(
                supported(id(4), updateCommittee(CURRENT_EPOCH + TWO_TO_THE_32)),
                supported(id(5), parameterChange())));
    assertEquals(List.of(id(5)), o.enactedIds(), "only the parameter change is enacted");
    assertEquals(Optional.empty(), o.enacted().committee(), "the committee parent stays at root");
  }

  // ---- the valid neighbours --------------------------------------------------------------------

  /** The largest {@code EpochInterval} is a parameter: its bound is inclusive, as any other. */
  @Test
  void theLargestEpochIntervalStillBoundsInclusively() {
    Outcome at =
        ratify(WORD32_MAX, List.of(supported(id(6), updateCommittee(CURRENT_EPOCH + WORD32_MAX))));
    assertEquals(List.of(id(6)), at.enactedIds(), "<= currentEpoch + (2^32 - 1)");
    assertEquals(Optional.of(id(6)), at.enacted().committee());

    Outcome past =
        ratify(
            WORD32_MAX, List.of(supported(id(7), updateCommittee(CURRENT_EPOCH + TWO_TO_THE_32))));
    assertTrue(past.enactedIds().isEmpty(), "one epoch past it");
  }

  /** Mainnet's value: nothing changes for a real parameter set. */
  @Test
  void anOrdinaryMaxTermBoundsAsBefore() {
    Outcome at = ratify(146, List.of(supported(id(8), updateCommittee(CURRENT_EPOCH + 146))));
    assertEquals(List.of(id(8)), at.enactedIds());
    Outcome past = ratify(146, List.of(supported(id(9), updateCommittee(CURRENT_EPOCH + 147))));
    assertTrue(past.enactedIds().isEmpty());
  }
}
