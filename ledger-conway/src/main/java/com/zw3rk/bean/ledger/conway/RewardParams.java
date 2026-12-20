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
package com.zw3rk.bean.ledger.conway;

/**
 * The protocol parameters that drive the epoch reward calculation: {@code rho} (monetary expansion,
 * the fraction of reserves released each epoch), {@code tau} (treasury cut), {@code a0} (pledge
 * influence), {@code nOpt} (the desired number of pools {@code k}, giving the saturation point
 * {@code z0 = 1/nOpt}), {@code d} (the decentralization parameter that scales the expected blocks
 * in η — see {@link Rewards#efficiency} and lode/research/ledger/reward-decentralization.md), and
 * {@code maxPledgeLeverage} (the Dijkstra CIP-50 pledge-leverage cap, protocol-parameter update key
 * 38, served-array entry {@code Enact.arrayIndexForUpdateKey(38)}). {@code rho/tau/a0/nOpt} are
 * positional indices 8–11 of the protocol-parameter array; {@code d} is absent in Conway
 * (implicitly 0) and read from a separate index for the pre-Conway eras; {@code maxPledgeLeverage}
 * is {@code null} when unset (every Conway array and a Dijkstra array carrying {@code null}).
 *
 * <p><b>The reward-time floors, protocol major 12 and later.</b> From protocol major 12 the reward
 * calculation pays every pool on {@code max(cost, ppMinPoolCost)} and {@code max(margin,
 * ppMinPoolMargin)}, both read from the parameters of the rewarded epoch ({@code prevPParams}):
 * the operator's share ({@code mkPoolRewardInfo}) and each member's ({@code rewardOnePoolMember})
 * alike (cardano-ledger {@code c632bd2ac}, {@code eras/shelley/impl/src/Cardano/Ledger/Shelley/
 * Rewards.hs:296-301, :351-363}; the free variables at {@code LedgerState/PulsingReward.hs:198-206};
 * {@code ppMinPoolMarginG} is {@code minBound} through Conway, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:519-521}, and Dijkstra key 39).
 * {@code minPoolMargin} is {@code null} when the rewarded epoch ran below major 12, and then
 * neither floor applies ({@code clamp = const}); otherwise it is the {@code ppMinPoolMargin} in
 * force (possibly 0) and {@code minPoolCost} the {@code ppMinPoolCost} in force. {@code
 * minPoolCost} is read only while {@code minPoolMargin} is non-null.
 */
public record RewardParams(
    Ratio rho,
    Ratio tau,
    Ratio a0,
    long nOpt,
    Ratio d,
    Ratio maxPledgeLeverage,
    long minPoolCost,
    Ratio minPoolMargin) {

  /** Without the major-12 reward floors: every shape before protocol major 12. */
  public RewardParams(
      Ratio rho, Ratio tau, Ratio a0, long nOpt, Ratio d, Ratio maxPledgeLeverage) {
    this(rho, tau, a0, nOpt, d, maxPledgeLeverage, 0L, null);
  }

  /** Conway (post-decentralisation): {@code d = 0}, recovering the original 4-field shape. */
  public RewardParams(Ratio rho, Ratio tau, Ratio a0, long nOpt) {
    this(rho, tau, a0, nOpt, Ratio.ZERO, null);
  }

  /**
   * The pre-leverage shape: {@code d} in force, no pledge-leverage cap. A checkpoint that predates
   * the Dijkstra era decodes to this, which is exactly the unset-leverage state.
   */
  public RewardParams(Ratio rho, Ratio tau, Ratio a0, long nOpt, Ratio d) {
    this(rho, tau, a0, nOpt, d, null);
  }

  /**
   * A copy carrying the decentralisation parameter {@code d} in force for a given epoch, leaving
   * the monetary reward constants ({@code rho}/{@code tau}/{@code a0}/{@code nOpt}) unchanged. The
   * pre-Conway {@code d} ramps 1.0 → 0 across the Shelley→Alonzo eras (one small step per epoch via
   * on-chain update proposals) and is 0 from Babbage on, so a per-epoch reward calculation replaces
   * only {@code d} between boundaries (via {@link LedgerState#setDecentralisation}).
   * Immutable-record idiom — the original instance is untouched.
   */
  public RewardParams withDecentralisation(Ratio newD) {
    return new RewardParams(
        rho, tau, a0, nOpt, newD, maxPledgeLeverage, minPoolCost, minPoolMargin);
  }

  /**
   * A copy whose rewarded epoch runs at protocol major 12 or later, under {@code minPoolCost} and
   * {@code minPoolMargin} ({@code ppMinPoolCost}, {@code ppMinPoolMargin}).
   */
  public RewardParams withRewardFloors(long minPoolCost, Ratio minPoolMargin) {
    java.util.Objects.requireNonNull(minPoolMargin, "minPoolMargin");
    return new RewardParams(
        rho, tau, a0, nOpt, d, maxPledgeLeverage, minPoolCost, minPoolMargin);
  }

  /** A copy carrying the reward floors of {@code source} (none when {@code source} has none). */
  public RewardParams withRewardFloorsOf(RewardParams source) {
    return new RewardParams(
        rho, tau, a0, nOpt, d, maxPledgeLeverage, source.minPoolCost, source.minPoolMargin);
  }

  /** Whether the major-12 reward floors apply: the rewarded epoch ran at protocol major 12+. */
  public boolean hasRewardFloors() {
    return minPoolMargin != null;
  }

  /**
   * The cost a pool is paid on: {@code max(cost, minPoolCost)} from protocol major 12, else the
   * registered cost. Both are uint64 coins held as raw bits, so the comparison is unsigned.
   */
  public long effectiveCost(long cost) {
    if (minPoolMargin == null) {
      return cost;
    }
    return Long.compareUnsigned(cost, minPoolCost) >= 0 ? cost : minPoolCost;
  }

  /** The margin a pool is paid on: {@code max(margin, minPoolMargin)} from major 12, else its own. */
  public Ratio effectiveMargin(Ratio margin) {
    if (minPoolMargin == null) {
      return margin;
    }
    return margin.compareTo(minPoolMargin) >= 0 ? margin : minPoolMargin;
  }
}
