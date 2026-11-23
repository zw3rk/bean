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
package com.zw3rk.bean.ledger.conway.api;

import static com.zw3rk.bean.ledger.conway.api.PreBabbageRewardChain.PULSER_WAITS_THROUGH;
import static com.zw3rk.bean.ledger.conway.api.PreBabbageRewardChain.delegation;
import static com.zw3rk.bean.ledger.conway.api.PreBabbageRewardChain.key;
import static com.zw3rk.bean.ledger.conway.api.PreBabbageRewardChain.poolRegistration;
import static com.zw3rk.bean.ledger.conway.api.PreBabbageRewardChain.registration;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * HC18, the accounting fold: an epoch whose last block lies inside the randomness stabilisation
 * window has no reward update, at every protocol major.
 *
 * <p>RUPD answers {@code RewardsTooEarly -> pure SNothing} for every tick at or below {@code
 * firstSlot + ceiling (4k / f)} (cardano-ledger {@code a8202cd7f3} {@code
 * Shelley/Rules/Rupd.hs:101-105, :121-123}), so an epoch with no later block never starts its
 * pulser, and NEWEPOCH applies nothing for {@code SNothing} ({@code Shelley/Rules/NewEpoch.hs:159},
 * {@code Conway/Rules/NewEpoch.hs:168-169}): no expansion out of the reserves, nothing to the
 * treasury, no reward, and the fee pot stays for the next SNAP. The fold computed a full update at
 * every boundary and, below major 7, with no registration set, so T3's prefilter was off for it.
 *
 * <p>The chain ({@link PreBabbageRewardChain}, window 800 slots): a pool and its delegator in epoch
 * 0, the pool's blocks and a fee in epoch 2, and epoch 3's blocks either all at or below slot 800
 * (stalled) or one past it. The boundary into epoch 4 pays the update of epoch 3, which rewards
 * epoch 2 from the stake frozen at the end of epoch 0.
 */
final class Regression_hc18_no_reward_update_without_a_pulser {

  private static final byte[] POOL = PreBabbageRewardChain.bytes(28, 0xA1);
  private static final Credential OWNER = key(0x11);
  private static final Credential DELEGATOR = key(0x12);
  private static final Credential REWARD_ACCOUNT = key(0x13);
  private static final long STAKE = 1_000_000_000_000L;

  /**
   * Epochs 0 to 2; epoch 2 holds the pool's blocks, a fee, and a block after its window. From
   * protocol major 7 the pool makes many blocks: d is 0 there (Babbage removed it, {@code ppDG =
   * minBound}), so one block's efficiency (eta = 1/4320) leaves its pot below the pool cost and the
   * delegator unpaid — upstream pays dust too (cardano-ledger {@code a8202cd7f3} {@code
   * Shelley/LedgerState/PulsingReward.hs:126-138}). A live Babbage epoch holds thousands of blocks;
   * the extra blocks only scale the update, and every assertion below is unchanged.
   */
  private static final int POST_BABBAGE_POOL_BLOCKS = 2000;

  private static PreBabbageRewardChain throughEpoch2(int major) {
    PreBabbageRewardChain chain = new PreBabbageRewardChain(major);
    chain.block(
        0L,
        10L,
        null,
        chain.tx(
            DELEGATOR,
            STAKE,
            registration(REWARD_ACCOUNT),
            registration(DELEGATOR),
            poolRegistration(POOL, REWARD_ACCOUNT, OWNER),
            delegation(DELEGATOR, POOL)));
    chain.block(1L, 10L, null);
    chain.block(1L, PULSER_WAITS_THROUGH + 1L, null);
    // The pool's blocks are blocks made: slots that are not overlay slots under the fixture's d.
    chain.block(2L, 14L, POOL, chain.tx(null, 0L)); // a fee the update of epoch 3 consumes
    chain.block(2L, PULSER_WAITS_THROUGH + 4L, POOL);
    if (major >= 7) {
      // Slots 4 modulo 5 stay non-overlay under the fixture's d = 4/5; every slot counts at
      // major 7 and later (GL8: a Babbage-or-later block is never in an overlay slot).
      for (int i = 0; i < POST_BABBAGE_POOL_BLOCKS - 2; i++) {
        chain.block(2L, 809L + 5L * i, POOL, chain.tx(null, 0L));
      }
    }
    return chain;
  }

  private static LedgerAccountingProvider.PotsView pots(PreBabbageRewardChain chain) {
    return chain.provider().state().pots().orElseThrow();
  }

  @ParameterizedTest(name = "protocol major {0}")
  @ValueSource(ints = {3, 7})
  void anEpochWhoseLastBlockIsInsideTheWindowAppliesNoRewardUpdate(int major) {
    PreBabbageRewardChain chain = throughEpoch2(major);
    chain.block(3L, 10L, null);
    chain.block(3L, PULSER_WAITS_THROUGH, null); // at firstSlot + window: still RewardsTooEarly
    LedgerAccountingProvider.PotsView before = pots(chain);

    LedgerAccountingProvider.BoundaryResult boundary =
        chain.block(4L, 10L, null).boundaries().getFirst();

    LedgerAccountingProvider.PotsView after = pots(chain);
    assertEquals(4L, boundary.enteredEpoch());
    assertEquals(before.reserves(), after.reserves(), "no update: no monetary expansion");
    assertEquals(before.treasury(), after.treasury(), "no update: nothing to the treasury");
    assertTrue(before.fees() > 0L, "the fees of epoch 2 are in the pot");
    assertEquals(before.fees(), after.fees(), "no update: the fee pot is not consumed");
    assertTrue(boundary.rewardDeltas().isEmpty(), "no update: no reward");
  }

  @ParameterizedTest(name = "protocol major {0}")
  @ValueSource(ints = {3, 7})
  void anEpochWithABlockPastTheWindowAppliesItsRewardUpdate(int major) {
    PreBabbageRewardChain chain = throughEpoch2(major);
    chain.block(3L, 10L, null);
    chain.block(3L, PULSER_WAITS_THROUGH + 1L, null); // RewardsJustRight: the pulser starts
    LedgerAccountingProvider.PotsView before = pots(chain);

    LedgerAccountingProvider.BoundaryResult boundary =
        chain.block(4L, 10L, null).boundaries().getFirst();

    LedgerAccountingProvider.PotsView after = pots(chain);
    assertNotEquals(before.reserves(), after.reserves(), "the update expanded out of the reserves");
    assertTrue(before.fees() > 0L, "the fees of epoch 2 are in the pot");
    assertEquals(0L, after.fees(), "the update consumed the fee pot");
    assertTrue(
        PreBabbageRewardChain.rewardOf(boundary, DELEGATOR).orElse(0L) > 0L,
        "the delegator is paid for epoch 2");
  }
}
