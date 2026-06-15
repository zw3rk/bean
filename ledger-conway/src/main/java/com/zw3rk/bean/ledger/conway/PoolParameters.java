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

import java.util.List;

/**
 * A stake pool's registration parameters: the operator's {@code pledge} and fixed {@code cost}, the
 * {@code margin} (operator's cut), the {@code rewardAccount} credential its leader reward is paid
 * to, the {@code owners} (key credentials whose stake counts toward the pledge), and the {@code
 * relays} where its node can be reached. The first five feed the reward calculation; {@code relays}
 * feeds P2P ledger-peer discovery.
 *
 * <p>From a live pool-registration cert ({@link StakeDelegationCerts}) all fields including relays
 * are populated. The bootstrap snapshot's reward-state row ({@link
 * SnapshotLoader#loadPoolParameters}) carries no relays — those pools get an empty relay list until
 * they re-register on-chain (or until a registered-pool-params snapshot decode is added); the 5-arg
 * constructor is used there.
 */
public record PoolParameters(
    long pledge,
    long cost,
    Ratio margin,
    Credential rewardAccount,
    List<Credential> owners,
    List<Relay> relays) {

  public PoolParameters {
    owners = List.copyOf(owners);
    relays = List.copyOf(relays);
  }

  /** Parameters with no relays (snapshot reward-state rows + reward-only callers). */
  public PoolParameters(
      long pledge, long cost, Ratio margin, Credential rewardAccount, List<Credential> owners) {
    this(pledge, cost, margin, rewardAccount, owners, List.of());
  }
}
