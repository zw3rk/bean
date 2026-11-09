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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Four small replay-tool defects. ZD208: a fractional era-genesis scalar was truncated. ZD209: the
 * from-genesis gate was built with the pool deposit unknown, exempting pool registrations from
 * conservation. ZD210: the overlay schedule's epoch start assumed a slot-0 anchor, wrong on a
 * Byron-prefixed network. ZD211: a bean-could-not-evaluate vs chain-invalid agreement was counted
 * as a safe-direction divergence.
 */
final class Regression_zd208_209_210_211_replay_tools {

  // ── ZD208 ─────────────────────────────────────────────────────────────────────────────────────

  private static String conway(String committeeMinSize) {
    return "{ \"committeeMinSize\": "
        + committeeMinSize
        + ", \"committeeMaxTermLength\": 146, \"govActionLifetime\": 6,"
        + " \"govActionDeposit\": 100000000000, \"dRepDeposit\": 500000000,"
        + " \"dRepActivity\": 20 }";
  }

  @Test
  void aWholeScalarIsAcceptedInEitherSpelling() {
    assertEquals(7L, EraPParamDefaults.conwayScalars(conway("7")).get("committeeMinSize"));
    assertEquals(7L, EraPParamDefaults.conwayScalars(conway("7.0")).get("committeeMinSize"));
  }

  @Test
  void aFractionalScalarIsRefusedNotTruncated() {
    assertThrows(
        IllegalArgumentException.class, () -> EraPParamDefaults.conwayScalars(conway("7.5")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            EraPParamDefaults.alonzoScalars(
                "{ \"maxValueSize\": 65536.9, \"collateralPercentage\": 150,"
                    + " \"maxCollateralInputs\": 3 }"));
  }

  // ── ZD209 ─────────────────────────────────────────────────────────────────────────────────────

  @Test
  void theGenesisGateJudgesWithAKnownPoolDeposit() {
    MultiEraReplay replay =
        GenesisReplayMain.newReplay(2_000_000L, GenesisFoldSeed.MAINNET_POOL_DEPOSIT);
    assertEquals(500_000_000L, replay.poolDeposit());
    assertTrue(replay.poolDeposit() >= 0, "a negative pool deposit leaves registrations unjudged");
  }

  // ── ZD210 ─────────────────────────────────────────────────────────────────────────────────────

  private static String resource(String path) throws IOException {
    try (InputStream in =
        Regression_zd208_209_210_211_replay_tools.class.getResourceAsStream(path)) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  @Test
  void theOverlayScheduleStartsAtTheRealEpochStart() throws IOException {
    ShelleyGenesis genesis = ShelleyGenesis.parse(resource("/genesis/preview-shelley-genesis.json"));
    // A Byron-prefixed shape: the first Shelley slot is not a multiple of the epoch length.
    EpochSchedule epochs = EpochSchedule.fromTransition(21_600L, 100_000L, 4L, 86_400L);
    long epochStart = epochs.firstSlotOf(4L);
    assertEquals(100_000L, epochStart);

    String firstDelegate =
        genesis.genDelegs().entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .findFirst()
            .orElseThrow()
            .getValue()
            .delegateKeyHash();
    Optional<String> scheduled =
        OverlayLeadership.expectedActiveOverlayDelegate(
            epochStart, Ratio.of(1, 1), genesis, epochs);
    assertEquals(
        Optional.of(firstDelegate),
        scheduled,
        "the first slot of the epoch is position 0, the first sorted delegate");
    assertNotEquals(
        scheduled,
        OverlayLeadership.expectedActiveOverlayDelegate(epochStart, Ratio.of(1, 1), genesis),
        "the slot-0-anchored form picks another delegate on this network");
  }

  // ── ZD211 ─────────────────────────────────────────────────────────────────────────────────────

  @Test
  void aCouldNotEvaluateVsChainInvalidAgreementIsNotADivergence() {
    // planValid, beanValid, chainValid
    assertEquals(
        Phase2GenesisSoak.Outcome.PLAN_INVALID_CHAIN_INVALID,
        Phase2GenesisSoak.outcomeOf(false, false, false));
  }

  @Test
  void theOtherCombinationsClassifyAsBefore() {
    assertEquals(Phase2GenesisSoak.Outcome.MATCHED, Phase2GenesisSoak.outcomeOf(true, true, true));
    assertEquals(
        Phase2GenesisSoak.Outcome.MATCHED, Phase2GenesisSoak.outcomeOf(true, false, false));
    assertEquals(
        Phase2GenesisSoak.Outcome.DANGEROUS, Phase2GenesisSoak.outcomeOf(true, true, false));
    assertEquals(
        Phase2GenesisSoak.Outcome.SAFE_DIRECTION, Phase2GenesisSoak.outcomeOf(true, false, true));
    assertEquals(
        Phase2GenesisSoak.Outcome.SAFE_DIRECTION, Phase2GenesisSoak.outcomeOf(false, false, true));
  }
}
