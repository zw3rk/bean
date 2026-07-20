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
package com.zw3rk.bean.wallet.core;

import java.util.Optional;

/**
 * One stake credential's reward balance + delegation, as answered by {@code
 * GetFilteredDelegationsAndRewardAccounts} (LocalStateQuery tag 10 — {@code query
 * stake-address-info}). Parsed by {@link StakeInfoParser}; consumed by {@code
 * NodeSession.stakeInfo} and the {@code rewards} CLI verb.
 *
 * <p>Mirrors cardano-ledger's {@code filterStakePoolDelegsAndRewards}: a credential is {@code
 * registered} iff it appears in the node's rewards map (its reward balance is authoritative even
 * when zero); {@code delegatedPoolHex} is present iff the credential currently delegates to a pool.
 * An unregistered, undelegated credential is not an error — it is {@link #UNREGISTERED}.
 */
public record StakeInfo(
    boolean registered, long rewardLovelace, Optional<String> delegatedPoolHex) {

  /** The answer for a credential absent from the node's reply — unregistered, no delegation. */
  public static final StakeInfo UNREGISTERED = new StakeInfo(false, 0L, Optional.empty());

  public StakeInfo {
    delegatedPoolHex = delegatedPoolHex == null ? Optional.empty() : delegatedPoolHex;
  }
}
