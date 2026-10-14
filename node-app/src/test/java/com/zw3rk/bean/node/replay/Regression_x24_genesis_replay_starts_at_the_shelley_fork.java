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

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import java.io.IOException;
import java.io.InputStream;
import org.junit.jupiter.api.Test;

/**
 * X24: the from-genesis staking replay starts its Shelley ledger at the epoch of the Byron to
 * Shelley hard fork, so a chain with a Byron prefix gets no reward update for its Byron epochs.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3} ({@code cardano-ledger-conway-1.22.1.0}, which the
 * relays run, has the same file text: {@code diff} is empty):
 *
 * <ul>
 *   <li>The first Shelley ledger state is a translation of the Byron one, made in the epoch the
 *       hard fork enters: {@code nesEL = epochNo}, {@code nesBprev} and {@code nesBcur} empty,
 *       {@code nesRu = SNothing}, treasury 0, reserves {@code maxLovelaceSupply} less the UTxO,
 *       empty snapshots ({@code
 *       eras/shelley/impl/src/Cardano/Ledger/Shelley/API/ByronTranslation.hs:103-109, :137-149}). A
 *       Byron ledger state has no pots and no reward update.
 *   <li>A boundary applies a reward update only when one exists: {@code SNothing -> pure es}
 *       ({@code Shelley/Rules/NewEpoch.hs:158-159}; {@code :161-162} in the relays' tree). The
 *       update applied at the first boundary between two Shelley epochs is the one computed in the
 *       epoch of the fork, under that epoch's parameters ({@code
 *       Shelley/LedgerState/PulsingReward.hs:120-140}, both trees).
 * </ul>
 *
 * <p>Before the fix {@link GenesisStakingReplay#seedGenesis()} seeded epoch 0 and the drivers skip
 * the Byron blocks, so the first Shelley block crossed every Byron boundary as a Shelley one: with
 * the genesis {@code d = 1} each moved {@code floor(tau * floor(rho * reserves))} from the reserves
 * to the treasury (Preprod 4 times, Mainnet 208 times).
 *
 * <p>Inputs are hand-built: Preprod's and Mainnet's epoch schedules, reward parameters {@code rho =
 * 3/1000}, {@code tau = 1/5}, {@code d = 1}, no stake and no block, so each reward update moves
 * exactly the treasury cut of a full expansion.
 */
final class Regression_x24_genesis_replay_starts_at_the_shelley_fork {

  private static final EpochSchedule PREPROD = EpochSchedule.forNetwork("preprod");
  private static final EpochSchedule MAINNET = EpochSchedule.forNetwork("mainnet");
  private static final EpochSchedule PREVIEW = EpochSchedule.forNetwork("preview");

  private static final long RESERVES = 30_000_000_000_000_000L;
  private static final Pots GENESIS_POTS = new Pots(0L, RESERVES, 0L);

  private static final long RHO_NUMERATOR = 3L;
  private static final long RHO_DENOMINATOR = 1000L;
  private static final long TAU_DENOMINATOR = 5L;

  /** {@code d = 1}, as the Mainnet and Preprod Shelley geneses have it: every update is full. */
  private static final RewardParams GENESIS_PARAMS =
      new RewardParams(
          Ratio.of(RHO_NUMERATOR, RHO_DENOMINATOR),
          Ratio.of(1, TAU_DENOMINATOR),
          Ratio.of(3, 10),
          150L,
          Ratio.ONE);

  // ---- the defect: no reward update before the Shelley fork ---------------------------------

  @Test
  void seedGenesisPutsTheLedgerInTheEpochOfTheShelleyFork() {
    assertEquals(4L, seeded(PREPROD).currentEpoch(), "Preprod: Byron epochs 0-3, Shelley from 4");
    assertEquals(208L, seeded(MAINNET).currentEpoch(), "Mainnet: Byron epochs 0-207");
  }

  @Test
  void theFirstShelleySlotCrossesNoByronBoundary() {
    // The first block the driver folds is the first Shelley block: Preprod slot 86400, epoch 4.
    LedgerState ledger = new LedgerState();
    GenesisStakingReplay replay = rewardBearing(ledger, PREPROD);
    replay.advanceEpochTo(PREPROD.firstSlotOf(4));

    assertEquals(4L, ledger.currentEpoch());
    assertEquals(
        GENESIS_POTS,
        pots(ledger),
        "the Shelley ledger begins with the translation's pots: no Byron epoch has a reward"
            + " update");
  }

  @Test
  void theFirstBlockTheDriverFoldsEntersTheShelleyLedgerWithTheGenesisPots() throws IOException {
    // The same through applyBlock, the driver's own entry point: the block carries no transaction.
    LedgerState ledger = new LedgerState();
    GenesisStakingReplay replay = rewardBearing(ledger, PREPROD);
    replay.applyBlock(
        new LedgerPoint(PREPROD.firstSlotOf(4), new byte[32]),
        fixture("preview-conway-block.cbor"));

    assertEquals(4L, ledger.currentEpoch());
    assertEquals(GENESIS_POTS, pots(ledger), "no Byron boundary moved the reserves");
  }

  @Test
  void aMainnetReplayReachesEpoch208WithTheGenesisPots() {
    LedgerState ledger = new LedgerState();
    GenesisStakingReplay replay = rewardBearing(ledger, MAINNET);
    replay.advanceEpochTo(MAINNET.firstSlotOf(208));

    assertEquals(GENESIS_POTS, pots(ledger), "208 Byron epochs, no reward update among them");
  }

  @Test
  void theFirstShelleyBoundaryAppliesTheOneUpdateComputedInTheForkEpoch() {
    // nesRu is SNothing at the translation; the pulser of the fork's own epoch computes the
    // update the boundary out of it applies: one full expansion under the genesis d.
    LedgerState ledger = new LedgerState();
    GenesisStakingReplay replay = rewardBearing(ledger, PREPROD);
    replay.advanceEpochTo(PREPROD.firstSlotOf(5));

    assertEquals(afterFullExpansion(GENESIS_POTS), pots(ledger), "exactly one update, not five");
  }

  // ---- the valid neighbour: a chain without a Byron prefix starts at epoch 0 ------------------

  @Test
  void aChainWithoutAByronPrefixStartsAtEpochZeroAndRewardsItsFirstBoundary() {
    // Preview starts in a Shelley-based era at slot 0 (its schedule has no Byron prefix): the
    // translation is made in epoch 0 and the boundary out of it applies the update of epoch 0.
    LedgerState ledger = new LedgerState();
    GenesisStakingReplay replay = rewardBearing(ledger, PREVIEW);
    assertEquals(0L, ledger.currentEpoch());

    replay.advanceEpochTo(PREVIEW.firstSlotOf(1));

    assertEquals(afterFullExpansion(GENESIS_POTS), pots(ledger), "one boundary, one update");
  }

  // ---- harness -------------------------------------------------------------------------------

  private static LedgerState seeded(EpochSchedule epochs) {
    LedgerState ledger = new LedgerState();
    new GenesisStakingReplay(ledger, new GovernanceTracker(), epochs).seedGenesis();
    return ledger;
  }

  /** A replay as the drivers arm it: seeded, then the reward tick on the genesis pots. */
  private static GenesisStakingReplay rewardBearing(LedgerState ledger, EpochSchedule epochs) {
    GenesisStakingReplay replay = new GenesisStakingReplay(ledger, new GovernanceTracker(), epochs);
    replay.seedGenesis();
    replay.enableRewards(
        20L, epochs.shelleyEpochLength(), 45_000_000_000_000_000L, GENESIS_PARAMS, GENESIS_POTS);
    return replay;
  }

  private static Pots pots(LedgerState ledger) {
    return ledger.pots().orElseThrow();
  }

  /** The pots after one update at {@code eta = 1} with nothing paid out and no fee. */
  private static Pots afterFullExpansion(Pots before) {
    long cut = before.reserves() * RHO_NUMERATOR / RHO_DENOMINATOR / TAU_DENOMINATOR;
    return new Pots(before.treasury() + cut, before.reserves() - cut, before.fees());
  }

  private static byte[] fixture(String name) throws IOException {
    try (InputStream in =
        Regression_x24_genesis_replay_starts_at_the_shelley_fork.class.getResourceAsStream(
            "/block/" + name)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture /block/" + name);
      }
      return in.readAllBytes();
    }
  }
}
