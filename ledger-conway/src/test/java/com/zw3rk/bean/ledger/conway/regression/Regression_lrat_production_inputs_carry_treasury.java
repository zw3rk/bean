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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.DelegationCerts.TxDelegations;
import com.zw3rk.bean.ledger.conway.DelegationCerts.VoteDelegation;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.TxGovernance;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LiveRatifyInputs;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * <b>L-RAT</b> — the treasury bound that RATIFY enforces must reach RATIFY from <b>production</b>
 * inputs, not only from a test that calls {@link RatifyLoop#ratify} with an explicit number.
 *
 * <p>{@code RatifyLoop.withdrawalCanWithdraw} is real and {@code
 * Regression_def07_treasury_withdrawal_bounds} pins it — but that regression drives {@code
 * RatifyLoop.ratify(..., treasury)} directly and never builds a production {@link Inputs}. Every
 * production builder ({@link LiveRatifyInputs#assemble}, {@link
 * SnapshotGovStateLoader#buildInputs}, and {@code LedgerAccountingGovernanceState.inputs}) used the
 * 6-argument {@code Inputs} convenience constructor, which defaulted {@code treasury} to {@code
 * Long.MAX_VALUE}. With that default the bound is {@code total <= Long.MAX_VALUE} — vacuously true
 * — so <b>any</b> treasury withdrawal that clears its voting thresholds was enacted on the live
 * path, however far it exceeded the actual pot.
 *
 * <p>These tests build the inputs the way production does and assert the bound survives the trip.
 */
class Regression_lrat_production_inputs_carry_treasury {

  private static final long TREASURY = 1_000_000_000L;
  private static final byte[] DREP = f28(0xD1);
  private static final byte[] POOL = f28(0xB1);
  private static final byte[] CC_HOT = f28(0xC1);

  // ---- (−) a withdrawal larger than the treasury must not be enacted --------------------------

  @Test
  void liveRatifyInputsRefuseAWithdrawalLargerThanTheTreasury() {
    GovActionId id = new GovActionId(f32(0x01), 0);
    RatifyLoop.Outcome out = enact(govWithWithdrawals(Map.of(id, TREASURY + 1)), liveInputs(TREASURY));

    assertFalse(
        out.enactedIds().contains(id),
        "a withdrawal of treasury+1 must not ratify — the live Inputs must carry the real pot,"
            + " not Long.MAX_VALUE");
    assertFalse(out.expiredIds().contains(id), "an unexpired withdrawal stalls, it does not expire");
  }

  @Test
  void snapshotInputsRefuseAWithdrawalLargerThanTheTreasury() {
    GovActionId id = new GovActionId(f32(0x01), 0);
    RatifyLoop.Outcome out =
        enact(govWithWithdrawals(Map.of(id, TREASURY + 1)), snapshotInputs(TREASURY));

    assertFalse(
        out.enactedIds().contains(id),
        "the snapshot-seeded Inputs must carry the snapshot's treasury pot");
  }

  // ---- (+) the inclusive bound, and the cumulative decrement, both survive the trip ------------

  @Test
  void liveRatifyInputsEnactAWithdrawalEqualToTheTreasury() {
    GovActionId id = new GovActionId(f32(0x01), 0);
    RatifyLoop.Outcome out = enact(govWithWithdrawals(Map.of(id, TREASURY)), liveInputs(TREASURY));

    assertTrue(
        out.enactedIds().contains(id),
        "RUL-72 is inclusive: an exact-drain withdrawal ratifies. Without this the (−) cases above"
            + " would also pass on an inputs builder that simply refused every withdrawal");
  }

  @Test
  void liveRatifyInputsStallTheSecondWithdrawalThatExceedsTheRemainingTreasury() {
    GovActionId first = new GovActionId(f32(0x01), 0);
    GovActionId second = new GovActionId(f32(0x02), 0);
    // 600m + 600m against a 1e9 pot: the first fits, the second exceeds what is left.
    Map<GovActionId, Long> both = new LinkedHashMap<>();
    both.put(first, 600_000_000L);
    both.put(second, 600_000_000L);

    RatifyLoop.Outcome out = enact(govWithWithdrawals(both), liveInputs(TREASURY));

    assertEquals(
        List.of(first),
        out.enactedIds(),
        "the treasury decrements within the boundary, so only the first withdrawal fits");
  }

  // ---- production input builders, called exactly as production calls them ----------------------

  /** {@link LiveRatifyInputs#assemble} — the live path (RatifyMonitor, GenesisStakingReplay). */
  private static Inputs liveInputs(long treasury) {
    Credential staker = Credential.keyHash(f28(0x51));
    Credential drep = Credential.keyHash(DREP);
    // The DRep must be REGISTERED, or DRepStakeDistribution drops the stake behind it and the
    // DRep tally can never reach its threshold (LiveRatifyInputsTest pins that behaviour).
    VoteDelegationState delegationState =
        VoteDelegationState.EMPTY
            .applyTx(new TxDelegations(List.of(), List.of(drep), List.of()))
            .applyTx(
                new TxDelegations(
                    List.of(new VoteDelegation(staker, new DRep.Credentialed(drep))),
                    List.of(),
                    List.of()));
    return LiveRatifyInputs.assemble(
        delegationState,
        credential -> 1_000L,
        Map.of(Credential.keyHash(POOL), 1_000L),
        credential -> false,
        committee(),
        actionId -> 1_000L,
        treasury);
  }

  /** {@link SnapshotGovStateLoader#buildInputs} — the bootstrap path (GovernanceEnactor). */
  private static Inputs snapshotInputs(long treasury) {
    SnapshotGovState seed =
        new SnapshotGovState(
            GovState.EMPTY,
            Map.of(Credential.keyHash(CC_HOT), 1_000L),
            Ratio.of(1, 2),
            Map.of(),
            List.of(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
            new DRepStakeDistribution(
                Map.of(new DRep.Credentialed(Credential.keyHash(DREP)), 1_000L)),
            Map.of(Credential.keyHash(DREP), 1_000_000L),
            Map.of(Credential.keyHash(POOL), 1_000L));
    return SnapshotGovStateLoader.buildInputs(
        seed,
        Map.of(Credential.keyHash(CC_HOT), Optional.of(Credential.keyHash(CC_HOT))),
        100L,
        1L,
        treasury);
  }

  private static CommitteeState committee() {
    return new CommitteeState(
        List.of(new CommitteeMember(Optional.of(Credential.keyHash(CC_HOT)), true)),
        Ratio.of(1, 2),
        true,
        true);
  }

  // ---- fixtures --------------------------------------------------------------------------------

  /** Table each withdrawal and vote it Yes by the DRep, the SPO and the committee member. */
  private static GovState govWithWithdrawals(Map<GovActionId, Long> withdrawals) {
    GovState gov = GovState.EMPTY;
    for (Map.Entry<GovActionId, Long> w : withdrawals.entrySet()) {
      GovActionId id = w.getKey();
      GovAction action =
          new GovAction.TreasuryWithdrawals(List.of(f29(0xE0)), w.getValue());
      gov =
          gov.applyTx(
                  id.txId(),
                  new TxGovernance(List.of(new ProposalProcedure(0L, f28(0xE0), action)), Map.of()))
              .applyTx(
                  voteTxId(id),
                  new TxGovernance(
                      List.of(),
                      Map.of(
                          new Voter(Role.DREP_KEY, DREP), Map.of(id, Vote.YES),
                          new Voter(Role.POOL_KEY, POOL), Map.of(id, Vote.YES),
                          new Voter(Role.CC_HOT_KEY, CC_HOT), Map.of(id, Vote.YES))));
    }
    return gov;
  }

  private static RatifyLoop.Outcome enact(GovState gov, Inputs inputs) {
    return GovernanceEnactment.enactForEpoch(gov, pparams(), GovRelation.ROOT, 100L, inputs);
  }

  private static byte[] voteTxId(GovActionId id) {
    byte[] voteTx = id.txId().clone();
    voteTx[31] = (byte) 0xFF;
    return voteTx;
  }

  /** A 31-field Conway pparams array with PV 10 and half thresholds (mirrors the DEF-07 fixture). */
  private static byte[] pparams() {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(10).writeUInt(0);
      } else if (i == 22) {
        writeRatios(w, 5); // pool_voting_thresholds
      } else if (i == 23) {
        writeRatios(w, 10); // drep_voting_thresholds
      } else {
        w.writeUInt(0);
      }
    }
    return w.toByteArray();
  }

  private static void writeRatios(CborWriter w, int count) {
    w.writeArrayHeader(count);
    for (int i = 0; i < count; i++) {
      w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
    }
  }

  private static byte[] f32(int b) {
    return filled(32, b);
  }

  private static byte[] f28(int b) {
    return filled(28, b);
  }

  private static byte[] f29(int b) {
    return filled(29, b);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
