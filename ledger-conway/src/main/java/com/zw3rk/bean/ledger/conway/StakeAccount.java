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
 * A stake account (Conway {@code DState} accounts entry): a staking
 * credential's reward-account {@code rewards} balance and the stake pool it
 * delegates to ({@code poolDelegation}, the 28-byte pool id, or {@code null} if
 * undelegated). Decoded from the snapshot's {@code dsAccounts} map; drives the
 * stake distribution (a credential's stake = its UTxO coin + reward balance,
 * attributed to its delegated pool) and the reward payout. The deposit and
 * DRep-delegation fields are not retained here.
 */
public record StakeAccount(long rewards, byte[] poolDelegation) {

  /**
   * Defensively copies {@code poolDelegation} (may be {@code null} when undelegated); the
   * {@link #poolDelegation()} accessor returns the internal array, which must not be mutated.
   */
  public StakeAccount {
    poolDelegation = poolDelegation == null ? null : poolDelegation.clone();
  }

  public boolean isDelegated() {
    return poolDelegation != null;
  }
}
