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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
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
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;

/**
 * WS59 item 3. With {@code -Dcardano.bean.ratify.enact} on, the enact sink writes each boundary's
 * candidate pparams into the served state ({@code SnapshotNodeQueryState}), the block validator and
 * the mempool. WS58 made {@code RatifyMonitor.rollbackTo} restore its OWN relation, committee and
 * from-genesis parameter holder across a rolled-back boundary — but those three consensus-visible
 * consumers sit OUTSIDE the {@code BlockSink} composite (σ's own undo-log already reverts its
 * internal state when the composite's rollback reaches it, which is why {@code
 * stageEnactedRewardParams} is deliberately NOT re-run here), so nothing put them back: a rollback
 * across the boundary that applied a candidate left them on the POST-boundary values even after a
 * DIFFERENT branch (which never enacted that candidate) replaced it.
 *
 * <p>The fixture constructs {@link RatifyMonitor} directly (as {@code
 * Regression_ws41_m1_fork_path_follows_ratify_enact_flag} and {@code
 * Regression_ws49_trust_resume_serves_the_latest_enacted_pparams} do), wiring ONE sink — modelled
 * on {@code GovernanceBoot}'s {@code consensusParamsSink} — as both the forward {@code enact}
 * consumer and, via {@link RatifyMonitor#trackConsensusParams}, the rollback consumer, so the two
 * can never disagree about what "apply this array for this epoch" means. A {@code served[]}
 * one-element array stands in for {@code SnapshotNodeQueryState} (as WS49's fixture also does).
 */
final class Regression_ws59_enact_sink_reverts_on_rollback_across_a_boundary {

  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  private static final long BOOTSTRAP = 4;
  private static final long E = BOOTSTRAP + 1; // firstEpoch
  private static final int MAJOR = 10;
  private static final long OLD_DEPOSIT = 200;
  private static final long NEW_DEPOSIT = 100;

  @Test
  void aRollbackAcrossTheBoundaryRevertsServedAndValidatorPparams() {
    Harness rolled = new Harness();
    rolled.gov = GovState.seeded(Map.of(proposalId(), procedure(depositChange())), Map.of());
    rolled.monitor.applyBlock(point(E), new byte[0]); // P1 enacts NEW_DEPOSIT entering E
    assertEquals(
        NEW_DEPOSIT,
        SnapshotLoader.protocolParamsFromArray(rolled.served[0]).govActionDeposit(),
        "fixture: P1 enacted");

    rolled.monitor.rollbackTo(point(BOOTSTRAP)); // back to before the boundary
    rolled.gov = GovState.EMPTY; // the replacement branch never tabled P1
    rolled.monitor.applyBlock(point(E), new byte[0]); // re-cross E: nothing enacts this time

    Harness clean = new Harness();
    clean.gov = GovState.EMPTY;
    clean.monitor.applyBlock(point(E), new byte[0]); // a node that only ever saw this branch

    assertArrayEquals(clean.served[0], rolled.served[0], "served pparams (N2C GetCurrentPParams)");
    assertEquals(
        OLD_DEPOSIT,
        SnapshotLoader.protocolParamsFromArray(rolled.served[0]).govActionDeposit(),
        "reverted to the pre-boundary deposit, not stuck at P1's");
    assertEquals(
        clean.validator.protocolParamsForEpoch(E).orElseThrow().govActionDeposit(),
        rolled.validator.protocolParamsForEpoch(E).orElseThrow().govActionDeposit(),
        "validator pparams");
  }

  /**
   * The live pair as {@code GovernanceBoot.buildRatifyMonitor} wires it, minus the boot scaffold.
   */
  private static final class Harness {
    final byte[][] served = {pparams(MAJOR, OLD_DEPOSIT)};
    final Mempool mempool = new Mempool(new HashMap<>(), govDeposit(OLD_DEPOSIT), -1, 1 << 20);
    final BlockValidator validator =
        new BlockValidator(new HashMap<>(), govDeposit(OLD_DEPOSIT), 0, true);
    final RatifyMonitor monitor;
    GovState gov = GovState.EMPTY;

    Harness() {
      validator.setEnactedProtocolMajor(() -> MAJOR);
      // Modelled on GovernanceBoot's consensusParamsSink: the same call, forward or on rollback,
      // means the same thing to all three consumers.
      BiConsumer<Long, byte[]> consensusParamsSink =
          (effectiveEpoch, pp) -> {
            ProtocolParams en = SnapshotLoader.protocolParamsFromArray(pp);
            validator.refreshProtocolParams(effectiveEpoch, en, MAJOR);
            mempool.setProtocolParamsAndMajor(en, MAJOR);
            served[0] = pp;
          };
      monitor =
          RatifyMonitor.pointAware(
              EPOCHS,
              BOOTSTRAP,
              GovRelation.ROOT,
              () -> gov,
              () -> VoteDelegationState.EMPTY,
              c -> 0L,
              Map::of,
              () -> served[0],
              epoch -> bestEffortInputs(),
              consensusParamsSink);
      monitor.trackConsensusParams(consensusParamsSink);
    }
  }

  private static Inputs bestEffortInputs() {
    return new Inputs(
        new DRepStakeDistribution(Map.of()),
        cred -> false,
        List.of(),
        0L,
        new CommitteeState(List.of(), Ratio.ZERO, false, true),
        id -> 1_000_000L,
        GovernanceEnactment.UNBOUNDED_TREASURY);
  }

  private static GovAction depositChange() {
    byte[] update =
        new CborWriter().writeMapHeader(1).writeUInt(30).writeUInt(NEW_DEPOSIT).toByteArray();
    return new Governance.GovAction.ParameterChange(Optional.empty(), update, Optional.empty());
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
    return new LedgerPoint(
        EPOCHS.shelleyFirstSlot()
            + (epoch - EPOCHS.shelleyFirstEpoch()) * EPOCHS.shelleyEpochLength(),
        new byte[32]);
  }

  private static ProtocolParams govDeposit(long deposit) {
    return new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, deposit);
  }

  /**
   * Conway PParams, 31 fields, ALL voting thresholds ZERO so the tabled proposal is vacuously
   * ratified (mirrors {@code Regression_ws41_m1_fork_path_follows_ratify_enact_flag}).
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
