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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.node.RatifyMonitor;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.ToLongFunction;
import org.junit.jupiter.api.Test;

/**
 * WS38 H1 / WS41: a tally exception at boundary E must cost at most E's own enactment, not every
 * later boundary. {@code candidateForEpoch} now stores E's pre-block capture (unpruned) BEFORE
 * tallying the previous boundary's pulser, so a throw inside the tally leaves {@code freeze(E)} in
 * place for E+1 to consume — instead of leaving it missing, which used to make {@code
 * missingPriorPulser} true forever after (WS38 H1).
 *
 * <p>The trigger is a single tabled proposal whose {@code expiresAfter} lookup throws exactly once
 * — on the SECOND read, which is the tally that consumes the pulser this monitor itself just froze
 * at boundary E (the first read is E's own boundary, which has no earlier pulser and so tallies its
 * own freshly captured basis). Both reads share the same {@link Inputs} object because the proposal
 * is never enacted (zero-threshold pparams still require a vote majority the fixture never casts —
 * no, see below: it does not need to enact for this fixture; it only needs to stay tabled), so the
 * same {@code GovActionId} is read from the same frozen pulser at both boundaries.
 */
final class Regression_ratify_tally_throw_bounds_one_boundary {

  private static final EpochSchedule EPOCHS = EpochSchedule.forNetwork("preview");
  private static final long BOOTSTRAP = 1000;
  private static final long E = BOOTSTRAP + 1; // firstEpoch: this monitor's first boundary
  private static final long E1 = E + 1;
  private static final long E2 = E + 2;

  /**
   * (+) Boundary E's tally throws once. E's own capture is still stored (unpruned), so E+1 is NOT
   * {@code missingPriorPulser} and tallies normally, and E+2 after it does too — the exception
   * costs exactly one boundary's enactment, not every later one.
   */
  @Test
  void aTallyExceptionAtOneBoundaryDoesNotCascade() {
    int[] expiresAfterCalls = {0};
    ToLongFunction<GovActionId> expiresAfter =
        id -> {
          int n = ++expiresAfterCalls[0];
          if (n == 2) {
            // The SECOND read is E+1's tally, consuming the pulser E froze. Throwing here
            // reproduces "a boundary throws once inside enactForEpoch" (WS38 H1) without
            // corrupting the persisted pparams/gov bytes the fix must carry forward.
            throw new IllegalStateException("expiresAfter blew up on the second read");
          }
          return 1_000_000L;
        };

    int[] enactCalls = {0};
    RatifyMonitor m = monitor(expiresAfter, pp -> enactCalls[0]++);

    m.applyBlock(point(E), new byte[0]);
    assertEquals(0, m.skippedEnactments(), "E's own tally is the first, successful read");
    assertEquals(0, m.missingPulserEpochs());
    assertEquals(1, enactCalls[0], "E enacts normally");

    m.applyBlock(point(E1), new byte[0]);
    assertEquals(
        1,
        m.skippedEnactments(),
        "E+1's tally (the second expiresAfter read) throws — that boundary's enactment is lost");
    assertEquals(
        0,
        m.missingPulserEpochs(),
        "E's pre-block capture was stored BEFORE the throwing tally (H1 fix): E+1 is not"
            + " missingPriorPulser, so this is a skip, not a gap");
    assertEquals(1, enactCalls[0], "E+1 never reaches the enact callback");

    m.applyBlock(point(E2), new byte[0]);
    assertEquals(1, m.skippedEnactments(), "no new skip: E+1's own capture tallies fine");
    assertEquals(
        0,
        m.missingPulserEpochs(),
        "later boundaries continue normally — no permanent RATIFY-off cascade");
    assertEquals(2, enactCalls[0], "E+2 reaches the enact callback again");
  }

  private static RatifyMonitor monitor(
      ToLongFunction<GovActionId> expiresAfter, Consumer<byte[]> enact) {
    GovState gov = GovState.seeded(Map.of(proposalId(), procedure(depositChange())), Map.of());
    java.util.function.LongFunction<Inputs> bestEffortInputs =
        epoch ->
            new Inputs(
                new DRepStakeDistribution(Map.of()),
                cred -> false,
                List.of(),
                0L,
                new CommitteeState(List.of(), Ratio.ZERO, false, false),
                expiresAfter,
                GovernanceEnactment.UNBOUNDED_TREASURY);
    return new RatifyMonitor(
        EPOCHS,
        BOOTSTRAP,
        GovRelation.ROOT,
        () -> gov,
        () -> VoteDelegationState.EMPTY,
        (Credential c) -> 0L,
        Map::of,
        () -> pparams(10, 200),
        bestEffortInputs,
        enact);
  }

  private static GovAction depositChange() {
    byte[] update = new CborWriter().writeMapHeader(1).writeUInt(30).writeUInt(100).toByteArray();
    return new Governance.GovAction.ParameterChange(
        java.util.Optional.empty(), update, java.util.Optional.empty());
  }

  private static ProposalProcedure procedure(GovAction action) {
    return new ProposalProcedure(0, new byte[0], action);
  }

  private static GovActionId proposalId() {
    byte[] tx = new byte[32];
    tx[0] = 7;
    return new GovActionId(tx, 0);
  }

  private static LedgerPoint point(long epoch) {
    return new LedgerPoint(EPOCHS.firstSlotOf(epoch), new byte[32]);
  }

  /**
   * Conway PParams, 31 fields, ALL voting thresholds ZERO — a proposal with no votes at all is
   * still vacuously accepted (ratio 0 clears a 0 threshold), so this fixture needs no committee, no
   * DRep distribution and no SPO stake to matter for whether the proposal enacts; it only needs the
   * proposal to stay TABLED across boundaries so {@code expiresAfter} is read for it every time.
   */
  private static byte[] pparams(int major, long deposit) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    w.writeUInt(0); // 0 minFeeA
    w.writeUInt(0); // 1 minFeeB
    w.writeUInt(0); // 2 maxBlockBodySize
    w.writeUInt(0); // 3 maxTxSize
    w.writeUInt(0); // 4 maxBlockHeaderSize
    w.writeUInt(0); // 5 keyDeposit
    w.writeUInt(0); // 6 poolDeposit
    w.writeUInt(0); // 7 eMax
    w.writeUInt(0); // 8 nOpt
    zeroRational(w); // 9 a0
    zeroRational(w); // 10 rho
    zeroRational(w); // 11 tau
    w.writeArrayHeader(2).writeUInt(major).writeUInt(0); // 12 protocolVersion
    w.writeUInt(0); // 13 minPoolCost
    w.writeUInt(0); // 14 coinsPerUTxOByte
    w.writeMapHeader(0); // 15 costModels
    w.writeArrayHeader(2); // 16 prices
    zeroRational(w);
    zeroRational(w);
    w.writeArrayHeader(2).writeUInt(0).writeUInt(0); // 17 maxTxExUnits
    w.writeArrayHeader(2).writeUInt(0).writeUInt(0); // 18 maxBlockExUnits
    w.writeUInt(0); // 19 maxValSize
    w.writeUInt(0); // 20 collateralPercentage
    w.writeUInt(0); // 21 maxCollateralInputs
    zeroThresholds(w, 5); // 22 poolVotingThresholds
    zeroThresholds(w, 10); // 23 dRepVotingThresholds
    w.writeUInt(0); // 24 committeeMinSize
    w.writeUInt(0); // 25 committeeMaxTermLength
    w.writeUInt(0); // 26 govActionLifetime
    w.writeUInt(deposit); // 27 govActionDeposit
    w.writeUInt(0); // 28 dRepDeposit
    w.writeUInt(0); // 29 dRepActivity
    zeroRational(w); // 30 minFeeRefScriptCostPerByte
    return w.toByteArray();
  }

  private static void zeroThresholds(CborWriter w, int n) {
    w.writeArrayHeader(n);
    for (int i = 0; i < n; i++) {
      zeroRational(w);
    }
  }

  private static void zeroRational(CborWriter w) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(0).writeUInt(1);
  }
}
