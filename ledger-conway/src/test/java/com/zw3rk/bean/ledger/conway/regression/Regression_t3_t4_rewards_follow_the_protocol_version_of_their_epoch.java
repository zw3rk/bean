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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.RewardsCalculator;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * T3 and T4: the reward calculator under the protocol major of the rewarded epoch. The calculator
 * had no protocol version and applied neither rule.
 *
 * <p><b>T4, one reward per credential through protocol major 2.</b> cardano-ledger {@code
 * a8202cd7f3}, {@code eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs:170-181}: {@code
 * filterRewards} keeps {@code Set.deleteFindMin} of each credential's rewards unless {@code
 * hardforkAllegraAggregatedRewards pv} ({@code pvMajor pv > natVersion @2}, {@code
 * Shelley/Era.hs:231-232}); {@code sumRewards} counts what it keeps ({@code Rewards.hs:163,
 * :186-191}) and {@code deltaR2 = oldr <-> sumRewards protVer rs''} returns the rest to the
 * reserves ({@code Shelley/LedgerState/PulsingReward.hs:265}). {@code Ord Reward} puts a leader
 * reward before a member reward and then the smaller pool id first ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Rewards.hs:80-83}). {@code
 * cardano-ledger-conway-1.22.1.0} has the same rules ({@code Era.hs:129-130}, the other lines as
 * above).
 *
 * <p><b>T3, the registration prefilter through protocol major 6.</b> cardano-ledger {@code
 * a8202cd7f3}: a leader reward is kept only if {@code hardforkBabbageForgoRewardPrefilter (pr ^.
 * ppProtocolVersionL) || isAccountRegistered account accounts} ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:177-182}), a member
 * reward only if {@code hardforkBabbageForgoRewardPrefilter pv || hk `Set.member` addrsRew} ({@code
 * Shelley/Rewards.hs:310-315}), with {@code pvMajor pv > natVersion @6} ({@code
 * Shelley/Era.hs:256-257}); the coin of a reward not kept stays in the reserves ({@code deltaR2 =
 * oldr <-> sumRewards protVer rs''}, {@code PulsingReward.hs:265}). {@code
 * cardano-ledger-conway-1.22.1.0} has the same rules ({@code Era.hs:154-155}, the other lines as
 * above).
 *
 * <p><b>The hand-built epoch.</b> {@code maxSupply = 2 000 000}, {@code reserves = 1 000 000}, so
 * {@code totalStake = 1 000 000}, all of it delegated. {@code rho = 1/10}, {@code tau = 1/5},
 * {@code a0 = 0}, {@code nOpt = 1}, {@code d = 1}, no fees: {@code deltaR1 = 100 000}, {@code
 * deltaT1 = 20 000}, {@code R = 80 000}. Two pools, each with pledge 0, cost 2 000, margin 1/10,
 * one owner with 100 000 delegated to its own pool, and blocks made:
 *
 * <ul>
 *   <li>LOW (the smaller pool id): stake 400 000, pot 32 000, leader 11 750, member 20 250;
 *   <li>HIGH: stake 600 000, pot 48 000, leader 13 500, member 34 500.
 * </ul>
 */
final class Regression_t3_t4_rewards_follow_the_protocol_version_of_their_epoch {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final byte[] LOW = filled(28, 0xA1);
  private static final byte[] HIGH = filled(28, 0xB2);
  private static final String LOW_HEX = HEX.formatHex(LOW);
  private static final String HIGH_HEX = HEX.formatHex(HIGH);

  private static final Credential LOW_OWNER = Credential.keyHash(filled(28, 0x11));
  private static final Credential LOW_MEMBER = Credential.keyHash(filled(28, 0x12));
  private static final Credential LOW_REWARD = Credential.keyHash(filled(28, 0x13));
  private static final Credential HIGH_OWNER = Credential.keyHash(filled(28, 0x21));
  private static final Credential HIGH_MEMBER = Credential.keyHash(filled(28, 0x22));
  private static final Credential HIGH_REWARD = Credential.keyHash(filled(28, 0x23));

  private static final Set<Credential> EVERYONE =
      Set.of(LOW_OWNER, LOW_MEMBER, LOW_REWARD, HIGH_OWNER, HIGH_MEMBER, HIGH_REWARD);

  private static RewardsCalculator.Result compute(
      Credential lowRewardAccount,
      Credential highRewardAccount,
      int protocolMajor,
      Set<Credential> registered) {
    StakeSnapshot go =
        new StakeSnapshot(
            Map.of(
                LOW_OWNER, 100_000L,
                LOW_MEMBER, 300_000L,
                HIGH_OWNER, 100_000L,
                HIGH_MEMBER, 500_000L),
            Map.of(LOW_OWNER, LOW, LOW_MEMBER, LOW, HIGH_OWNER, HIGH, HIGH_MEMBER, HIGH));
    Ratio margin = Ratio.of(1, 10);
    Map<String, PoolParameters> pools =
        Map.of(
            LOW_HEX, new PoolParameters(0L, 2_000L, margin, lowRewardAccount, List.of(LOW_OWNER)),
            HIGH_HEX,
                new PoolParameters(0L, 2_000L, margin, highRewardAccount, List.of(HIGH_OWNER)));
    return RewardsCalculator.compute(
        go,
        pools,
        Map.of(LOW_HEX, 4L, HIGH_HEX, 6L),
        new Pots(0L, 1_000_000L, 0L),
        0L,
        new RewardParams(Ratio.of(1, 10), Ratio.of(1, 5), Ratio.ZERO, 1L, Ratio.ONE),
        20L,
        200L,
        2_000_000L,
        protocolMajor,
        registered);
  }

  // ---- T4: fails before the fix --------------------------------------------------------------

  /**
   * Both pools pay their leader reward to one account. In protocol version 2 the account is paid
   * the leader reward of the smaller pool id, 11 750, and the 13 500 of the other pool stay in the
   * reserves: the reserves lose {@code 100 000 - (80 000 - 66 500) = 86 500}.
   */
  @Test
  void inVersion2TwoPoolsWithOneRewardAccountPayItOneLeaderReward() {
    RewardsCalculator.Result r = compute(LOW_REWARD, LOW_REWARD, 2, EVERYONE);

    assertEquals(
        Map.of(LOW_REWARD, 11_750L, LOW_MEMBER, 20_250L, HIGH_MEMBER, 34_500L), r.rewards());
    assertEquals(Map.of(LOW_HEX, 32_000L, HIGH_HEX, 34_500L), r.poolRewards());
    assertEquals(86_500L, r.deltaReserves(), "the ignored reward is not drawn from the reserves");
    assertEquals(20_000L, r.deltaTreasury());
  }

  /**
   * The reward account of LOW is a delegator of HIGH. In protocol version 2 it is paid its leader
   * reward and not its member reward, although the member reward is the larger: the order of
   * rewards does not read the amount.
   */
  @Test
  void inVersion2ALeaderRewardIsKeptBeforeAMemberReward() {
    RewardsCalculator.Result r = compute(HIGH_MEMBER, HIGH_REWARD, 2, EVERYONE);

    assertEquals(
        Map.of(HIGH_MEMBER, 11_750L, LOW_MEMBER, 20_250L, HIGH_REWARD, 13_500L), r.rewards());
    assertEquals(100_000L - (80_000L - 45_500L), r.deltaReserves());
  }

  // ---- T4: the neighbour ---------------------------------------------------------------------

  /** From protocol version 3 every reward of a credential is paid, as before. */
  @Test
  void fromVersion3EveryRewardOfACredentialIsPaid() {
    for (int major : new int[] {3, 4, 6}) {
      RewardsCalculator.Result shared = compute(LOW_REWARD, LOW_REWARD, major, EVERYONE);
      assertEquals(
          Map.of(LOW_REWARD, 25_250L, LOW_MEMBER, 20_250L, HIGH_MEMBER, 34_500L),
          shared.rewards(),
          "major " + major);
      assertEquals(100_000L, shared.deltaReserves(), "major " + major);

      RewardsCalculator.Result both = compute(HIGH_MEMBER, HIGH_REWARD, major, EVERYONE);
      assertEquals(46_250L, both.rewards().get(HIGH_MEMBER), "major " + major);
    }
  }

  // ---- T3: fails before the fix --------------------------------------------------------------

  /**
   * Through protocol version 6, a delegator and a pool's reward account not registered when the
   * pulser starts: neither reward is in the update, and their 20 250 + 13 500 stay in the reserves.
   * The delegator of the pool whose account is missing is paid all the same.
   */
  @Test
  void throughVersion6ARewardOfACredentialNotRegisteredAtThePulserStartIsNotComputed() {
    Set<Credential> registered = new HashSet<>(EVERYONE);
    registered.remove(LOW_MEMBER);
    registered.remove(HIGH_REWARD);

    for (int major : new int[] {3, 6}) {
      RewardsCalculator.Result r = compute(LOW_REWARD, HIGH_REWARD, major, registered);

      assertEquals(
          Map.of(LOW_REWARD, 11_750L, HIGH_MEMBER, 34_500L), r.rewards(), "major " + major);
      assertEquals(Map.of(LOW_HEX, 11_750L, HIGH_HEX, 34_500L), r.poolRewards(), "major " + major);
      assertEquals(100_000L - (80_000L - 46_250L), r.deltaReserves(), "major " + major);
      assertEquals(20_000L, r.deltaTreasury(), "major " + major);
    }
  }

  // ---- T3: the neighbours --------------------------------------------------------------------

  /** From protocol version 7 the registrations at the pulser start are not read. */
  @Test
  void fromVersion7EveryRewardIsComputedWhoeverIsRegistered() {
    Map<Credential, Long> all =
        Map.of(
            LOW_REWARD, 11_750L, LOW_MEMBER, 20_250L, HIGH_REWARD, 13_500L, HIGH_MEMBER, 34_500L);
    for (int major : new int[] {7, 9}) {
      RewardsCalculator.Result r = compute(LOW_REWARD, HIGH_REWARD, major, Set.of());
      assertEquals(all, r.rewards(), "major " + major);
      assertEquals(100_000L, r.deltaReserves(), "major " + major);
    }
  }

  /** Through protocol version 6, with everyone registered, every reward is computed as before. */
  @Test
  void throughVersion6ARegisteredCredentialIsPaidAsBefore() {
    RewardsCalculator.Result r = compute(LOW_REWARD, HIGH_REWARD, 6, EVERYONE);

    assertEquals(
        Map.of(
            LOW_REWARD, 11_750L, LOW_MEMBER, 20_250L, HIGH_REWARD, 13_500L, HIGH_MEMBER, 34_500L),
        r.rewards());
    assertEquals(100_000L, r.deltaReserves());
  }

  /**
   * A caller that did not see the pulser start passes no registrations, and no reward is dropped
   * for registration; the nine-argument form is the rules of Babbage and later.
   */
  @Test
  void withoutTheRegistrationsAtThePulserStartNoRewardIsDropped() {
    RewardsCalculator.Result unseen = compute(LOW_REWARD, HIGH_REWARD, 6, null);
    RewardsCalculator.Result babbage = compute(LOW_REWARD, HIGH_REWARD, 7, null);

    assertEquals(babbage.rewards(), unseen.rewards());
    assertEquals(babbage.deltaReserves(), unseen.deltaReserves());
  }
}
