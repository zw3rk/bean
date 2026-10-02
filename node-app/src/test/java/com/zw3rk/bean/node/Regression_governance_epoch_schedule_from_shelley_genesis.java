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
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.FullNodeMain.GovernanceWiring;
import com.zw3rk.bean.node.genesis.ConwayGenesis;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * <b>WS90.</b> {@code GovernanceBoot.buildGovernance}'s {@code govEpochs} must come from the
 * shelley-genesis on a snapshot-less (from-genesis) boot, exactly like the follow path's own
 * schedule ({@link FullNodeMain#followEpochSchedule}, pinned by {@link
 * Regression_follow_epoch_schedule_from_shelley_genesis} for the 2026-08-07 magic-164 respin).
 *
 * <p>{@code buildGovernance} read {@code final EpochSchedule govEpochs =
 * EpochSchedule.forNetwork(network)} unconditionally (GovernanceBoot.java:645) — the same stale
 * per-magic table whose {@code leios} entry hard-codes {@code epochLength 86400}, even though
 * {@code shelleyGenesis} (the real, respun 21600-slot genesis) is already a parameter in scope and
 * used two lines later for the genesis pparams. Measured on the real magic-164 chain (WS72/WS86
 * offline data): {@code RatifyMonitor}'s own boundary ticks 4x slower than σ's (86400 vs 21600), so
 * its 2-slot pulser-freeze cache is overwritten by σ's faster-paced {@code
 * LedgerStateTracker.advanceEpochTo -> enactedIdsForEpoch -> candidateForEpoch} calls between every
 * one of {@code RatifyMonitor.applyBlock}'s own (4x rarer) boundary checks — so {@code
 * missingPriorPulser} is permanently true from the second monitored boundary on and "RATIFY-monitor
 * epoch N: no pulser frozen for N-1; enacting nothing" never stops (reports/WS90.md).
 */
final class Regression_governance_epoch_schedule_from_shelley_genesis {

  private static final long RESPUN_EPOCH_LENGTH = 21_600L;
  private static final long STALE_TABLE_EPOCH_LENGTH = 86_400L;

  /** A magic-164-shaped shelley-genesis carrying the given {@code epochLength}. */
  private static ShelleyGenesis genesisWithEpochLength(long epochLength) {
    Ratio zero = new Ratio(BigInteger.ZERO, BigInteger.ONE);
    return new ShelleyGenesis(
        164L,
        "Testnet",
        epochLength,
        1L,
        0.05,
        2_160L,
        129_600L,
        62L,
        5L,
        45_000_000_000_000_000L,
        "2026-08-07T00:00:00Z",
        10,
        0,
        0.0,
        zero,
        zero,
        zero,
        500L,
        Map.of(),
        Map.of());
  }

  /**
   * Ratify-capable: a committee + both voting-threshold groups, so {@code buildGovernance} arms.
   */
  private static ConwayGenesis conwayGenesis() {
    return ConwayGenesis.parse(
        """
        {
          "poolVotingThresholds": {
            "motionNoConfidence": 0, "committeeNormal": 0, "committeeNoConfidence": 0,
            "hardForkInitiation": 0, "ppSecurityGroup": 0
          },
          "dRepVotingThresholds": {
            "motionNoConfidence": 0, "committeeNormal": 0, "committeeNoConfidence": 0,
            "updateToConstitution": 0, "hardForkInitiation": 0, "ppNetworkGroup": 0,
            "ppEconomicGroup": 0, "ppTechnicalGroup": 0, "ppGovGroup": 0,
            "treasuryWithdrawal": 0
          },
          "committeeMinSize": 1,
          "committeeMaxTermLength": 1000,
          "govActionLifetime": 100,
          "govActionDeposit": 100000000000,
          "dRepDeposit": 2000000,
          "dRepActivity": 100,
          "committee": {
            "members": { "keyHash-%s": 1000 },
            "threshold": { "numerator": 1, "denominator": 1 }
          }
        }
        """
            .formatted(HexFormat.of().formatHex(new byte[28])));
  }

  /**
   * (−) The from-genesis arm's {@code govEpochs} must track the genesis's real epochLength (21600,
   * the respun magic-164 value), not {@code EpochSchedule.forNetwork("leios")}'s stale 86400.
   */
  @Test
  void aFromGenesisBootTakesGovEpochsFromTheRespunGenesis() {
    GovernanceWiring wiring =
        FullNodeMain.buildGovernance(
            null, // from genesis: no snapshot
            null,
            "leios",
            null,
            false,
            new Ws56GenesisChainFixtures.InertUtxo(),
            Optional.empty(),
            null,
            null,
            () -> 0L,
            Optional.of(conwayGenesis()),
            Optional.of(genesisWithEpochLength(RESPUN_EPOCH_LENGTH)));

    assertEquals(
        RESPUN_EPOCH_LENGTH,
        wiring.govEpochs().shelleyEpochLength(),
        "RatifyMonitor's own epoch schedule must be the respun genesis's 21600, not the stale"
            + " EpochSchedule.forNetwork(\"leios\") table entry — the same bug"
            + " Regression_follow_epoch_schedule_from_shelley_genesis already pinned for the"
            + " header-validator follow path");
    assertNotEquals(
        STALE_TABLE_EPOCH_LENGTH,
        wiring.govEpochs().shelleyEpochLength(),
        "86400 is the stale per-magic table value that makes RatifyMonitor tick 4x slower than"
            + " sigma on this chain");
    assertEquals(
        EpochSchedule.fromGenesis(RESPUN_EPOCH_LENGTH),
        wiring.govEpochs(),
        "...and the whole schedule is the from-genesis shape, the same one"
            + " FullNodeMain.followEpochSchedule and LedgerStateTracker's own seed already use");
  }

  /** The schedule tracks the genesis rather than returning a constant. */
  @Test
  void theScheduleTracksTheGenesisRatherThanAConstant() {
    GovernanceWiring wiring =
        FullNodeMain.buildGovernance(
            null,
            null,
            "leios",
            null,
            false,
            new Ws56GenesisChainFixtures.InertUtxo(),
            Optional.empty(),
            null,
            null,
            () -> 0L,
            Optional.of(conwayGenesis()),
            Optional.of(genesisWithEpochLength(432_000L)));

    assertEquals(
        432_000L,
        wiring.govEpochs().shelleyEpochLength(),
        "a genesis declaring 432000 yields 432000 — buildGovernance must follow the genesis, not"
            + " a constant");
  }

  /**
   * A non-from-genesis boot (a snapshot present, even one this test never decodes because {@code
   * snapshotQueryState} is null) keeps the per-magic table, Byron prefix and all — the guard is an
   * AND, not an OR, matching {@link FullNodeMain#followEpochSchedule}'s own fallback branch.
   */
  @Test
  void aSnapshotBootKeepsThePerMagicSchedule() {
    GovernanceWiring wiring =
        FullNodeMain.buildGovernance(
            new byte[0], // present -> not a from-genesis boot; never decoded (snapshotQueryState
            // is null, so govSeed short-circuits to null without touching these bytes)
            null,
            "preprod",
            null,
            false,
            new Ws56GenesisChainFixtures.InertUtxo(),
            Optional.empty(),
            null,
            null,
            () -> 0L,
            Optional.empty(), // no conway-genesis voting thresholds -> no RATIFY seed at all
            Optional.of(genesisWithEpochLength(RESPUN_EPOCH_LENGTH)));

    assertEquals(
        EpochSchedule.forNetwork("preprod"),
        wiring.govEpochs(),
        "without a conway-genesis seed to arm from-genesis RATIFY, govEpochs keeps the per-magic"
            + " anchor (preprod's 4-epoch Byron prefix, which fromGenesis cannot express)");
  }
}
