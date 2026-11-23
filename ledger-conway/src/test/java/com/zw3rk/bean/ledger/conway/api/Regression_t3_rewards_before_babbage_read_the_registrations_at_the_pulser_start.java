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
import static com.zw3rk.bean.ledger.conway.api.PreBabbageRewardChain.deregistration;
import static com.zw3rk.bean.ledger.conway.api.PreBabbageRewardChain.key;
import static com.zw3rk.bean.ledger.conway.api.PreBabbageRewardChain.poolRegistration;
import static com.zw3rk.bean.ledger.conway.api.PreBabbageRewardChain.registration;
import static com.zw3rk.bean.ledger.conway.api.PreBabbageRewardChain.rewardOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import java.util.Optional;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * T3: through protocol major 6 a reward is computed only for a credential registered when the
 * reward pulser starts. The accounting fold from genesis computed every reward of the go snapshot
 * and paid it to whoever was registered at the boundary, the rest to the treasury: a delegator that
 * deregistered before the pulser started and registered again before the boundary was paid what the
 * chain left in the reserves, and a reward to an account unregistered at both instants went to the
 * treasury instead of staying in the reserves.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: the pulser reads the accounts registered when it
 * starts ({@code accounts = ls ^. lsCertStateL . certDStateL . accountsL}, {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:118}); a leader reward
 * is kept only if {@code hardforkBabbageForgoRewardPrefilter (pr ^. ppProtocolVersionL) ||
 * isAccountRegistered account accounts} ({@code :177-182}) and a member reward only if {@code
 * hardforkBabbageForgoRewardPrefilter pv || hk `Set.member` addrsRew} ({@code
 * Shelley/Rewards.hs:310-315}, {@code addrsRew} from {@code PulsingReward.hs:201}), where {@code
 * hardforkBabbageForgoRewardPrefilter pv = pvMajor pv > natVersion @6} ({@code
 * Shelley/Era.hs:256-257}) and {@code pr} is {@code prevPParams}, the parameters of the rewarded
 * epoch ({@code PulsingReward.hs:120}). The coin of a reward not kept stays in the reserves ({@code
 * deltaR2 = oldr <-> sumRewards protVer rs''}, {@code PulsingReward.hs:265}). RUPD starts the
 * pulser at the first tick after {@code randomnessStabilisationWindow} slots of the epoch, from the
 * state before that tick's block ({@code Shelley/Rules/Rupd.hs:115, :121-130}; {@code
 * Shelley/Rules/Tick.hs:260, :275}). {@code cardano-ledger-conway-1.22.1.0} has the same rules
 * ({@code Era.hs:154-155}, {@code Rupd.hs:126, :132-141}, {@code Tick.hs:261, :276}, the other
 * lines as above).
 *
 * <p>The chain ({@link PreBabbageRewardChain}): in epoch 0 a pool {@code P} with reward account
 * {@code R} is registered and the delegator {@code D} registers and delegates 1 000 000 ADA to it;
 * {@code P} makes a block in epoch 2; the boundary into epoch 4 pays the update computed in epoch
 * 3, which rewards epoch 2 from the stake frozen at the end of epoch 0. Its pulser starts after
 * slot 800 of epoch 3.
 */
final class Regression_t3_rewards_before_babbage_read_the_registrations_at_the_pulser_start {

  private static final byte[] POOL = PreBabbageRewardChain.bytes(28, 0xA1);
  private static final Credential OWNER = key(0x11);
  private static final Credential DELEGATOR = key(0x12);
  private static final Credential REWARD_ACCOUNT = key(0x13);
  private static final long STAKE = 1_000_000_000_000L;

  /**
   * Epochs 0 to 2, with {@code R} registered in epoch 0 when {@code rewardAccountAtGenesis}. From
   * protocol major 7 the pool makes many blocks: d is 0 there (Babbage removed it, {@code ppDG =
   * minBound}), so one block's efficiency (eta = 1/4320) leaves its pot below the pool cost and no
   * member reward is computed — upstream pays dust too (cardano-ledger {@code a8202cd7f3} {@code
   * Shelley/LedgerState/PulsingReward.hs:126-138}). A live Babbage epoch holds thousands of blocks;
   * the extra blocks only scale the update, and every assertion below is unchanged.
   */
  private static final int POST_BABBAGE_POOL_BLOCKS = 2000;

  /** Epochs 0 to 2, with {@code R} registered in epoch 0 when {@code rewardAccountAtGenesis}. */
  private static PreBabbageRewardChain throughEpoch2(int major, boolean rewardAccountAtGenesis) {
    PreBabbageRewardChain chain = new PreBabbageRewardChain(major);
    byte[] setup =
        rewardAccountAtGenesis
            ? chain.tx(
                DELEGATOR,
                STAKE,
                registration(REWARD_ACCOUNT),
                registration(DELEGATOR),
                poolRegistration(POOL, REWARD_ACCOUNT, OWNER),
                delegation(DELEGATOR, POOL))
            : chain.tx(
                DELEGATOR,
                STAKE,
                registration(DELEGATOR),
                poolRegistration(POOL, REWARD_ACCOUNT, OWNER),
                delegation(DELEGATOR, POOL));
    chain.block(0L, 10L, null, setup);
    chain.block(1L, 10L, null);
    chain.block(2L, 14L, POOL); // a block made: not an overlay slot under the fixture's d
    if (major >= 7) {
      // Slots 4 modulo 5 stay non-overlay under the fixture's d = 4/5; every slot counts at
      // major 7 and later (GL8: a Babbage-or-later block is never in an overlay slot).
      for (int i = 0; i < POST_BABBAGE_POOL_BLOCKS - 1; i++) {
        chain.block(2L, 809L + 5L * i, POOL, chain.tx(null, 0L));
      }
    }
    return chain;
  }

  /**
   * {@code D} deregisters in epoch 3 and registers again; the deregistration is before the pulser
   * start when {@code beforeStart}, else after it. Returns the boundary into epoch 4.
   */
  private static LedgerAccountingProvider.BoundaryResult delegatorLeavesAndReturns(
      PreBabbageRewardChain chain, boolean beforeStart) {
    if (beforeStart) {
      chain.block(3L, 10L, null, chain.tx(null, 0L, deregistration(DELEGATOR)));
      chain.block(
          3L, PULSER_WAITS_THROUGH + 200L, null, chain.tx(null, 0L, registration(DELEGATOR)));
    } else {
      chain.block(3L, 10L, null);
      chain.block(
          3L,
          PULSER_WAITS_THROUGH + 200L,
          null,
          chain.tx(null, 0L, deregistration(DELEGATOR)),
          chain.tx(null, 0L, registration(DELEGATOR)));
    }
    return chain.block(4L, 10L, null).boundaries().getFirst();
  }

  private static LedgerAccountingProvider.PotsView pots(PreBabbageRewardChain chain) {
    return chain.provider().state().pots().orElseThrow();
  }

  // ---- fails before the fix ------------------------------------------------------------------

  /**
   * Through major 6, {@code D} unregistered when the pulser starts is not rewarded although it is
   * registered at the boundary: its member reward stays in the reserves. The twin fold, where
   * {@code D} leaves and returns after the start, pays it, and the two differ by exactly that coin.
   */
  @ParameterizedTest(name = "major {0}")
  @ValueSource(ints = {3, 6})
  void aDelegatorUnregisteredAtThePulserStartIsNotRewarded(int major) {
    PreBabbageRewardChain leftBefore = throughEpoch2(major, true);
    LedgerAccountingProvider.BoundaryResult boundary = delegatorLeavesAndReturns(leftBefore, true);
    PreBabbageRewardChain leftAfter = throughEpoch2(major, true);
    LedgerAccountingProvider.BoundaryResult twin = delegatorLeavesAndReturns(leftAfter, false);

    long member = rewardOf(twin, DELEGATOR).orElseThrow();
    assertTrue(member > 0L, "the twin pays the member reward");
    assertEquals(Optional.empty(), rewardOf(boundary, DELEGATOR), "no member reward is computed");
    assertEquals(0L, leftBefore.account(DELEGATOR).rewards());
    assertTrue(leftBefore.account(DELEGATOR).registered());
    assertEquals(
        rewardOf(twin, REWARD_ACCOUNT), rewardOf(boundary, REWARD_ACCOUNT), "the leader is paid");
    assertEquals(pots(leftAfter).reserves() + member, pots(leftBefore).reserves());
    assertEquals(pots(leftAfter).treasury(), pots(leftBefore).treasury());
  }

  /**
   * Through major 6, a pool's reward account registered only after the pulser start earns no leader
   * reward, and its coin stays in the reserves; the pool's delegator is still paid.
   */
  @ParameterizedTest(name = "major {0}")
  @ValueSource(ints = {3, 6})
  void aRewardAccountRegisteredAfterThePulserStartEarnsNoLeaderReward(int major) {
    PreBabbageRewardChain late = throughEpoch2(major, false);
    late.block(
        3L, PULSER_WAITS_THROUGH + 200L, null, late.tx(null, 0L, registration(REWARD_ACCOUNT)));
    LedgerAccountingProvider.BoundaryResult boundary =
        late.block(4L, 10L, null).boundaries().getFirst();
    PreBabbageRewardChain early = throughEpoch2(major, false);
    early.block(3L, 10L, null, early.tx(null, 0L, registration(REWARD_ACCOUNT)));
    early.block(3L, PULSER_WAITS_THROUGH + 200L, null); // HC18: epoch 3's pulser starts here
    LedgerAccountingProvider.BoundaryResult twin =
        early.block(4L, 10L, null).boundaries().getFirst();

    long leader = rewardOf(twin, REWARD_ACCOUNT).orElseThrow();
    assertTrue(leader > 0L, "the twin pays the leader reward");
    assertEquals(Optional.empty(), rewardOf(boundary, REWARD_ACCOUNT));
    assertEquals(0L, late.account(REWARD_ACCOUNT).rewards());
    assertEquals(rewardOf(twin, DELEGATOR), rewardOf(boundary, DELEGATOR), "members are paid");
    assertEquals(pots(early).reserves() + leader, pots(late).reserves());
    assertEquals(pots(early).treasury(), pots(late).treasury());
  }

  // ---- the neighbours ------------------------------------------------------------------------

  /**
   * A delegator registered when the pulser starts is rewarded, through major 6 and after it,
   * although it leaves and returns before the boundary.
   */
  @ParameterizedTest(name = "major {0}")
  @ValueSource(ints = {3, 6, 7})
  void aDelegatorRegisteredAtThePulserStartIsRewarded(int major) {
    PreBabbageRewardChain chain = throughEpoch2(major, true);
    LedgerAccountingProvider.BoundaryResult boundary = delegatorLeavesAndReturns(chain, false);

    long member = rewardOf(boundary, DELEGATOR).orElseThrow();
    assertTrue(member > 0L);
    assertEquals(member, chain.account(DELEGATOR).rewards());
  }

  /** From major 7 the registrations at the pulser start are not read: the delegator is paid. */
  @ParameterizedTest(name = "major {0}")
  @ValueSource(ints = {7, 8})
  void fromMajor7ADelegatorUnregisteredAtThePulserStartIsRewarded(int major) {
    PreBabbageRewardChain chain = throughEpoch2(major, true);
    LedgerAccountingProvider.BoundaryResult boundary = delegatorLeavesAndReturns(chain, true);

    long member = rewardOf(boundary, DELEGATOR).orElseThrow();
    assertTrue(member > 0L);
    assertEquals(member, chain.account(DELEGATOR).rewards());
  }

  /**
   * A reward to an account unregistered at the boundary but registered at the pulser start still
   * goes to the treasury (applyRUpdFiltered, {@code
   * Shelley/LedgerState/IncrementalStake.hs:115-121, :160-169}).
   */
  @ParameterizedTest(name = "major {0}")
  @ValueSource(ints = {3, 6})
  void aRewardOfAnAccountUnregisteredAtTheBoundaryGoesToTheTreasury(int major) {
    PreBabbageRewardChain gone = throughEpoch2(major, true);
    gone.block(3L, PULSER_WAITS_THROUGH + 200L, null, gone.tx(null, 0L, deregistration(DELEGATOR)));
    LedgerAccountingProvider.BoundaryResult boundary =
        gone.block(4L, 10L, null).boundaries().getFirst();
    PreBabbageRewardChain stays = throughEpoch2(major, true);
    stays.block(3L, PULSER_WAITS_THROUGH + 200L, null, stays.tx(null, 0L));
    LedgerAccountingProvider.BoundaryResult twin =
        stays.block(4L, 10L, null).boundaries().getFirst();

    long member = rewardOf(twin, DELEGATOR).orElseThrow();
    assertEquals(Optional.of(member), rewardOf(boundary, DELEGATOR));
    assertEquals(0L, gone.account(DELEGATOR).rewards());
    assertEquals(pots(stays).treasury() + member, pots(gone).treasury());
    assertEquals(pots(stays).reserves(), pots(gone).reserves());
  }
}
