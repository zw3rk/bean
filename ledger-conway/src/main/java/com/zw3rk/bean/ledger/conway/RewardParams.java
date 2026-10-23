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
 */
public record RewardParams(
    Ratio rho, Ratio tau, Ratio a0, long nOpt, Ratio d, Ratio maxPledgeLeverage) {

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
    return new RewardParams(rho, tau, a0, nOpt, newD, maxPledgeLeverage);
  }
}
