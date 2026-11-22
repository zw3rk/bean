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
import static com.zw3rk.bean.ledger.conway.api.PreBabbageRewardChain.rewardOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * T4: through protocol major 2 a credential is paid one of its rewards. The accounting fold from
 * genesis summed every leader and member reward of a credential and drew the sum from the reserves,
 * so a reward account shared by two pools, or a pool's reward account that also delegates, was paid
 * in Shelley what the chain left in the reserves.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: {@code filterRewards} keeps {@code
 * Set.deleteFindMin} of each credential's reward set unless {@code hardforkAllegraAggregatedRewards
 * pv} ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs:170-181}), {@code pvMajor pv
 * > natVersion @2} ({@code Shelley/Era.hs:231-232}); the update sums what it keeps ({@code
 * sumRewards}, {@code Rewards.hs:163, :186-191}) and the rest stays in the reserves ({@code deltaR2
 * = oldr <-> sumRewards protVer rs''}, {@code Shelley/LedgerState/PulsingReward.hs:265}); the
 * application filters the same way ({@code Shelley/LedgerState/IncrementalStake.hs:111-117,
 * :160-169}). {@code Ord Reward} puts a leader reward before a member reward and then orders by
 * pool id, not by amount ({@code libs/cardano-ledger-core/src/Cardano/Ledger/Rewards.hs:80-83}).
 * The protocol version is that of the rewarded epoch ({@code rewProtocolVersion = pr ^.
 * ppProtocolVersionL}, {@code PulsingReward.hs:189}). {@code cardano-ledger-conway-1.22.1.0} has
 * the same rules ({@code Era.hs:129-130}, the other lines as above).
 *
 * <p>The chain ({@link PreBabbageRewardChain}): in epoch 0 two pools, {@code LOW} (the smaller id,
 * cost 340 ADA) and {@code HIGH} (cost 400 ADA), each with a delegator of 1 000 000 ADA; both make
 * a block in epoch 2; the boundary into epoch 4 pays the update that rewards epoch 2. Neither pool
 * has a margin or owner stake and each pot exceeds its cost, so each leader reward is its cost.
 */
final class Regression_t4_shelley_pays_a_credential_one_reward {

  private static final byte[] LOW = PreBabbageRewardChain.bytes(28, 0xA1);
  private static final byte[] HIGH = PreBabbageRewardChain.bytes(28, 0xB2);
  private static final Credential LOW_OWNER = key(0x11);
  private static final Credential LOW_MEMBER = key(0x12);
  private static final Credential SHARED = key(0x13);
  private static final Credential HIGH_OWNER = key(0x21);
  private static final Credential HIGH_MEMBER = key(0x22);
  private static final Credential HIGH_REWARD = key(0x23);
  private static final long STAKE = 1_000_000_000_000L;
  private static final long LOW_LEADER = 340_000_000L;
  private static final long HIGH_LEADER = 400_000_000L;

  private record Folded(
      PreBabbageRewardChain chain, LedgerAccountingProvider.BoundaryResult boundary) {

    LedgerAccountingProvider.PotsView pots() {
      return chain.provider().state().pots().orElseThrow();
    }
  }

  /**
   * {@code SHARED} is the reward account of {@code LOW}, and of {@code HIGH} unless {@code
   * highHasItsOwn}; it delegates {@code sharedStake} to {@code HIGH} when that is positive.
   */
  private static Folded fold(int major, boolean highHasItsOwn, long sharedStake) {
    PreBabbageRewardChain chain = new PreBabbageRewardChain(major);
    Credential highAccount = highHasItsOwn ? HIGH_REWARD : SHARED;
    List<byte[]> setup = new ArrayList<>();
    setup.add(
        chain.tx(
            LOW_MEMBER,
            STAKE,
            registration(SHARED),
            registration(LOW_MEMBER),
            poolRegistration(LOW, SHARED, LOW_OWNER, LOW_LEADER),
            delegation(LOW_MEMBER, LOW)));
    setup.add(
        chain.tx(
            HIGH_MEMBER,
            STAKE,
            registration(HIGH_REWARD),
            registration(HIGH_MEMBER),
            poolRegistration(HIGH, highAccount, HIGH_OWNER, HIGH_LEADER),
            delegation(HIGH_MEMBER, HIGH)));
    if (sharedStake > 0L) {
      setup.add(chain.tx(SHARED, sharedStake, delegation(SHARED, HIGH)));
    }
    chain.block(0L, 10L, null, setup.toArray(byte[][]::new));
    chain.block(1L, 10L, null);
    // Blocks made: slots that are not overlay slots under the fixture's d.
    chain.block(2L, 14L, LOW);
    chain.block(2L, 24L, HIGH);
    chain.block(3L, PULSER_WAITS_THROUGH + 1L, null);
    return new Folded(chain, chain.block(4L, 10L, null).boundaries().getFirst());
  }

  // ---- fails before the fix ------------------------------------------------------------------

  /**
   * Both pools pay their leader reward to {@code SHARED}. In protocol version 2 it is paid the
   * leader reward of the smaller pool id, {@code LOW}'s 340 ADA, although {@code HIGH}'s is the
   * larger; {@code HIGH}'s 400 ADA stay in the reserves. The twin fold in version 3 pays both.
   */
  @Test
  void inShelleyTwoPoolsWithOneRewardAccountPayItTheLeaderRewardOfTheSmallerPoolId() {
    Folded shelley = fold(2, false, 0L);
    Folded allegra = fold(3, false, 0L);

    assertEquals(Optional.of(LOW_LEADER + HIGH_LEADER), rewardOf(allegra.boundary(), SHARED));
    assertEquals(Optional.of(LOW_LEADER), rewardOf(shelley.boundary(), SHARED));
    assertEquals(LOW_LEADER, shelley.chain().account(SHARED).rewards());
    assertEquals(allegra.pots().reserves() + HIGH_LEADER, shelley.pots().reserves());
    assertEquals(allegra.pots().treasury(), shelley.pots().treasury());
    assertEquals(
        rewardOf(allegra.boundary(), HIGH_MEMBER),
        rewardOf(shelley.boundary(), HIGH_MEMBER),
        "a delegator with one reward is paid it");
  }

  /**
   * {@code SHARED}, the reward account of {@code LOW}, also delegates 3 000 000 ADA to {@code
   * HIGH}. In protocol version 2 it is paid its leader reward and not its member reward, although
   * the member reward is the larger: the order of rewards does not read the amount.
   */
  @Test
  void inShelleyALeaderRewardIsKeptBeforeALargerMemberReward() {
    Folded shelley = fold(2, true, 3 * STAKE);
    Folded allegra = fold(3, true, 3 * STAKE);

    long both = rewardOf(allegra.boundary(), SHARED).orElseThrow();
    long member = both - LOW_LEADER;
    assertTrue(member > LOW_LEADER, "the member reward is the larger");
    assertEquals(Optional.of(LOW_LEADER), rewardOf(shelley.boundary(), SHARED));
    assertEquals(allegra.pots().reserves() + member, shelley.pots().reserves());
    assertEquals(allegra.pots().treasury(), shelley.pots().treasury());
  }

  // ---- the neighbour -------------------------------------------------------------------------

  /** From protocol version 3 every reward of a credential is paid. */
  @ParameterizedTest(name = "major {0}")
  @ValueSource(ints = {3, 4})
  void fromAllegraEveryRewardOfACredentialIsPaid(int major) {
    Folded folded = fold(major, false, 0L);

    assertEquals(Optional.of(LOW_LEADER + HIGH_LEADER), rewardOf(folded.boundary(), SHARED));
    assertEquals(LOW_LEADER + HIGH_LEADER, folded.chain().account(SHARED).rewards());
  }
}
