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

import java.util.Map;

/**
 * The epoch reward update ({@code nesRu}) as stored in a snapshot. It is a
 * pulser that is {@code complete} once the rewards for the epoch have been
 * computed (ready to apply at the next boundary). When complete it carries the
 * pot deltas and {@code rewardsByCredential} — each staking credential's total
 * reward (Leader + Member amounts summed) — which is the oracle our computed
 * rewards must match. When still pulsing (or absent) it carries nothing.
 */
public record RewardUpdate(
    boolean complete,
    long deltaTreasury,
    long deltaReserves,
    long deltaFees,
    Map<Credential, Long> rewardsByCredential) {

  public static final RewardUpdate EMPTY = new RewardUpdate(false, 0, 0, 0, Map.of());

  /** Total lovelace distributed by this update (Σ over all credentials). */
  public long totalRewards() {
    return rewardsByCredential.values().stream().mapToLong(Long::longValue).sum();
  }
}
