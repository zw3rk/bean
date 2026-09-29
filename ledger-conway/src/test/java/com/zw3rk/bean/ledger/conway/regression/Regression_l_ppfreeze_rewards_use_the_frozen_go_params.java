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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.RewardsCalculator;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * L-PPFREEZE: the epoch reward update must be computed from the pool parameters FROZEN with the
 * {@code go} snapshot, never from the live registration map.
 *
 * <p>Upstream destructures the whole triple out of one snapshot — {@code SnapShot stake delegs
 * poolParams = ssStakeGo ss} — so the pledge gate, the leader/member split and the credited reward
 * account are all the ones in force at the freeze, two boundaries earlier. bean passed {@code
 * LedgerState.poolParams}, a map every followed (re-)registration overwrites ({@code
 * putPoolParams}), so a pool that re-registered in the meantime was paid under parameters the
 * snapshot never saw.
 *
 * <p>The sharpest consequence is the reward ACCOUNT: change it in epoch {@code E} and bean credits
 * the leader reward of the epoch rewarded at the boundary into {@code E+1} to the NEW credential
 * while every stock node credits the OLD one. Reward balances are the non-UTxO half of the frozen
 * stake, so the misplaced lovelace re-enters the next {@code mark}, then σ, and the node disagrees
 * on leadership in both directions. Changing margin/cost/pledge is the same defect with a subtler
 * signature — the split moves rather than the payee.
 *
 * <p>WP12 froze the pool SET ({@code poolVrfs}) and not the parameters; {@code
 * LedgerStateCrossCheckIT} runs off a bootstrap seed before any re-registration is folded, so its
 * byte-exact result never exercised this.
 */
final class Regression_l_ppfreeze_rewards_use_the_frozen_go_params {

  private static final HexFormat HEX = HexFormat.of();

  private static final byte[] POOL = filled(28, 0xAA);
  private static final String POOL_HEX = HEX.formatHex(POOL);
  private static final byte[] VRF = filled(32, 0xBB);

  /** The reward account the pool carried AT THE FREEZE — where every reward must land. */
  private static final Credential FROZEN_ACCOUNT = cred(0x01);

  /** The reward account it re-registers with AFTER the freeze — which must NOT be paid. */
  private static final Credential NEW_ACCOUNT = cred(0x02);

  private static final Credential DELEGATOR = cred(0x03);
  private static final Credential OWNER = cred(0x04);

  /** The owner's pledge, exactly met by its own delegated stake, so the pledge gate passes. */
  private static final long PLEDGE = 7_000_000_000_000L;

  private static final long OWNER_STAKE = 7_000_000_000_000L;
  private static final long DELEGATOR_STAKE = 63_000_000_000_000L;

  /** The parameters frozen into {@code go}: a 34 ADA cost and a 20% margin. */
  private static final PoolParameters FROZEN =
      new PoolParameters(
          PLEDGE, 34_000_000L, Ratio.of(1, 5), FROZEN_ACCOUNT, List.of(OWNER), List.of());

  /** A re-registration that moves ONLY the reward account. */
  private static final PoolParameters REREG_ACCOUNT =
      new PoolParameters(
          PLEDGE, 34_000_000L, Ratio.of(1, 5), NEW_ACCOUNT, List.of(OWNER), List.of());

  /** A re-registration that moves ONLY the margin and the cost (a zero-fee relaunch). */
  private static final PoolParameters REREG_SPLIT =
      new PoolParameters(PLEDGE, 0L, Ratio.of(0, 1), FROZEN_ACCOUNT, List.of(OWNER), List.of());

  private static final long SLOT_COEFF_INVERSE = 20L;
  private static final long EPOCH_LENGTH = 432_000L;
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  private static Credential cred(int b) {
    return new Credential(false, filled(28, b));
  }

  /**
   * A state whose {@code go} snapshot carries {@code frozenParams} (or none, when {@code null} —
   * the legacy source) and whose LIVE parameter map starts out identical to {@link #FROZEN}, which
   * is the state a node boots in: the bootstrap seed loads the frozen row into both.
   */
  private static LedgerState seeded(Map<String, PoolParameters> frozenParams) {
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    StakeSnapshot go =
        new StakeSnapshot(
            Map.of(DELEGATOR, DELEGATOR_STAKE, OWNER, OWNER_STAKE),
            Map.of(DELEGATOR, POOL, OWNER, POOL),
            Map.of(POOL_HEX, VRF),
            frozenParams);

    LedgerState s = new LedgerState();
    s.seedSnapshots(empty, empty, go, 100L);
    s.seedPoolVrfKeys(Map.of(POOL_HEX, VRF));
    s.seedPoolParams(Map.of(POOL_HEX, FROZEN));
    s.seedCurrentPoolParams(Map.of(POOL_HEX, FROZEN));
    s.seedPots(new Pots(0L, 8_000_000_000_000_000L, 0L));
    s.seedRewardParams(new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500));
    s.seedBlocksPrevEpoch(Map.of(POOL_HEX, 100L));
    return s;
  }

  /** The production path a followed pool (re-)registration certificate takes. */
  private static void reRegister(LedgerState s, PoolParameters params) {
    s.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new StakeDelegationCerts.PoolRegistration(POOL, VRF, params)),
            List.of()));
  }

  private static Map<Credential, Long> rewardsOf(LedgerState s) {
    RewardsCalculator.Result r =
        s.computeRewardUpdate(SLOT_COEFF_INVERSE, EPOCH_LENGTH, MAX_SUPPLY).orElseThrow();
    return r.rewards();
  }

  /** The rewards when nothing re-registered — the upstream answer, by construction. */
  private static Map<Credential, Long> control() {
    return rewardsOf(seeded(Map.of(POOL_HEX, FROZEN)));
  }

  @Test
  @DisplayName("(-) a re-registration that changes the reward account must not move the reward")
  void rewardAccountChangeDoesNotMoveTheLeaderReward() {
    Map<Credential, Long> expected = control();
    assertTrue(
        expected.getOrDefault(FROZEN_ACCOUNT, 0L) > 0,
        "guard: the fixture must actually pay a leader reward, else the test is vacuous");

    LedgerState s = seeded(Map.of(POOL_HEX, FROZEN));
    reRegister(s, REREG_ACCOUNT);
    Map<Credential, Long> actual = rewardsOf(s);

    assertFalse(
        actual.containsKey(NEW_ACCOUNT),
        "the leader reward must NOT follow a reward account that changed after the go freeze"
            + " — upstream pays ssPoolParams, frozen two boundaries earlier");
    assertEquals(
        expected.get(FROZEN_ACCOUNT),
        actual.get(FROZEN_ACCOUNT),
        "the leader reward must land on the credential frozen into the go snapshot");
    assertEquals(expected, actual, "no credential's reward may move on a reward-account change");
  }

  @Test
  @DisplayName("(-) a re-registration that changes margin/cost must not change the split")
  void marginAndCostChangeDoesNotChangeTheSplit() {
    Map<Credential, Long> expected = control();
    assertTrue(
        expected.getOrDefault(DELEGATOR, 0L) > 0,
        "guard: the fixture must actually pay a member reward, else the test is vacuous");

    LedgerState s = seeded(Map.of(POOL_HEX, FROZEN));
    reRegister(s, REREG_SPLIT);

    assertEquals(
        expected,
        rewardsOf(s),
        "the leader/member split must be computed from the frozen margin and cost, not from the"
            + " ones a post-freeze re-registration installed");
  }

  @Test
  @DisplayName("(+) an unchanged pool's rewards are byte-identical to today's")
  void aReRegistrationWithIdenticalParametersChangesNothing() {
    LedgerState s = seeded(Map.of(POOL_HEX, FROZEN));
    reRegister(s, FROZEN);

    assertEquals(
        control(),
        rewardsOf(s),
        "re-registering with the very same parameters must leave every reward untouched");
  }

  @Test
  @DisplayName("(+) a legacy go snapshot with no frozen parameters falls back to the live map")
  void aLegacySnapshotFallsBackToTheLiveParameters() {
    // A genesis seed, or a v2-v6 checkpoint, carries no frozen parameters. The documented fallback
    // is the live map — exactly the pre-L-PPFREEZE behaviour — so such a source must still produce
    // a reward update rather than throwing, and it tracks the live parameters as it always did.
    LedgerState s = seeded(null);
    // The live map is psStakePools: a re-registration reaches it only at POOLREAP, so move the
    // live parameters directly rather than through a certificate.
    s.seedPoolParams(Map.of(POOL_HEX, REREG_ACCOUNT));

    assertTrue(
        rewardsOf(s).containsKey(NEW_ACCOUNT),
        "a legacy snapshot has nothing frozen to pay from, so the live map governs (unchanged)");
  }
}
