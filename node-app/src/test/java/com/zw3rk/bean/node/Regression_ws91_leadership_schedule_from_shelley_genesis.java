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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.math.BigInteger;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * <b>WS91.</b> {@code BootServices.startLeadershipScheduleEmitter}'s own epoch schedule ({@code
 * scheduleEpochs}) reimplemented the fromGenesis/forNetwork guard inline (the same shape {@link
 * FullNodeMain#followEpochSchedule} already arms) but WITHOUT its Byron-prefix fail-closed check
 * (BEAN-ADR-20260817-18): nothing in {@code NodeConfig} stops a from-genesis boot (snapshot-less,
 * {@code --shelley-genesis} given) on a <em>named, Byron-prefixed</em> network — {@code preprod} or
 * {@code mainnet} — so the emitter would silently compute {@code
 * EpochSchedule.fromGenesis(epochLength)} (no Byron prefix, slot 0 = epoch 0) instead of refusing,
 * exactly the class of wrong-epoch-boundary bug WS90 found at {@code
 * GovernanceBoot.buildGovernance}. Pins the extracted seam {@link BootServices#scheduleEpochsFor},
 * which now routes through {@link FullNodeMain#followEpochSchedule} instead of duplicating its
 * guard.
 */
final class Regression_ws91_leadership_schedule_from_shelley_genesis {

  private static final long RESPUN_EPOCH_LENGTH = 21_600L;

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

  /** (−) A from-genesis boot takes the schedule from the respun genesis, not the stale table. */
  @Test
  void aFromGenesisBootTakesTheScheduleFromTheRespunGenesis() {
    EpochSchedule epochs =
        BootServices.scheduleEpochsFor(
            true, Optional.of(genesisWithEpochLength(RESPUN_EPOCH_LENGTH)), "leios");
    assertEquals(
        EpochSchedule.fromGenesis(RESPUN_EPOCH_LENGTH),
        epochs,
        "the leadership emitter's own schedule must track the genesis epochLength, not"
            + " EpochSchedule.forNetwork(\"leios\")'s stale 86400 entry");
  }

  /** A non-from-genesis (snapshot) boot keeps the per-magic table, Byron prefix and all. */
  @Test
  void aNonFromGenesisBootKeepsThePerMagicSchedule() {
    EpochSchedule epochs =
        BootServices.scheduleEpochsFor(
            false, Optional.of(genesisWithEpochLength(RESPUN_EPOCH_LENGTH)), "preprod");
    assertEquals(
        EpochSchedule.forNetwork("preprod"),
        epochs,
        "without a from-genesis seed, the per-magic anchor (preprod's Byron prefix) stays — the"
            + " guard is an AND, matching FullNodeMain.followEpochSchedule's own fallback branch");
  }

  /**
   * (+) BEAN-ADR-20260817-18: a from-genesis boot on a Byron-prefixed named network must fail
   * closed, not silently compute a wrong (no-Byron-prefix) schedule. Before WS91 this returned
   * {@code EpochSchedule.fromGenesis(21_600)} with no complaint.
   */
  @Test
  void refusesAFromGenesisBootOnAByronPrefixedNetwork() {
    assertThrows(
        IllegalStateException.class,
        () ->
            BootServices.scheduleEpochsFor(
                true, Optional.of(genesisWithEpochLength(RESPUN_EPOCH_LENGTH)), "preprod"),
        "a from-genesis boot has no Byron-prefix representation; silently computing one is the"
            + " wrong-epoch-boundary bug class WS90 found at GovernanceBoot");
  }
}
