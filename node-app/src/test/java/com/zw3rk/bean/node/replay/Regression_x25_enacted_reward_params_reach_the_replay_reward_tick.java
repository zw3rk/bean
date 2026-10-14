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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * X25 (the part in {@link GenesisStakingReplay}): a Conway {@code ParameterChange} that the replay
 * enacts and that sets {@code nOpt}, {@code a0}, {@code rho} or {@code tau} reaches the replay's
 * reward tick, one boundary after it enters.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, with the lines of {@code
 * cardano-ledger-conway-1.22.1.0} (the relays) second; the text is the same:
 *
 * <ul>
 *   <li>ENACT applies the update to the enact state's parameters: {@code ParameterChange _ ppup _
 *       -> st & ensCurPParamsL %~ (`applyPPUpdates` ppup)} ({@code
 *       eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Enact.hs:89-91}; {@code :89-91}), which
 *       become the future parameters ({@code Conway/Governance.hs:315-317}; {@code :317-319}).
 *   <li>The boundary into epoch {@code E} puts them in force and keeps the old ones as the
 *       previous: {@code cgsCurPParamsL .~ nextEpochPParams govState0}, {@code cgsPrevPParamsL .~
 *       curPParams} ({@code Conway/Rules/Epoch.hs:327-328}; {@code :330-331}).
 *   <li>The reward update reads the previous parameters ({@code pr = es ^. prevPParamsEpochStateL},
 *       {@code rho} and {@code tau} from {@code pr}, {@code
 *       Shelley/LedgerState/PulsingReward.hs:120-140}; the same lines). So the update applied at
 *       the boundary out of {@code E} still has the old values and the one applied out of {@code E
 *       + 1} the enacted ones.
 *   <li>Keys 8 to 11 are {@code nOpt}, {@code a0}, {@code rho}, {@code tau} ({@code
 *       Shelley/PParams.hs:426, :435, :444, :453}; {@code :414, :422, :430, :438}), the same in
 *       Conway ({@code Conway/PParams.hs:872-875}; {@code :870-873}).
 * </ul>
 *
 * <p>Before the fix {@code runEnactment} served the enacted parameters for RATIFY and settled the
 * withdrawals and deposits, but never handed the update to the ledger: the reward tick kept the
 * genesis values for ever.
 *
 * <p>Hand-built: Preview's schedule, reward parameters {@code rho = 3/1000}, {@code tau = 1/5},
 * {@code d = 1} (so every update is a full expansion, independent of blocks), no stake. The
 * enactment is settled through {@link GenesisStakingReplay#settleEnacted}, the seam {@code
 * runEnactment} calls with what RATIFY enacted at the boundary just crossed.
 */
final class Regression_x25_enacted_reward_params_reach_the_replay_reward_tick {

  private static final EpochSchedule PREVIEW = EpochSchedule.forNetwork("preview");
  private static final long RESERVES = 30_000_000_000_000_000L;

  private static final RewardParams GENESIS =
      new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 150L, Ratio.ONE);

  /** {@code {8: 500, 9: 1/2, 10: 1/100, 11: 1/10}}. */
  private static final byte[] ALL_FOUR =
      update(
          w -> {
            w.writeUInt(8).writeUInt(500);
            ratio(w.writeUInt(9), 1, 2);
            ratio(w.writeUInt(10), 1, 100);
            ratio(w.writeUInt(11), 1, 10);
          },
          4);

  /** {@code {30: 5000000}}: govActionDeposit, no reward parameter. */
  private static final byte[] DEPOSIT_ONLY = update(w -> w.writeUInt(30).writeUInt(5_000_000L), 1);

  private static final GovActionId ID = new GovActionId(new byte[32], 0);

  // ---- the defect: the enacted values never reached the tick --------------------------------

  @Test
  void anEnactedChangeOfTheFourIsStagedForTheEpochItEnters() {
    LedgerState ledger = new LedgerState();
    GenesisStakingReplay replay = enteringEpoch5(ledger);

    replay.settleEnacted(List.of(ID), List.of(parameterChange(ALL_FOUR)));

    assertEquals(
        Map.of(
            5L,
            new RewardParams(Ratio.of(1, 100), Ratio.of(1, 10), Ratio.of(1, 2), 500L, GENESIS.d())),
        ledger.snapshot().stagedRewardParams(),
        "in force from epoch 5, the d in force kept");
  }

  @Test
  void theUpdateOutOfTheNextEpochIsComputedUnderTheEnactedRhoAndTau() {
    LedgerState ledger = new LedgerState();
    GenesisStakingReplay replay = enteringEpoch5(ledger);
    replay.settleEnacted(List.of(ID), List.of(parameterChange(ALL_FOUR)));

    // Out of epoch 5: it rewards epoch 4, under the parameters of epoch 4.
    Pots enteringEpoch5 = pots(ledger);
    replay.advanceEpochTo(PREVIEW.firstSlotOf(6));
    Pots enteringEpoch6 = pots(ledger);
    assertEquals(
        afterFullExpansion(enteringEpoch5, 3, 1000, 5),
        enteringEpoch6,
        "the enacted values are not applied one boundary early");

    // Out of epoch 6: it rewards epoch 5, whose parameters are the enacted ones.
    replay.advanceEpochTo(PREVIEW.firstSlotOf(7));
    assertEquals(
        afterFullExpansion(enteringEpoch6, 1, 100, 10),
        pots(ledger),
        "rho 1/100 and tau 1/10: the expansion and the treasury cut of the enacted parameters");
  }

  // ---- the valid neighbours ------------------------------------------------------------------

  @Test
  void anEnactedChangeOfOtherParametersLeavesTheRewardParameters() {
    LedgerState ledger = new LedgerState();
    GenesisStakingReplay replay = enteringEpoch5(ledger);
    replay.settleEnacted(List.of(ID), List.of(parameterChange(DEPOSIT_ONLY)));
    assertTrue(ledger.snapshot().stagedRewardParams().isEmpty(), "nothing to stage");

    replay.advanceEpochTo(PREVIEW.firstSlotOf(6));
    Pots enteringEpoch6 = pots(ledger);
    replay.advanceEpochTo(PREVIEW.firstSlotOf(7));
    assertEquals(
        afterFullExpansion(enteringEpoch6, 3, 1000, 5),
        pots(ledger),
        "the genesis rho and tau, as before");
  }

  @Test
  void anotherEnactedActionStagesNothing() {
    LedgerState ledger = new LedgerState();
    GenesisStakingReplay replay = enteringEpoch5(ledger);
    replay.settleEnacted(List.of(ID), List.of(new GovAction.InfoAction()));
    assertTrue(ledger.snapshot().stagedRewardParams().isEmpty());
  }

  @Test
  void anEnactedLifetimeReachesTheLedgerWithTheSameUpdate() {
    // The ledger's own rule for an enacted update (the node's tracker applies it at the same
    // point): the govActionLifetime a proposal tabled from now on expires by (Conway/Rules/Gov.hs
    // :417, :562 at the pin; :428, :574 at the relays) is the one in force.
    LedgerState ledger = new LedgerState();
    GenesisStakingReplay replay = enteringEpoch5(ledger);
    replay.settleEnacted(
        List.of(ID), List.of(parameterChange(update(w -> w.writeUInt(29).writeUInt(9), 1))));
    assertEquals(9L, ledger.govActionLifetime());
  }

  // ---- harness -------------------------------------------------------------------------------

  /** A reward-bearing replay that has just crossed into epoch 5, lifetime 6 as Preview's. */
  private static GenesisStakingReplay enteringEpoch5(LedgerState ledger) {
    GenesisStakingReplay replay =
        new GenesisStakingReplay(ledger, new GovernanceTracker(), PREVIEW);
    replay.seedGenesis();
    replay.enableRewards(
        20L,
        PREVIEW.shelleyEpochLength(),
        45_000_000_000_000_000L,
        GENESIS,
        new Pots(0L, RESERVES, 0L));
    ledger.seedGovActionLifetime(6L);
    replay.advanceEpochTo(PREVIEW.firstSlotOf(5));
    assertEquals(5L, ledger.currentEpoch(), "fixture: the boundary into epoch 5 was crossed");
    return replay;
  }

  private static GovAction parameterChange(byte[] ppupdate) {
    return new GovAction.ParameterChange(Optional.empty(), ppupdate, Optional.empty());
  }

  private static Pots pots(LedgerState ledger) {
    return ledger.pots().orElseThrow();
  }

  /**
   * The pots after one update at {@code eta = 1} with nothing paid out and no fee: {@code floor(tau
   * * floor(rho * reserves))} moves from the reserves to the treasury.
   */
  private static Pots afterFullExpansion(
      Pots before, long rhoNumerator, long rhoDenominator, long tauDenominator) {
    long cut = before.reserves() * rhoNumerator / rhoDenominator / tauDenominator;
    return new Pots(before.treasury() + cut, before.reserves() - cut, before.fees());
  }

  private interface Fields {
    void write(CborWriter w);
  }

  private static byte[] update(Fields fields, int count) {
    CborWriter w = new CborWriter().writeMapHeader(count);
    fields.write(w);
    return w.toByteArray();
  }

  /** A unit interval, {@code 30([n, d])}. */
  private static CborWriter ratio(CborWriter w, long n, long d) {
    return w.writeTag(30).writeArrayHeader(2).writeUInt(n).writeUInt(d);
  }
}
