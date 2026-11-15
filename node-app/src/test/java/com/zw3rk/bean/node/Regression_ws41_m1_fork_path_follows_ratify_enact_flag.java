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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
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
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * WS38 M1: {@code GovernanceBoot.buildRatifyMonitor} must wire {@code
 * blockValidator.followFrozenPulser} to the SAME source the live tip follows — gated on {@code
 * -Dcardano.bean.ratify.enact}, not called unconditionally. Before the fix, a fork block past the
 * live tip was always judged under the monitor's best-effort candidate, even with the flag off
 * (monitor-only, shipped default), while the live tip's served pparams stayed on the floor (the
 * enact sink is a no-op without the flag) — the fork and forward paths could then reach different
 * verdicts on the same block, or refuse a network fork the floor would have accepted.
 *
 * <p>The fixture: one {@code ParameterChange} tabled with ALL voting thresholds zero and a healthy
 * (but not elected) committee, so it is vacuously ratified at the very first monitored boundary
 * without needing any votes, stake or DReps — isolating the wiring gate from the tally itself
 * (already covered elsewhere).
 */
final class Regression_ws41_m1_fork_path_follows_ratify_enact_flag {

  private static final String PROPERTY = "cardano.bean.ratify.enact";
  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  private static final long BOOTSTRAP = 4;
  private static final long E = BOOTSTRAP + 1; // firstEpoch
  private static final int MAJOR = 10;
  private static final long OLD_DEPOSIT = 200;
  private static final long NEW_DEPOSIT = 100;

  /**
   * (+) With the flag ON, the fork path reads the monitor's candidate, like the enact sink does.
   */
  @Test
  void withRatifyEnactOnTheForkPathFollowsTheFrozenPulser() {
    BlockValidator bv = run(true);
    assertTrue(bv.ratifyEnact());
    Optional<ProtocolParams> params = bv.protocolParamsForEpoch(E + 1);
    assertTrue(params.isPresent(), "the frozen pulser must be wired when the flag is on");
    assertEquals(
        NEW_DEPOSIT,
        params.orElseThrow().govActionDeposit(),
        "E+1 is judged under the candidate the monitor enacted at E");
  }

  /**
   * (-) With the flag OFF (the shipped default), the fork path must NOT read the monitor's
   * candidate — it stays on the same floor the live tip (whose enact sink is a no-op) is on.
   */
  @Test
  void withRatifyEnactOffTheForkPathStaysOnTheFloorLikeTheLiveTip() {
    BlockValidator bv = run(false);
    assertFalse(bv.ratifyEnact());
    Optional<ProtocolParams> params = bv.protocolParamsForEpoch(E + 1);
    assertTrue(
        params.isPresent(),
        "unwired, this falls through to the recorded floor, not STATE_UNAVAILABLE");
    assertEquals(
        OLD_DEPOSIT,
        params.orElseThrow().govActionDeposit(),
        "the fork path must not pick up the monitor's candidate while the flag is off — the live"
            + " tip does not either (the enact sink is a no-op), so both must agree on the floor");
  }

  /**
   * Build the wiring for one setting of the flag, apply the enacting block, return the validator.
   */
  private static BlockValidator run(boolean ratifyEnact) {
    String previous = System.getProperty(PROPERTY);
    try {
      System.setProperty(PROPERTY, Boolean.toString(ratifyEnact));

      GovState gov = GovState.seeded(Map.of(proposalId(), procedure(depositChange())), Map.of());
      GovernanceTracker governanceTracker = new GovernanceTracker(gov, VoteDelegationState.EMPTY);
      LedgerStateTracker ledgerStateTracker = new LedgerStateTracker();

      BlockValidator blockValidator =
          new BlockValidator(new HashMap<>(), govDeposit(OLD_DEPOSIT), 0, true);
      blockValidator.setEnactedProtocolMajor(() -> MAJOR);

      GovernanceBoot.RatifySeed seed =
          new GovernanceBoot.RatifySeed(
              EPOCHS,
              BOOTSTRAP,
              GovRelation.ROOT,
              () -> pparams(MAJOR, OLD_DEPOSIT),
              bestEffortInputs(),
              pp -> {
                /* adoptCandidatePParams: nothing else consumes it in this fixture */
              },
              "test",
              (g, o) -> {
                /* adoptOutcome: nothing else consumes it in this fixture */
              });

      // C5-PP B1: a snapshot boot has served pparams; the monitor's array is the live tip's
      // parameter source only there (from genesis the follower is, and the fork path keeps the
      // major-only wiring: Regression_c5pp_from_genesis_crossing_block_network_params).
      RatifyMonitor monitor =
          GovernanceBoot.buildRatifyMonitor(
              seed, governanceTracker, ledgerStateTracker, servedSnapshot(), blockValidator, null);
      monitor.applyBlock(point(E), new byte[0]);
      return blockValidator;
    } finally {
      if (previous == null) {
        System.clearProperty(PROPERTY);
      } else {
        System.setProperty(PROPERTY, previous);
      }
    }
  }

  /** A snapshot boot's served state carrying the fixture's pparams (SnapshotBootFixture's shape). */
  private static com.zw3rk.bean.node.localclient.SnapshotNodeQueryState servedSnapshot() {
    try {
      java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("ws41-served");
      java.nio.file.Path state = dir.resolve("state");
      SnapshotBootFixture.writeState(state);
      var served =
          new com.zw3rk.bean.node.localclient.SnapshotNodeQueryState(
              java.nio.file.Files.readAllBytes(state), null);
      served.enact(pparams(MAJOR, OLD_DEPOSIT));
      return served;
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  private static java.util.function.LongFunction<Inputs> bestEffortInputs() {
    return epoch ->
        new Inputs(
            new DRepStakeDistribution(Map.of()),
            cred -> false,
            List.of(),
            0L,
            // healthy=true: RatifyThresholds.committeeGate returns NoVotingThreshold (auto-reject)
            // for an unhealthy, non-bootstrap committee regardless of the threshold value — this
            // fixture needs the proposal to actually enact, not just to clear a zero threshold.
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
   * ratified with no votes, no stake and no committee — isolating the M1 wiring gate from the tally
   * mechanics (covered by other regressions).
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
